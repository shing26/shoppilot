#!/usr/bin/env python3
"""Aftercare-P0 90 秒演示闭环（item 281）。

一条命令完成安全的环境生成、可选的全栈启动、就绪等待与退款审批主场景：

    python scripts/aftercare_p0_demo.py --up --mode demo
    python scripts/aftercare_p0_demo.py --mode demo

默认 ``demo`` 档是意图感知的本地模板，不构造真实模型客户端、无外部模型调用。
``dev`` 与 ``local`` 是显式选择的真实模型分支：前者要求非占位
``SHOPPILOT_LLM_API_KEY`` 与非空 ``SHOPPILOT_LLM_BASE_URL``，后者要求 Ollama
``qwen2.5:3b``。缺配置时在启动 compose 之前 fail-fast（exit 2），绝不静默降级。

场景只访问回环地址：
  1. biz-mock 复位固定演示单；
  2. buyer / agent 用仓库演示账号登录；
  3. 确认网关有效模式与请求一致（demo 必为 mock://none）；
  4. 买家聊天触发 applyRefund，工具结果是 PENDING_APPROVAL；
  5. 坐席看到 90001 的 PENDING_REVIEW 队列项；
  6. 坐席 APPROVE，状态迁移到 PROCESSING；
  7. 审计出现 REFUND_APPROVED 且 actorAuthenticated=true；
  8. 买家读回 refundReview=RELEASED、payoutBoundary=PAYMENT_CHANNEL。

本脚本只使用 Python 标准库。它不真退款、不发送邮件/飞书/webhook、不调用外部
支付渠道；证据文件不写入口令、token、手机号或详细地址。
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable

ROOT = Path(__file__).resolve().parent.parent
ENV_FILE = ROOT / ".env"
DEFAULT_BASE_URL = "http://127.0.0.1:8082"
DEFAULT_BIZMOCK_URL = "http://127.0.0.1:8091"
DEFAULT_EVIDENCE = ROOT / "eval" / "results" / "aftercare-p0-demo" / "evidence.json"

TENANT = "T001"
ORDER_NO = "90001"
BUYER_USER = "buyer"
AGENT_USER = "agent"
BUYER_QUERY = "订单 90001 我要申请退款，商品有质量问题"
BUDGET_SECONDS = 90.0
LOOPBACK_HOSTS = frozenset({"127.0.0.1", "localhost", "::1"})
LOCAL_MODEL_HOSTS = frozenset({"127.0.0.1", "localhost", "::1", "host.docker.internal"})

_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))
_PHONE_RE = re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)")
_SENSITIVE_ASSIGNMENT_RE = re.compile(
    r"(?i)([\"']?(?:token|password|passwd|api[_-]?key|secret|authorization)[\"']?\s*[:=]\s*)"
    r"(?:\"[^\"]*\"|'[^']*'|[^\s,;}\]]+)"
)
_SENSITIVE_EVIDENCE_KEYS = frozenset({
    "token", "password", "api_key", "apikey", "secret", "authorization",
    "phone", "mobile", "detailaddress", "receiverphone", "receivername", "address",
})


class PreflightError(RuntimeError):
    """前置配置/环境不满足：退出码 2，不启动栈，不写 PASS 证据。"""


class DemoRuntimeError(RuntimeError):
    """已进入运行阶段后的失败：退出码 1，证据如实记 ok=false。"""


def _reconfigure_stdio() -> None:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(encoding="utf-8")
            except (AttributeError, OSError, ValueError):
                pass


def _strip_quotes(value: str) -> str:
    value = value.strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
        return value[1:-1].strip()
    return value


def parse_env_file(path: Path | str | None) -> dict[str, str]:
    """只读解析 KEY=VALUE；不打印任何值。"""
    if path is None:
        return {}
    env_path = Path(path)
    if not env_path.is_file():
        return {}
    values: dict[str, str] = {}
    for line in env_path.read_text(encoding="utf-8", errors="replace").splitlines():
        text = line.strip()
        if not text or text.startswith("#") or "=" not in text:
            continue
        key, _, raw = text.partition("=")
        values[key.strip()] = _strip_quotes(raw)
    return values


def env_value(key: str, env_file: Path | str | None, default: str = "") -> str:
    """与 compose 同口径：显式进程环境（含空串）优先，其次 .env。"""
    if key in os.environ:
        return os.environ[key].strip()
    values = parse_env_file(env_file)
    if key in values:
        return values[key].strip()
    return default


def _has_explicit_env(key: str, env_file: Path | str | None) -> bool:
    if key in os.environ:
        return True
    return key in parse_env_file(env_file)


def is_placeholder_llm_key(value: str | None) -> bool:
    normalized = (value or "").strip().lower()
    if not normalized:
        return True
    return normalized == "sk-replace-me" or "replace-with-" in normalized


def redact_text(value: Any, secrets: Iterable[str] = ()) -> str:
    """把已知秘密从错误文本中抹掉并截断；错误文本永远不进证据。"""
    text = str(value).replace("\r", " ").replace("\n", " ").strip()
    for secret in secrets:
        if secret and len(secret) >= 4:
            text = text.replace(secret, "***")
    text = _PHONE_RE.sub("REDACTED", text)
    text = _SENSITIVE_ASSIGNMENT_RE.sub(r"\1***", text)
    return text[:400]


def _sanitize_evidence(value: Any) -> Any:
    """证据落盘前的最后一道脱敏：不保留凭据/PII 字段与完整手机号。"""
    if isinstance(value, dict):
        clean: dict[str, Any] = {}
        for key, item in value.items():
            normalized = str(key).strip().lower()
            if normalized in _SENSITIVE_EVIDENCE_KEYS:
                continue
            clean[key] = _sanitize_evidence(item)
        return clean
    if isinstance(value, (list, tuple)):
        return [_sanitize_evidence(item) for item in value]
    if isinstance(value, str):
        text = _PHONE_RE.sub("REDACTED", value)
        return _SENSITIVE_ASSIGNMENT_RE.sub(r"\1***", text)
    return value


def is_loopback_url(url: str) -> bool:
    try:
        parsed = urllib.parse.urlparse(url.strip())
    except ValueError:
        return False
    if parsed.scheme not in ("http", "https"):
        return False
    host = (parsed.hostname or "").strip().lower()
    return host in LOOPBACK_HOSTS


def normalize_loopback_url(url: str, flag: str) -> str:
    normalized = (url or "").strip().rstrip("/")
    if not normalized or not is_loopback_url(normalized):
        raise PreflightError(
            f"{flag} 仅允许回环地址（127.0.0.1 / localhost / ::1），拒绝 {url!r}；"
            "本演示不会向非回环地址发送请求。"
        )
    return normalized


def _is_local_model_url(url: str) -> bool:
    try:
        parsed = urllib.parse.urlparse(url.strip())
    except ValueError:
        return False
    return (parsed.hostname or "").strip().lower() in LOCAL_MODEL_HOSTS


def validate_dev_key(env_file: Path | str | None) -> None:
    api_key = env_value("SHOPPILOT_LLM_API_KEY", env_file)
    if is_placeholder_llm_key(api_key):
        raise PreflightError(
            "SHOPPILOT_LLM_MODE=dev 需要非空且非占位的 SHOPPILOT_LLM_API_KEY"
            "（sk-replace-me / replace-with-* 均视为无效）；"
            "请配置真实 key，或改用 SHOPPILOT_LLM_MODE=demo / --mode demo。"
        )


def validate_dev_base_url(env_file: Path | str | None, *, allow_bootstrap_default: bool = False) -> None:
    base_url = env_value("SHOPPILOT_LLM_BASE_URL", env_file)
    if base_url:
        return
    if allow_bootstrap_default and not _has_explicit_env("SHOPPILOT_LLM_BASE_URL", env_file):
        return
    raise PreflightError(
        "SHOPPILOT_LLM_MODE=dev 需要非空的 SHOPPILOT_LLM_BASE_URL；"
        "请配置 OpenAI 兼容端点，或改用 SHOPPILOT_LLM_MODE=demo / --mode demo。"
    )


def _run_capture(command: list[str], timeout: float) -> subprocess.CompletedProcess[str] | None:
    try:
        return subprocess.run(
            command,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None


def docker_compose_problem() -> str | None:
    if shutil.which("docker") is None:
        return "Docker Compose（未找到 docker）"
    result = _run_capture(["docker", "compose", "version"], timeout=15)
    if result is None or getattr(result, "returncode", 1) != 0:
        return "Docker Compose（docker compose version 不可用）"
    return None


def _ollama_models() -> tuple[bool, str]:
    if shutil.which("ollama") is None:
        return False, ""
    result = _run_capture(["ollama", "list"], timeout=20)
    if result is None or getattr(result, "returncode", 1) != 0:
        return False, ""
    output = (getattr(result, "stdout", "") or "") + "\n" + (getattr(result, "stderr", "") or "")
    return True, output


def validate_local_preflight() -> None:
    available, models = _ollama_models()
    if not available or "qwen2.5:3b" not in models:
        raise PreflightError(
            "--mode local 预检失败：未找到 Ollama 或模型 qwen2.5:3b；"
            "请启动 Ollama 并执行 ollama pull qwen2.5:3b，或改用 --mode demo。"
        )


def validate_up_prerequisites(mode: str, env_file: Path | str | None) -> None:
    problems: list[str] = []
    if sys.version_info < (3, 11):
        problems.append(
            f"Python 3.11+（当前 {sys.version_info.major}.{sys.version_info.minor}）"
        )
    docker_problem = docker_compose_problem()
    if docker_problem:
        problems.append(docker_problem)

    sidecar = env_value("SHOPPILOT_EMBEDDING_SIDECAR_URL", env_file)
    if not sidecar:
        available, models = _ollama_models()
        if not available:
            problems.append("Ollama 服务（未找到 ollama 或服务不可用）")
            problems.append("Ollama 模型 bge-m3")
        elif "bge-m3" not in models:
            problems.append("Ollama 模型 bge-m3")
        if mode == "local" and "qwen2.5:3b" not in models:
            problems.append("Ollama 模型 qwen2.5:3b")

    if problems:
        hint = (
            "安装/启动 Docker Desktop（含 Docker Compose v2）；"
            "执行 ollama pull bge-m3（或设置 SHOPPILOT_EMBEDDING_SIDECAR_URL）；"
            "local 模式另需 ollama pull qwen2.5:3b；"
            "也可先自行起栈后去掉 --up。"
        )
        raise PreflightError("--up 预检失败，缺少：" + "、".join(problems) + "。提示：" + hint)


def validate_runtime_credentials(env_file: Path | str | None) -> tuple[str, str]:
    password = env_value("SHOPPILOT_IDENTITY_DEMO_PASSWORD", env_file)
    internal_token = env_value("SHOPPILOT_INTERNAL_TOKEN", env_file)
    missing = []
    if not password:
        missing.append("SHOPPILOT_IDENTITY_DEMO_PASSWORD")
    if not internal_token:
        missing.append("SHOPPILOT_INTERNAL_TOKEN")
    if missing:
        raise PreflightError(
            "缺少运行时变量：" + ", ".join(missing)
            + "；请先运行 python scripts/bootstrap_env.py（脚本不会打印变量值）。"
        )
    return password, internal_token


def run_bootstrap(env_file: Path | str) -> None:
    path = Path(env_file)
    path.parent.mkdir(parents=True, exist_ok=True)
    command = [
        sys.executable,
        str(ROOT / "scripts" / "bootstrap_env.py"),
        "--force",
        "--env",
        str(path),
    ]
    result = subprocess.run(command, cwd=ROOT, check=False)
    if getattr(result, "returncode", 1) != 0:
        raise DemoRuntimeError(
            f"bootstrap_env.py --force 失败（exit={getattr(result, 'returncode', 'unknown')}）；"
            "请检查 .env 模板与脚本输出。"
        )


def compose_command(env_file: Path | str) -> list[str]:
    command = ["docker", "compose"]
    if Path(env_file).resolve() != ENV_FILE.resolve():
        command.extend(["--env-file", str(Path(env_file).resolve())])
    command.extend(["--profile", "full", "up", "-d", "--build", "--wait"])
    return command


def run_compose(mode: str, env_file: Path | str) -> None:
    env = os.environ.copy()
    env["SHOPPILOT_LLM_MODE"] = mode
    command = compose_command(env_file)
    result = subprocess.run(command, cwd=ROOT, env=env, check=False)
    if getattr(result, "returncode", 1) != 0:
        raise DemoRuntimeError(
            f"docker compose --profile full up 失败（exit={getattr(result, 'returncode', 'unknown')}）；"
            "请查看 Docker 输出与 `docker compose --profile full logs gateway biz-mock`。"
        )


def http_json(
    method: str,
    url: str,
    *,
    body: Any = None,
    token: str = "",
    headers: dict[str, str] | None = None,
    timeout: float = 30.0,
) -> tuple[int, Any]:
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
    request = urllib.request.Request(url, data=data, method=method)
    if data is not None:
        request.add_header("Content-Type", "application/json; charset=utf-8")
    if token:
        request.add_header("Authorization", "Bearer " + token)
    for key, value in (headers or {}).items():
        if value:
            request.add_header(key, value)
    try:
        with _OPENER.open(request, timeout=timeout) as response:
            raw = response.read().decode("utf-8", "replace")
            status = int(response.status)
    except urllib.error.HTTPError as failure:
        raw = failure.read().decode("utf-8", "replace")
        status = int(failure.code)
    except (urllib.error.URLError, TimeoutError, OSError):
        return 0, None
    if not raw.strip():
        return status, None
    try:
        return status, json.loads(raw)
    except json.JSONDecodeError:
        return status, None


def _health_state(url: str, timeout: float = 5.0) -> str:
    status, body = http_json("GET", url, timeout=timeout)
    if status == 200 and isinstance(body, dict):
        return str(body.get("status") or "UNKNOWN")
    if status == 0:
        return "UNREACHABLE"
    return f"HTTP {status}"


def wait_for_stack(base_url: str, bizmock_url: str, timeout: float) -> None:
    deadline = time.monotonic() + timeout
    last = "尚未探测"
    while time.monotonic() < deadline:
        gateway = _health_state(base_url + "/actuator/health/readiness")
        bizmock = _health_state(bizmock_url + "/actuator/health/readiness")
        last = f"gateway={gateway} biz-mock={bizmock}"
        if gateway == "UP" and bizmock == "UP":
            return
        time.sleep(1.5)
    raise DemoRuntimeError(
        f"stack 未就绪（等待 {timeout:.0f}s，最后探测：{last}）；"
        "日志位置：`docker compose --profile full logs gateway biz-mock`（本机 JVM 栈看 logs/ 目录）。"
    )


def _describe_failure(status: int, body: Any) -> str:
    if isinstance(body, dict):
        code = body.get("code") or body.get("error")
        message = body.get("message")
        if code or message:
            return f"HTTP {status} code={code or '-'} message={message or '-'}"
    return f"HTTP {status}" if status else "服务不可达"


def _login(base_url: str, username: str, password: str) -> tuple[str, str]:
    status, body = http_json(
        "POST",
        base_url + "/auth/login",
        body={"tenantId": TENANT, "username": username, "password": password},
        timeout=30.0,
    )
    if status != 200 or not isinstance(body, dict) or not isinstance(body.get("token"), str):
        raise DemoRuntimeError(f"{username} 登录失败：{_describe_failure(status, body)}")
    role = str(body.get("role") or "")
    expected = "BUYER" if username == BUYER_USER else "AGENT"
    if role != expected:
        raise DemoRuntimeError(f"{username} 登录角色不符：期望 {expected}，实际 {role or '-'}")
    return body["token"], role


def _extract_switches(body: Any) -> tuple[str, str]:
    if not isinstance(body, dict):
        raise DemoRuntimeError("/switches 返回不是 JSON 对象")
    return str(body.get("llmMode") or ""), str(body.get("llmBaseUrl") or "")


def _assert_switches(
    mode: str,
    effective_mode: str,
    llm_base_url: str,
    env_file: Path | str | None,
) -> None:
    if effective_mode != mode:
        raise DemoRuntimeError(
            f"网关有效模式与请求不一致：requested={mode}, effective={effective_mode or '-'}；"
            "请用相同 --mode 启动/复用栈。"
        )
    if mode == "demo":
        if llm_base_url != "mock://none":
            raise DemoRuntimeError(
                f"demo 模式必须无外部模型端点（期望 mock://none），实际 {llm_base_url or '-'}"
            )
    elif mode == "dev":
        configured = env_value("SHOPPILOT_LLM_BASE_URL", env_file).rstrip("/")
        if not configured:
            raise DemoRuntimeError("dev 预检缺少 SHOPPILOT_LLM_BASE_URL")
        if llm_base_url.rstrip("/") != configured:
            raise DemoRuntimeError(
                "dev 的 /switches llmBaseUrl 与配置不一致；"
                "请确认启动栈时注入了同一组 SHOPPILOT_LLM_BASE_URL。"
            )
    elif mode == "local":
        if not llm_base_url or not _is_local_model_url(llm_base_url):
            raise DemoRuntimeError(
                f"local 模式的 llmBaseUrl 必须指向本地 Ollama，实际 {llm_base_url or '-'}"
            )


def _find_plan_step(body: Any, tool: str) -> dict[str, Any] | None:
    if not isinstance(body, dict):
        return None
    plan = body.get("plan")
    if not isinstance(plan, list):
        return None
    for item in plan:
        if isinstance(item, dict) and item.get("tool") == tool:
            return item
    return None


def run_scenario(
    *,
    base_url: str,
    bizmock_url: str,
    mode: str,
    password: str,
    internal_token: str,
    env_file: Path | str | None,
) -> dict[str, Any]:
    """执行 90 秒主场景；无论成败都返回带实测 elapsed_seconds 的结果。"""
    started = time.monotonic()
    steps: list[dict[str, Any]] = []
    state: dict[str, Any] = {
        "effective_mode": None,
        "llm_base_url": None,
    }
    secrets: list[str] = [password, internal_token]

    def elapsed() -> float:
        return time.monotonic() - started

    def check_budget() -> None:
        used = elapsed()
        if used > BUDGET_SECONDS:
            raise DemoRuntimeError(f"90 秒预算超时：{used:.6f}s > {BUDGET_SECONDS:.0f}s")

    def step(name: str, fn) -> Any:
        check_budget()
        step_started = time.monotonic()
        try:
            detail = fn() or {}
        except DemoRuntimeError as failure:
            message = redact_text(failure, secrets)
            steps.append(
                {
                    "name": name,
                    "ok": False,
                    "elapsed_ms": int((time.monotonic() - step_started) * 1000),
                    "error": message,
                }
            )
            raise DemoRuntimeError(message) from failure
        except Exception as failure:  # noqa: BLE001 - 外层统一转成可验收的失败证据
            message = redact_text(f"{type(failure).__name__}: {failure}", secrets)
            steps.append(
                {
                    "name": name,
                    "ok": False,
                    "elapsed_ms": int((time.monotonic() - step_started) * 1000),
                    "error": message,
                }
            )
            raise DemoRuntimeError(message) from failure
        item = {
            "name": name,
            "ok": True,
            "elapsed_ms": int((time.monotonic() - step_started) * 1000),
        }
        item.update(detail)
        steps.append(item)
        check_budget()
        return detail

    buyer_token = ""
    agent_token = ""
    refund_id = ""
    try:
        def reset_seed() -> dict[str, Any]:
            status, body = http_json(
                "POST",
                bizmock_url + "/api/admin/demo/reset",
                headers={"X-Internal-Token": internal_token},
                timeout=30.0,
            )
            if status != 200 or not isinstance(body, dict):
                raise DemoRuntimeError(
                    "演示单复位失败：" + _describe_failure(status, body)
                )
            return {"httpStatus": status}

        step("reset_demo_seed", reset_seed)

        def login_buyer() -> dict[str, Any]:
            nonlocal buyer_token
            buyer_token, role = _login(base_url, BUYER_USER, password)
            secrets.append(buyer_token)
            return {"role": role}

        step("login_buyer", login_buyer)

        def login_agent() -> dict[str, Any]:
            nonlocal agent_token
            agent_token, role = _login(base_url, AGENT_USER, password)
            secrets.append(agent_token)
            return {"role": role}

        step("login_agent", login_agent)

        def switches_readback() -> dict[str, Any]:
            status, body = http_json(
                "GET",
                base_url + "/api/v1/support/ops/switches",
                token=agent_token,
                timeout=15.0,
            )
            if status != 200:
                raise DemoRuntimeError(
                    "/switches 读取失败：" + _describe_failure(status, body)
                )
            effective_mode, llm_base_url = _extract_switches(body)
            _assert_switches(mode, effective_mode, llm_base_url, env_file)
            state["effective_mode"] = effective_mode
            state["llm_base_url"] = llm_base_url
            return {"llmMode": effective_mode, "llmBaseUrl": llm_base_url}

        step("switches_readback", switches_readback)

        def buyer_chat() -> dict[str, Any]:
            status, body = http_json(
                "POST",
                base_url + "/api/v1/support/chat",
                body={
                    "query": BUYER_QUERY,
                    "idempotencyToken": "p0-demo-" + uuid.uuid4().hex,
                },
                token=buyer_token,
                headers={"X-Conversation-Id": "p0-demo-" + uuid.uuid4().hex},
                timeout=60.0,
            )
            if status != 200:
                raise DemoRuntimeError(
                    "买家退款申请失败：" + _describe_failure(status, body)
                )
            apply_step = _find_plan_step(body, "applyRefund")
            if apply_step is None:
                raise DemoRuntimeError("买家聊天没有产生 applyRefund 工具结果")
            tool_status = str(apply_step.get("status") or "")
            if tool_status != "PENDING_APPROVAL":
                raise DemoRuntimeError(
                    f"applyRefund 期望 PENDING_APPROVAL，实际 {tool_status or '-'}"
                )
            all_statuses = [
                str(item.get("status") or "")
                for item in (body.get("plan") or [])
                if isinstance(item, dict)
            ]
            if "PROCESSING" in all_statuses:
                raise DemoRuntimeError("受理阶段不应出现 PROCESSING")
            return {"tool": "applyRefund", "tool_status": tool_status}

        step("buyer_chat_apply_refund", buyer_chat)

        def pending_queue() -> dict[str, Any]:
            nonlocal refund_id
            status, body = http_json(
                "GET",
                base_url + "/api/v1/support/ops/refunds/pending",
                token=agent_token,
                timeout=15.0,
            )
            if status != 200 or not isinstance(body, list):
                raise DemoRuntimeError(
                    "坐席退款待审队列读取失败：" + _describe_failure(status, body)
                )
            match = next(
                (
                    row
                    for row in body
                    if isinstance(row, dict)
                    and str(row.get("orderNo")) == ORDER_NO
                    and row.get("status") == "PENDING_REVIEW"
                ),
                None,
            )
            if match is None:
                raise DemoRuntimeError("待审队列中没有订单 90001 的 PENDING_REVIEW 项")
            refund_id = str(match.get("refundId") or "")
            if not refund_id:
                raise DemoRuntimeError("待审队列项缺少 refundId")
            return {"orderNo": ORDER_NO, "refundId": refund_id, "status": "PENDING_REVIEW"}

        step("agent_pending_queue", pending_queue)

        def approve_refund() -> dict[str, Any]:
            encoded = urllib.parse.quote(refund_id, safe="")
            status, body = http_json(
                "POST",
                f"{base_url}/api/v1/support/ops/refunds/{encoded}/review",
                body={"decision": "APPROVE"},
                token=agent_token,
                timeout=30.0,
            )
            payload = body.get("payload") if isinstance(body, dict) else None
            review_status = payload.get("status") if isinstance(payload, dict) else None
            if status != 200 or review_status != "PROCESSING":
                raise DemoRuntimeError(
                    "坐席 APPROVE 未返回 PROCESSING："
                    + _describe_failure(status, body)
                    + (f" payload.status={review_status}" if review_status else "")
                )
            return {"refundId": refund_id, "status": "PROCESSING"}

        step("agent_approve_refund", approve_refund)

        def audit_readback() -> dict[str, Any]:
            query = urllib.parse.urlencode(
                {"action": "REFUND_APPROVED", "objectId": refund_id, "limit": "20"}
            )
            deadline = min(time.monotonic() + 10.0, started + BUDGET_SECONDS + 0.5)
            found: dict[str, Any] | None = None
            last_status = 0
            while True:
                status, body = http_json(
                    "GET",
                    f"{bizmock_url}/api/audit?{query}",
                    headers={
                        "X-Internal-Token": internal_token,
                        "X-Tenant-Id": TENANT,
                    },
                    timeout=10.0,
                )
                last_status = status
                if status == 200 and isinstance(body, list):
                    for row in body:
                        if (
                            isinstance(row, dict)
                            and row.get("action") == "REFUND_APPROVED"
                            and str(row.get("objectId")) == refund_id
                            and row.get("actorAuthenticated") is True
                            and row.get("actor") == AGENT_USER
                        ):
                            found = row
                            break
                if found is not None or time.monotonic() >= deadline:
                    break
                time.sleep(0.2)
            if found is None:
                raise DemoRuntimeError(
                    f"未找到 REFUND_APPROVED 的已认证坐席审计（最后审计查询 HTTP {last_status}）"
                )
            return {
                "action": "REFUND_APPROVED",
                "orderNo": ORDER_NO,
                "refundId": refund_id,
                "actor": AGENT_USER,
                "actorAuthenticated": True,
            }

        step("audit_refund_approved", audit_readback)

        def buyer_readback() -> dict[str, Any]:
            status, body = http_json(
                "GET",
                f"{base_url}/api/v1/support/orders/mine/{ORDER_NO}",
                token=buyer_token,
                timeout=15.0,
            )
            review = body.get("refundReview") if isinstance(body, dict) else None
            boundary = body.get("payoutBoundary") if isinstance(body, dict) else None
            if (
                status != 200
                or not isinstance(body, dict)
                or review != "RELEASED"
                or boundary != "PAYMENT_CHANNEL"
            ):
                raise DemoRuntimeError(
                    "买家订单读回不符合预期："
                    + _describe_failure(status, body)
                    + f" refundReview={review or '-'} payoutBoundary={boundary or '-'}"
                )
            return {
                "orderNo": ORDER_NO,
                "refundReview": "RELEASED",
                "payoutBoundary": "PAYMENT_CHANNEL",
            }

        step("buyer_order_readback", buyer_readback)

        total_elapsed = elapsed()
        if total_elapsed > BUDGET_SECONDS:
            check_budget()
        return {
            "ok": all(item.get("ok") for item in steps),
            "steps": steps,
            "elapsed_seconds": total_elapsed,
            "effective_mode": state["effective_mode"],
            "llm_base_url": state["llm_base_url"],
            "error": None,
        }
    except Exception as failure:  # noqa: BLE001 - 失败必须落证据而不是伪装成功
        total_elapsed = elapsed()
        message = redact_text(failure, secrets)
        if total_elapsed > BUDGET_SECONDS and not any(
            item.get("name") == "budget_90s" for item in steps
        ):
            steps.append(
                {
                    "name": "budget_90s",
                    "ok": False,
                    "elapsed_ms": int(total_elapsed * 1000),
                    "error": f"90 秒预算超时：{total_elapsed:.6f}s > {BUDGET_SECONDS:.0f}s",
                }
            )
        return {
            "ok": False,
            "steps": steps,
            "elapsed_seconds": total_elapsed,
            "effective_mode": state["effective_mode"],
            "llm_base_url": state["llm_base_url"],
            "error": message,
        }


def git_head_sha() -> str:
    try:
        result = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return "unknown"
    if getattr(result, "returncode", 1) != 0:
        return "unknown"
    sha = (result.stdout or "").strip()
    return sha or "unknown"


def build_evidence(
    *,
    requested_mode: str,
    effective_mode: str | None,
    llm_base_url: str | None,
    steps: list[dict[str, Any]],
    elapsed_seconds: float,
    ok: bool,
    error: str | None = None,
) -> dict[str, Any]:
    boundary_by_mode = {
        "demo": "demo 模式 / 合成数据 / 未真退款 / 未发邮件 / 未连外部模型",
        "dev": "dev 模式（真实模型端点配置）/ 合成数据 / 未真退款 / 未发邮件；本场景不证明模型质量",
        "local": "local 模式（Ollama 配置）/ 合成数据 / 未真退款 / 未发邮件；本场景不证明模型质量",
    }
    evidence: dict[str, Any] = {
        "headSha": git_head_sha(),
        "generatedAt": datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z"),
        "mode": requested_mode,
        "requested_mode": requested_mode,
        "effective_mode": effective_mode,
        "llmMode": effective_mode,
        "llmBaseUrl": llm_base_url,
        "steps": steps,
        "elapsedSeconds": elapsed_seconds,
        "elapsed_seconds": elapsed_seconds,
        "budgetSeconds": BUDGET_SECONDS,
        "ok": bool(ok),
        "boundary": boundary_by_mode.get(requested_mode, "演示环境 / 合成数据"),
    }
    if error:
        evidence["error"] = redact_text(error)
    return _sanitize_evidence(evidence)


def write_evidence(path: Path | str, evidence: dict[str, Any]) -> Path:
    destination = Path(path)
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(
        json.dumps(evidence, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
        newline="\n",
    )
    return destination


def _print_summary(
    *,
    base_url: str,
    mode: str,
    result: dict[str, Any],
    evidence_path: Path,
) -> None:
    elapsed = float(result.get("elapsed_seconds") or 0.0)
    print(f"\nAftercare-P0 演示闭环 · mode={mode}")
    print(f"产品入口：{base_url}/")
    print(
        f"有效模式：{result.get('effective_mode') or '-'}  "
        f"LLM 端点：{result.get('llm_base_url') or '-'}"
    )
    print(f"elapsed_seconds={elapsed:.3f}s（预算 {BUDGET_SECONDS:.0f}s）")
    for item in result.get("steps") or []:
        mark = "OK" if item.get("ok") else "FAIL"
        name = item.get("name", "step")
        detail = ""
        if item.get("refundId"):
            detail = f" refundId={item['refundId']}"
        if item.get("tool_status"):
            detail += f" status={item['tool_status']}"
        if item.get("error"):
            detail += f" error={item['error']}"
        print(f"  [{mark}] {name}{detail}")
    print(f"证据：{evidence_path}")


def run(args: argparse.Namespace) -> int:
    env_file = Path(args.env_file).expanduser()
    if not env_file.is_absolute():
        env_file = (Path.cwd() / env_file).resolve()
    base_url = normalize_loopback_url(args.base_url, "--base-url")
    bizmock_url = normalize_loopback_url(args.bizmock_url, "--bizmock-url")
    mode = args.mode
    evidence_path = Path(args.evidence).expanduser()
    if not evidence_path.is_absolute():
        evidence_path = (Path.cwd() / evidence_path).resolve()

    if mode == "dev":
        validate_dev_key(env_file)
        validate_dev_base_url(env_file, allow_bootstrap_default=args.up)
    if mode == "local":
        validate_local_preflight()
    if args.up:
        validate_up_prerequisites(mode, env_file)
        print("bootstrap env ...", flush=True)
        run_bootstrap(env_file)
        if mode == "dev":
            validate_dev_key(env_file)
            validate_dev_base_url(env_file)
        print("starting docker compose --profile full (first build may take several minutes) ...", flush=True)
        run_compose(mode, env_file)

    password, internal_token = validate_runtime_credentials(env_file)
    timeout = float(args.wait_seconds) if args.wait_seconds is not None else (240.0 if args.up else 10.0)
    print(f"waiting for stack readiness (timeout {timeout:.0f}s) ...", flush=True)
    try:
        wait_for_stack(base_url, bizmock_url, timeout)
    except DemoRuntimeError as failure:
        evidence = build_evidence(
            requested_mode=mode,
            effective_mode=None,
            llm_base_url=None,
            steps=[],
            elapsed_seconds=0.0,
            ok=False,
            error=str(failure),
        )
        write_evidence(evidence_path, evidence)
        raise

    result = run_scenario(
        base_url=base_url,
        bizmock_url=bizmock_url,
        mode=mode,
        password=password,
        internal_token=internal_token,
        env_file=env_file,
    )
    elapsed = float(result.get("elapsed_seconds") or 0.0)
    ok = bool(result.get("ok")) and elapsed <= BUDGET_SECONDS
    error = result.get("error")
    if elapsed > BUDGET_SECONDS and not error:
        error = f"90 秒预算超时：{elapsed:.6f}s > {BUDGET_SECONDS:.0f}s"
    evidence = build_evidence(
        requested_mode=mode,
        effective_mode=result.get("effective_mode"),
        llm_base_url=result.get("llm_base_url"),
        steps=result.get("steps") or [],
        elapsed_seconds=elapsed,
        ok=ok,
        error=error,
    )
    write_evidence(evidence_path, evidence)
    _print_summary(base_url=base_url, mode=mode, result=result, evidence_path=evidence_path)
    if not ok:
        raise DemoRuntimeError(error or "场景断言未通过")
    print("PASS: Aftercare-P0 90 秒演示闭环通过")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Aftercare-P0 90 秒演示闭环（默认 demo，仅回环，不真退款/不外部发送）"
    )
    parser.add_argument("--up", action="store_true", help="bootstrap env 并用 docker compose 起 full 栈")
    parser.add_argument("--mode", choices=("demo", "dev", "local"), default="demo",
                        help="LLM 模式：demo（默认安全）、dev（需 key/base-url）、local（Ollama qwen2.5:3b）")
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL, help="网关回环地址，默认 http://127.0.0.1:8082")
    parser.add_argument("--bizmock-url", default=DEFAULT_BIZMOCK_URL,
                        help="biz-mock 回环地址，默认 http://127.0.0.1:8091")
    parser.add_argument("--evidence", default=str(DEFAULT_EVIDENCE), help="证据 JSON 输出路径")
    parser.add_argument("--env-file", default=str(ENV_FILE), help=".env 路径（默认仓库根 .env）")
    parser.add_argument("--wait-seconds", type=float, default=None,
                        help="等待栈就绪的秒数（--up 默认 240，否则 10）")
    return parser


def main(argv: list[str] | None = None) -> int:
    _reconfigure_stdio()
    args = build_parser().parse_args(argv)
    try:
        return run(args)
    except PreflightError as failure:
        print(f"PREFLIGHT FAILED: {failure}", file=sys.stderr)
        return 2
    except DemoRuntimeError as failure:
        print(f"DEMO FAILED: {failure}", file=sys.stderr)
        return 1
    except Exception as failure:  # noqa: BLE001 - 避免把未脱敏的异常细节直接打到终端
        print(f"DEMO FAILED: {type(failure).__name__}: {redact_text(failure)}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
