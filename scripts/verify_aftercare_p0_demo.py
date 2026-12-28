#!/usr/bin/env python3
"""Aftercare-P0 演示闭环（item 281）的 0-token、纯 stdlib 自检。

不启真实栈、不联网、不读取仓库 .env、不调用任何真实模型或外部服务。覆盖：
  - .env.example → bootstrap_env.py --force 的默认 Mock 安全口径；
  - dev 缺/占位 key 与空 base-url 的启动前 fail-fast（不触发 compose）；
  - local 预检 Ollama qwen2.5:3b；--up 前置缺失项；
  - 非回环地址拒绝、运行时凭据缺失的错误口径；
  - 用本地 ThreadingHTTPServer 假栈证明 90 秒退款审批主场景、重复运行、失败与超时；
  - 证据字段、脱敏、来源边界与脚本静态无外部依赖约束。

用法：
  python scripts/verify_aftercare_p0_demo.py -v
"""

from __future__ import annotations

import ast
import io
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from contextlib import contextmanager, redirect_stderr, redirect_stdout
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from unittest import mock
from urllib.parse import parse_qs, urlparse

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from scripts import aftercare_p0_demo as demo  # noqa: E402

SCRIPT = ROOT / "scripts" / "aftercare_p0_demo.py"
BOOTSTRAP = ROOT / "scripts" / "bootstrap_env.py"
ENV_EXAMPLE = ROOT / ".env.example"
APPLICATION_YML = ROOT / "shoppilot-gateway" / "src" / "main" / "resources" / "application.yml"

DEMO_PASSWORD = "verify-demo-password-not-a-secret"
INTERNAL_TOKEN = "verify-internal-token-not-a-secret"
OPS_TOKEN = "verify-ops-token-not-a-secret"
BUYER_TOKEN = "verify-buyer-jwt-not-a-secret"
AGENT_TOKEN = "verify-agent-jwt-not-a-secret"
REFUND_ID = "4242"


def _run_bootstrap(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(BOOTSTRAP), *args],
        cwd=ROOT,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=30,
        check=False,
    )


class FakeStack:
    """只实现 AC6 主场景用到的回环 HTTP 路由；不连接任何真实服务。"""

    def __init__(
        self,
        *,
        llm_mode: str = "demo",
        llm_base_url: str = "mock://none",
        apply_status: str = "PENDING_APPROVAL",
        pending_present: bool = True,
        actor_authenticated: bool = True,
        delay_seconds: float = 0.0,
    ) -> None:
        self.llm_mode = llm_mode
        self.llm_base_url = llm_base_url
        self.apply_status = apply_status
        self.pending_present = pending_present
        self.actor_authenticated = actor_authenticated
        self.delay_seconds = delay_seconds
        self.resets = 0
        self.chat_bodies: list[dict[str, Any]] = []
        self.review_bodies: list[dict[str, Any]] = []
        self.seen_headers: list[dict[str, str]] = []
        self._server: ThreadingHTTPServer | None = None
        self._thread: threading.Thread | None = None

    @property
    def url(self) -> str:
        assert self._server is not None
        return f"http://127.0.0.1:{self._server.server_address[1]}"

    def __enter__(self) -> "FakeStack":
        stack = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, _format: str, *args: Any) -> None:
                return

            def _headers(self) -> dict[str, str]:
                return {key.lower(): value for key, value in self.headers.items()}

            def _send(self, status: int, payload: Any) -> None:
                raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def _body(self) -> dict[str, Any]:
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length <= 0:
                    return {}
                raw = self.rfile.read(length).decode("utf-8", "replace")
                try:
                    parsed = json.loads(raw)
                except json.JSONDecodeError:
                    return {}
                return parsed if isinstance(parsed, dict) else {}

            def do_GET(self) -> None:  # noqa: N802 - BaseHTTPRequestHandler API
                headers = self._headers()
                stack.seen_headers.append(headers)
                parsed = urlparse(self.path)
                if stack.delay_seconds:
                    time.sleep(stack.delay_seconds)
                if parsed.path.endswith("/actuator/health/readiness"):
                    self._send(200, {"status": "UP"})
                    return
                if parsed.path == "/api/v1/support/ops/switches":
                    if headers.get("authorization") != "Bearer " + AGENT_TOKEN:
                        self._send(403, {"code": "role.denied"})
                        return
                    self._send(200, {
                        "llmMode": stack.llm_mode,
                        "llmBaseUrl": stack.llm_base_url,
                    })
                    return
                if parsed.path == "/api/v1/support/ops/refunds/pending":
                    if headers.get("authorization") != "Bearer " + AGENT_TOKEN:
                        self._send(403, {"code": "role.denied"})
                        return
                    rows = []
                    if stack.pending_present:
                        rows.append({
                            "refundId": REFUND_ID,
                            "orderNo": "90001",
                            "status": "PENDING_REVIEW",
                        })
                    self._send(200, rows)
                    return
                if parsed.path == "/api/audit":
                    if headers.get("x-internal-token") != INTERNAL_TOKEN or headers.get("x-tenant-id") != "T001":
                        self._send(403, {"code": "internal.denied"})
                        return
                    query = parse_qs(parsed.query)
                    action = (query.get("action") or [""])[0]
                    object_id = (query.get("objectId") or [""])[0]
                    rows = []
                    if action == "REFUND_APPROVED" and object_id == REFUND_ID:
                        rows.append({
                            "eventId": "evt-verify-1",
                            "action": "REFUND_APPROVED",
                            "objectType": "REFUND",
                            "objectId": REFUND_ID,
                            "actor": "agent",
                            "actorAuthenticated": stack.actor_authenticated,
                        })
                    self._send(200, rows)
                    return
                if parsed.path == "/api/v1/support/orders/mine/90001":
                    if headers.get("authorization") != "Bearer " + BUYER_TOKEN:
                        self._send(403, {"code": "role.denied"})
                        return
                    self._send(200, {
                        "orderNo": "90001",
                        "refundReview": "RELEASED",
                        "payoutBoundary": "PAYMENT_CHANNEL",
                    })
                    return
                self._send(404, {"code": "not_found"})

            def do_POST(self) -> None:  # noqa: N802 - BaseHTTPRequestHandler API
                headers = self._headers()
                stack.seen_headers.append(headers)
                parsed = urlparse(self.path)
                body = self._body()
                if stack.delay_seconds:
                    time.sleep(stack.delay_seconds)
                if parsed.path == "/api/admin/demo/reset":
                    if headers.get("x-internal-token") != INTERNAL_TOKEN:
                        self._send(403, {"code": "internal.denied"})
                        return
                    stack.resets += 1
                    self._send(200, {"reset": True})
                    return
                if parsed.path == "/auth/login":
                    username = body.get("username")
                    if body.get("password") != DEMO_PASSWORD or body.get("tenantId") != "T001":
                        self._send(401, {"code": "auth.invalid"})
                        return
                    if username == "buyer":
                        self._send(200, {"token": BUYER_TOKEN, "role": "BUYER"})
                        return
                    if username == "agent":
                        self._send(200, {"token": AGENT_TOKEN, "role": "AGENT"})
                        return
                    self._send(401, {"code": "auth.invalid"})
                    return
                if parsed.path == "/api/v1/support/chat":
                    if headers.get("authorization") != "Bearer " + BUYER_TOKEN:
                        self._send(403, {"code": "role.denied"})
                        return
                    stack.chat_bodies.append(body)
                    self._send(200, {
                        "answer": "退款申请已受理，等待人工审核；到账由支付渠道处理。",
                        "plan": [{"tool": "applyRefund", "status": stack.apply_status}],
                    })
                    return
                if parsed.path == f"/api/v1/support/ops/refunds/{REFUND_ID}/review":
                    if headers.get("authorization") != "Bearer " + AGENT_TOKEN:
                        self._send(403, {"code": "role.denied"})
                        return
                    stack.review_bodies.append(body)
                    decision = str(body.get("decision") or "")
                    status = "PROCESSING" if decision.upper() == "APPROVE" else "REJECTED"
                    self._send(200, {
                        "tool": "applyRefund",
                        "status": "OK",
                        "payload": {
                            "refundId": REFUND_ID,
                            "orderNo": "90001",
                            "status": status,
                        },
                    })
                    return
                self._send(404, {"code": "not_found"})

        self._server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self._server.daemon_threads = True
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self

    def __exit__(self, *_exc: object) -> None:
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
        if self._thread is not None:
            self._thread.join(timeout=5)


class AftercareP0VerifyTest(unittest.TestCase):
    @contextmanager
    def clean_env(self, **overrides: str):
        env = {key: value for key, value in os.environ.items() if not key.startswith("SHOPPILOT_")}
        env.update(overrides)
        with mock.patch.dict(os.environ, env, clear=True):
            yield env

    def test_env_template_and_bootstrap_generated_env_are_mock_safe(self) -> None:
        template_lines = ENV_EXAMPLE.read_text(encoding="utf-8").splitlines()
        active = [line for line in template_lines if line.strip() and not line.lstrip().startswith("#")]
        template = demo.parse_env_file(ENV_EXAMPLE)
        self.assertEqual(template.get("SHOPPILOT_LLM_MODE"), "demo")
        self.assertEqual(template.get("SHOPPILOT_LLM_API_KEY"), "")
        self.assertEqual(template.get("SHOPPILOT_IM_FEISHU_ENABLED"), "false")
        self.assertEqual(template.get("SHOPPILOT_IM_FEISHU_APP_ID"), "")
        self.assertEqual(template.get("SHOPPILOT_IM_FEISHU_APP_SECRET"), "")
        self.assertFalse(any("sk-replace-me" in line for line in active))
        self.assertFalse(any("replace-with-feishu" in line.lower() for line in active))

        with tempfile.TemporaryDirectory() as temp_dir:
            env_path = Path(temp_dir) / ".env"
            generated = _run_bootstrap("--force", "--env", str(env_path))
            self.assertEqual(generated.returncode, 0, generated.stdout + generated.stderr)
            values = demo.parse_env_file(env_path)
            self.assertEqual(values.get("SHOPPILOT_LLM_MODE"), "demo")
            self.assertEqual(values.get("SHOPPILOT_LLM_API_KEY"), "")
            self.assertEqual(values.get("SHOPPILOT_IM_FEISHU_ENABLED"), "false")
            self.assertEqual(values.get("SHOPPILOT_IM_FEISHU_APP_ID"), "")
            self.assertEqual(values.get("SHOPPILOT_IM_FEISHU_APP_SECRET"), "")
            self.assertFalse(any(v.startswith("sk-replace-me") or "replace-with-" in v
                                 for v in values.values()))
            checked = _run_bootstrap("--check", "--env", str(env_path))
            self.assertEqual(checked.returncode, 0, checked.stdout + checked.stderr)

            # 占位 key 出现在已有 .env 时：--check 必须红，--force 清空但不覆盖其它生成值。
            kept_token = values["SHOPPILOT_INTERNAL_TOKEN"]
            env_path.write_text(
                env_path.read_text(encoding="utf-8").replace(
                    "SHOPPILOT_LLM_API_KEY=", "SHOPPILOT_LLM_API_KEY=sk-replace-me"
                ),
                encoding="utf-8",
                newline="\n",
            )
            placeholder_check = _run_bootstrap("--check", "--env", str(env_path))
            self.assertEqual(placeholder_check.returncode, 1)
            self.assertIn("SHOPPILOT_LLM_API_KEY", placeholder_check.stdout)
            repaired = _run_bootstrap("--force", "--env", str(env_path))
            self.assertEqual(repaired.returncode, 0, repaired.stdout + repaired.stderr)
            repaired_values = demo.parse_env_file(env_path)
            self.assertEqual(repaired_values.get("SHOPPILOT_LLM_API_KEY"), "")
            self.assertEqual(repaired_values.get("SHOPPILOT_INTERNAL_TOKEN"), kept_token)

            # 非占位真实 key 原样保留（便于用户显式切 dev），脚本不读取也不打印其值。
            env_path.write_text(
                env_path.read_text(encoding="utf-8").replace(
                    "SHOPPILOT_LLM_API_KEY=", "SHOPPILOT_LLM_API_KEY=verify-local-nonplaceholder-key"
                ),
                encoding="utf-8",
                newline="\n",
            )
            preserved = _run_bootstrap("--force", "--env", str(env_path))
            self.assertEqual(preserved.returncode, 0, preserved.stdout + preserved.stderr)
            self.assertEqual(
                demo.parse_env_file(env_path).get("SHOPPILOT_LLM_API_KEY"),
                "verify-local-nonplaceholder-key",
            )

    def test_default_gateway_config_and_jvm_evidence_anchors(self) -> None:
        yaml = APPLICATION_YML.read_text(encoding="utf-8")
        self.assertIn("mode: ${SHOPPILOT_LLM_MODE:demo}", yaml)
        self.assertIn("local-model: ${SHOPPILOT_LOCAL_LLM_MODEL:qwen2.5:3b}", yaml)
        guard_test = (
            ROOT / "shoppilot-gateway" / "src" / "test" / "java" / "com" / "shoppilot"
            / "gateway" / "llm" / "LlmModeGuardTest.java"
        ).read_text(encoding="utf-8")
        for anchor in (
            "demoModeNeverCallsExternalEndpoint",
            "devRejectsMissingAndPlaceholderKeysBeforeAnyCall",
            "devModeProvesRealClientBranchWithFakeEndpoint",
        ):
            self.assertIn(anchor, guard_test)
        feishu_test = (
            ROOT / "shoppilot-gateway" / "src" / "test" / "java" / "com" / "shoppilot"
            / "gateway" / "channel" / "FeishuLongConnectionClientJvmTest.java"
        ).read_text(encoding="utf-8")
        self.assertIn("startTreatsPlaceholderCredentialsAsBlankOnLoopback", feishu_test)
        self.assertIn("startRejectsPlaceholderCredentialsOnNonLoopback", feishu_test)

    def test_dev_preflight_fails_fast_without_side_effects(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            for index, key_line in enumerate((
                "",
                "SHOPPILOT_LLM_API_KEY=",
                "SHOPPILOT_LLM_API_KEY=   ",
                "SHOPPILOT_LLM_API_KEY=sk-replace-me",
                "SHOPPILOT_LLM_API_KEY=replace-with-test-key",
            )):
                env_path = root / f"dev-{index}.env"
                env_path.write_text(
                    "SHOPPILOT_LLM_MODE=dev\n"
                    "SHOPPILOT_LLM_BASE_URL=http://127.0.0.1:9999/v1\n"
                    + (key_line + "\n" if key_line else ""),
                    encoding="utf-8",
                    newline="\n",
                )
                with self.clean_env(), \
                        mock.patch.object(demo.subprocess, "run",
                                          side_effect=AssertionError("dev preflight must not run subprocess")), \
                        mock.patch.object(demo.shutil, "which",
                                          side_effect=AssertionError("dev preflight must not probe tools")):
                    args = demo.build_parser().parse_args([
                        "--up", "--mode", "dev", "--env-file", str(env_path),
                        "--evidence", str(root / "should-not-exist.json"),
                    ])
                    with self.assertRaises(demo.PreflightError) as caught:
                        demo.run(args)
                message = str(caught.exception)
                self.assertIn("SHOPPILOT_LLM_API_KEY", message)
                self.assertIn("dev", message)
                self.assertFalse((root / "should-not-exist.json").exists())

            env_path = root / "dev-empty-base.env"
            env_path.write_text(
                "SHOPPILOT_LLM_MODE=dev\n"
                "SHOPPILOT_LLM_API_KEY=verify-nonplaceholder-key\n"
                "SHOPPILOT_LLM_BASE_URL=\n",
                encoding="utf-8",
                newline="\n",
            )
            with self.clean_env():
                args = demo.build_parser().parse_args([
                    "--up", "--mode", "dev", "--env-file", str(env_path),
                    "--evidence", str(root / "should-not-exist-2.json"),
                ])
                with self.assertRaises(demo.PreflightError) as caught:
                    demo.run(args)
            self.assertIn("SHOPPILOT_LLM_BASE_URL", str(caught.exception))
            self.assertIn("dev", str(caught.exception))
            self.assertFalse((root / "should-not-exist-2.json").exists())

    def test_dev_cli_missing_key_exits_2_and_never_starts_compose(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir, self.clean_env() as env:
            env_path = Path(temp_dir) / ".env"
            env_path.write_text("SHOPPILOT_LLM_MODE=dev\nSHOPPILOT_LLM_BASE_URL=http://127.0.0.1:9999/v1\n",
                                encoding="utf-8", newline="\n")
            result = subprocess.run(
                [sys.executable, str(SCRIPT), "--up", "--mode", "dev",
                 "--env-file", str(env_path), "--evidence", str(Path(temp_dir) / "evidence.json")],
                cwd=ROOT,
                env=env,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=30,
                check=False,
            )
        combined = result.stdout + result.stderr
        self.assertEqual(result.returncode, 2, combined)
        self.assertIn("SHOPPILOT_LLM_API_KEY", combined)
        self.assertIn("dev", combined)
        self.assertNotIn("starting docker compose", combined)
        self.assertNotIn("bootstrap env", combined)

    def test_local_preflight_requires_ollama_and_qwen25_3b(self) -> None:
        with mock.patch.object(demo.shutil, "which", return_value=None):
            with self.assertRaises(demo.PreflightError) as caught:
                demo.validate_local_preflight()
        self.assertIn("qwen2.5:3b", str(caught.exception))
        self.assertIn("demo", str(caught.exception))

        missing_model = subprocess.CompletedProcess(
            ["ollama", "list"], 0, "NAME ID SIZE\nbge-m3:latest abc 1.2 GB\n", ""
        )
        with mock.patch.object(demo.shutil, "which", return_value="ollama"), \
                mock.patch.object(demo, "_run_capture", return_value=missing_model):
            with self.assertRaises(demo.PreflightError) as caught:
                demo.validate_local_preflight()
        self.assertIn("qwen2.5:3b", str(caught.exception))
        self.assertIn("ollama pull qwen2.5:3b", str(caught.exception))

        present_model = subprocess.CompletedProcess(
            ["ollama", "list"], 0,
            "NAME ID SIZE\nbge-m3:latest abc 1.2 GB\nqwen2.5:3b def 1.9 GB\n", ""
        )
        with mock.patch.object(demo.shutil, "which", return_value="ollama"), \
                mock.patch.object(demo, "_run_capture", return_value=present_model):
            demo.validate_local_preflight()

    def test_local_cli_preflight_without_up_exits_2_before_any_stack_probe(self) -> None:
        with self.clean_env(), \
                mock.patch.object(demo.shutil, "which", return_value=None), \
                mock.patch.object(demo, "wait_for_stack",
                                  side_effect=AssertionError("local 预检失败时不得探测或启动栈")), \
                mock.patch.object(demo.subprocess, "run",
                                  side_effect=AssertionError("local 预检失败时不得调用子进程")):
            stdout = io.StringIO()
            stderr = io.StringIO()
            with redirect_stdout(stdout), redirect_stderr(stderr):
                exit_code = demo.main(["--mode", "local", "--evidence", "should-not-exist.json"])
        self.assertEqual(exit_code, 2, stdout.getvalue() + stderr.getvalue())
        combined = stdout.getvalue() + stderr.getvalue()
        self.assertIn("qwen2.5:3b", combined)
        self.assertIn("demo", combined)

    def test_up_prerequisites_report_dependencies_and_allow_sidecar(self) -> None:
        with self.clean_env(), \
                mock.patch.object(demo, "docker_compose_problem", return_value="Docker Compose（未找到 docker）"), \
                mock.patch.object(demo, "_ollama_models", return_value=(False, "")):
            with self.assertRaises(demo.PreflightError) as caught:
                demo.validate_up_prerequisites("demo", None)
        message = str(caught.exception)
        self.assertIn("Docker Compose", message)
        self.assertIn("Ollama", message)
        self.assertIn("bge-m3", message)
        self.assertIn("SHOPPILOT_EMBEDDING_SIDECAR_URL", message)

        with self.clean_env(SHOPPILOT_EMBEDDING_SIDECAR_URL="http://127.0.0.1:8110"), \
                mock.patch.object(demo, "docker_compose_problem", return_value=None), \
                mock.patch.object(demo, "_ollama_models",
                                  side_effect=AssertionError("sidecar 已配置时不应要求 Ollama")):
            demo.validate_up_prerequisites("demo", None)

    def test_loopback_only_and_runtime_credentials_fail_closed(self) -> None:
        self.assertTrue(demo.is_loopback_url("http://127.0.0.1:8082"))
        self.assertTrue(demo.is_loopback_url("http://localhost:8082"))
        self.assertTrue(demo.is_loopback_url("http://[::1]:8082"))
        self.assertFalse(demo.is_loopback_url("http://10.0.0.5:8082"))
        self.assertFalse(demo.is_loopback_url("https://example.com"))
        self.assertFalse(demo.is_loopback_url("file:///tmp/x"))

        with self.clean_env(), \
                mock.patch.object(demo.subprocess, "run",
                                  side_effect=AssertionError("非回环地址必须在任何子进程前拒绝")):
            with self.assertRaises(demo.PreflightError) as caught:
                demo.run(demo.build_parser().parse_args(
                    ["--mode", "demo", "--base-url", "http://10.0.0.5:8082"]
                ))
        self.assertIn("仅允许回环", str(caught.exception))

        with self.clean_env():
            with self.assertRaises(demo.PreflightError) as caught:
                demo.validate_runtime_credentials(None)
        message = str(caught.exception)
        self.assertIn("SHOPPILOT_IDENTITY_DEMO_PASSWORD", message)
        self.assertIn("SHOPPILOT_INTERNAL_TOKEN", message)
        self.assertNotIn("bootstrap_env.py", message.split("；")[0])

    def test_compose_and_one_command_flow_order(self) -> None:
        self.assertEqual(
            demo.compose_command(demo.ENV_FILE),
            ["docker", "compose", "--profile", "full", "up", "-d", "--build", "--wait"],
        )
        custom = demo.compose_command(ROOT / "tmp-custom.env")
        self.assertIn("--env-file", custom)
        self.assertEqual(custom[-6:], ["--profile", "full", "up", "-d", "--build", "--wait"])

        calls: list[str] = []
        captured: dict[str, Any] = {}

        def fake_compose(mode: str, env_file: Path | str) -> None:
            calls.append("compose")
            captured["mode"] = mode
            captured["env_file"] = str(env_file)

        def fake_wait(base: str, biz: str, timeout: float) -> None:
            calls.append("wait")
            captured["wait_timeout"] = timeout

        def fake_scenario(**kwargs: Any) -> dict[str, Any]:
            calls.append("scenario")
            return {
                "ok": True,
                "steps": [{"name": "reset_demo_seed", "ok": True}],
                "elapsed_seconds": 1.25,
                "effective_mode": "demo",
                "llm_base_url": "mock://none",
                "error": None,
            }

        def fake_write(path: Path | str, evidence: dict[str, Any]) -> Path:
            calls.append("write")
            captured["evidence"] = evidence
            return Path(path)

        with tempfile.TemporaryDirectory() as temp_dir, self.clean_env():
            evidence_path = Path(temp_dir) / "evidence.json"
            args = demo.build_parser().parse_args([
                "--up", "--mode", "demo", "--evidence", str(evidence_path),
                "--env-file", str(Path(temp_dir) / ".env"),
            ])
            with mock.patch.object(demo, "validate_up_prerequisites",
                                   side_effect=lambda *_a, **_k: calls.append("prereq")), \
                    mock.patch.object(demo, "run_bootstrap",
                                      side_effect=lambda *_a, **_k: calls.append("bootstrap")), \
                    mock.patch.object(demo, "run_compose", side_effect=fake_compose), \
                    mock.patch.object(demo, "validate_runtime_credentials",
                                      return_value=(DEMO_PASSWORD, INTERNAL_TOKEN)), \
                    mock.patch.object(demo, "wait_for_stack", side_effect=fake_wait), \
                    mock.patch.object(demo, "run_scenario", side_effect=fake_scenario), \
                    mock.patch.object(demo, "build_evidence",
                                      side_effect=lambda **kwargs: {"ok": kwargs["ok"]}), \
                    mock.patch.object(demo, "write_evidence", side_effect=fake_write), \
                    mock.patch.object(demo, "_print_summary"), \
                    redirect_stdout(io.StringIO()):
                self.assertEqual(demo.run(args), 0)
        self.assertEqual(calls, ["prereq", "bootstrap", "compose", "wait", "scenario", "write"])
        self.assertEqual(captured["mode"], "demo")
        self.assertEqual(captured["evidence"]["ok"], True)

    def test_run_compose_injects_requested_llm_mode_and_custom_env_file(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            env_path = Path(temp_dir) / ".env"
            captured: dict[str, Any] = {}

            def fake_run(command: list[str], **kwargs: Any) -> subprocess.CompletedProcess[str]:
                captured["command"] = command
                captured["env"] = kwargs.get("env") or {}
                return subprocess.CompletedProcess(command, 0, "", "")

            with mock.patch.object(demo.subprocess, "run", side_effect=fake_run):
                demo.run_compose("dev", env_path)

        self.assertEqual(captured["env"].get("SHOPPILOT_LLM_MODE"), "dev")
        self.assertIn("--env-file", captured["command"])
        self.assertEqual(captured["command"][-6:], ["--profile", "full", "up", "-d", "--build", "--wait"])

    def test_switches_assertions_cover_demo_dev_local(self) -> None:
        demo._assert_switches("demo", "demo", "mock://none", None)
        with self.assertRaises(demo.DemoRuntimeError):
            demo._assert_switches("demo", "demo", "https://dashscope.aliyuncs.com/v1", None)
        with self.assertRaises(demo.DemoRuntimeError):
            demo._assert_switches("demo", "dev", "mock://none", None)

        with tempfile.TemporaryDirectory() as temp_dir:
            env_path = Path(temp_dir) / ".env"
            env_path.write_text(
                "SHOPPILOT_LLM_MODE=dev\nSHOPPILOT_LLM_BASE_URL=http://127.0.0.1:9999/v1\n",
                encoding="utf-8",
                newline="\n",
            )
            with self.clean_env():
                demo._assert_switches("dev", "dev", "http://127.0.0.1:9999/v1/", env_path)
                with self.assertRaises(demo.DemoRuntimeError):
                    demo._assert_switches("dev", "dev", "http://127.0.0.1:8888/v1", env_path)

        demo._assert_switches("local", "local", "http://127.0.0.1:11434", None)
        demo._assert_switches("local", "local", "http://host.docker.internal:11434", None)
        with self.assertRaises(demo.DemoRuntimeError):
            demo._assert_switches("local", "local", "https://dashscope.aliyuncs.com/v1", None)

    def _scenario(self, stack: FakeStack) -> dict[str, Any]:
        return demo.run_scenario(
            base_url=stack.url,
            bizmock_url=stack.url,
            mode="demo",
            password=DEMO_PASSWORD,
            internal_token=INTERNAL_TOKEN,
            env_file=None,
        )

    def test_scenario_happy_path_repeatable_and_evidence_redacted(self) -> None:
        with FakeStack() as stack, self.clean_env():
            first = self._scenario(stack)
            second = self._scenario(stack)
        for result in (first, second):
            self.assertTrue(result["ok"], result)
            self.assertLessEqual(result["elapsed_seconds"], 90.0)
            self.assertEqual(result["effective_mode"], "demo")
            self.assertEqual(result["llm_base_url"], "mock://none")
            self.assertEqual(
                [step["name"] for step in result["steps"]],
                [
                    "reset_demo_seed",
                    "login_buyer",
                    "login_agent",
                    "switches_readback",
                    "buyer_chat_apply_refund",
                    "agent_pending_queue",
                    "agent_approve_refund",
                    "audit_refund_approved",
                    "buyer_order_readback",
                ],
            )
        self.assertEqual(stack.resets, 2)
        self.assertEqual(len(stack.chat_bodies), 2)
        self.assertNotEqual(
            stack.chat_bodies[0]["idempotencyToken"],
            stack.chat_bodies[1]["idempotencyToken"],
        )
        self.assertEqual(stack.chat_bodies[0]["query"], demo.BUYER_QUERY)
        self.assertEqual(stack.review_bodies[0], {"decision": "APPROVE"})

        with mock.patch.object(demo, "git_head_sha", return_value="a" * 40):
            evidence = demo.build_evidence(
                requested_mode="demo",
                effective_mode="demo",
                llm_base_url="mock://none",
                steps=first["steps"],
                elapsed_seconds=first["elapsed_seconds"],
                ok=True,
            )
        dumped = json.dumps(evidence, ensure_ascii=False)
        self.assertEqual(evidence["headSha"], "a" * 40)
        self.assertEqual(evidence["mode"], "demo")
        self.assertEqual(evidence["requested_mode"], "demo")
        self.assertEqual(evidence["effective_mode"], "demo")
        self.assertEqual(evidence["elapsedSeconds"], evidence["elapsed_seconds"])
        self.assertTrue(evidence["ok"])
        self.assertIn("demo 模式", evidence["boundary"])
        self.assertIn("未真退款", evidence["boundary"])
        self.assertIn("未发邮件", evidence["boundary"])
        self.assertIn("未连外部模型", evidence["boundary"])
        for secret in (DEMO_PASSWORD, INTERNAL_TOKEN, BUYER_TOKEN, AGENT_TOKEN):
            self.assertNotIn(secret, dumped)

    def test_demo_cli_repeats_and_writes_evidence(self) -> None:
        with FakeStack() as stack, self.clean_env(), tempfile.TemporaryDirectory() as temp_dir:
            env_path = Path(temp_dir) / ".env"
            env_path.write_text(
                "SHOPPILOT_LLM_MODE=demo\n"
                f"SHOPPILOT_IDENTITY_DEMO_PASSWORD={DEMO_PASSWORD}\n"
                f"SHOPPILOT_INTERNAL_TOKEN={INTERNAL_TOKEN}\n",
                encoding="utf-8",
                newline="\n",
            )
            evidence_path = Path(temp_dir) / "evidence.json"
            for _ in range(2):
                stdout = io.StringIO()
                with redirect_stdout(stdout), redirect_stderr(io.StringIO()):
                    exit_code = demo.main([
                        "--mode", "demo",
                        "--base-url", stack.url,
                        "--bizmock-url", stack.url,
                        "--env-file", str(env_path),
                        "--evidence", str(evidence_path),
                        "--wait-seconds", "5",
                    ])
                self.assertEqual(exit_code, 0, stdout.getvalue())
                evidence = json.loads(evidence_path.read_text(encoding="utf-8"))
                self.assertTrue(evidence["ok"])
                self.assertEqual(evidence["mode"], "demo")
                self.assertEqual(evidence["effective_mode"], "demo")
                self.assertLessEqual(evidence["elapsed_seconds"], 90.0)
                self.assertEqual(len(evidence["steps"]), 9)
                self.assertIn("http://127.0.0.1:", stdout.getvalue())
                self.assertIn("elapsed_seconds=", stdout.getvalue())
        self.assertEqual(stack.resets, 2)

    def test_scenario_real_mode_switches_and_cli_evidence(self) -> None:
        with FakeStack(llm_mode="dev", llm_base_url="http://127.0.0.1:9999/v1") as stack, \
                self.clean_env(), tempfile.TemporaryDirectory() as temp_dir:
            env_path = Path(temp_dir) / ".env"
            env_path.write_text(
                "SHOPPILOT_LLM_MODE=dev\n"
                "SHOPPILOT_LLM_BASE_URL=http://127.0.0.1:9999/v1\n"
                "SHOPPILOT_LLM_API_KEY=verify-nonplaceholder-key\n"
                f"SHOPPILOT_IDENTITY_DEMO_PASSWORD={DEMO_PASSWORD}\n"
                f"SHOPPILOT_INTERNAL_TOKEN={INTERNAL_TOKEN}\n",
                encoding="utf-8",
                newline="\n",
            )
            evidence_path = Path(temp_dir) / "evidence.json"
            stdout = io.StringIO()
            stderr = io.StringIO()
            with redirect_stdout(stdout), redirect_stderr(stderr):
                exit_code = demo.main([
                    "--mode", "dev",
                    "--base-url", stack.url,
                    "--bizmock-url", stack.url,
                    "--env-file", str(env_path),
                    "--evidence", str(evidence_path),
                    "--wait-seconds", "5",
                ])
            self.assertEqual(exit_code, 0, stdout.getvalue() + stderr.getvalue())
            evidence = json.loads(evidence_path.read_text(encoding="utf-8"))
            self.assertTrue(evidence["ok"])
            self.assertEqual(evidence["requested_mode"], "dev")
            self.assertEqual(evidence["effective_mode"], "dev")
            self.assertEqual(evidence["llmBaseUrl"], "http://127.0.0.1:9999/v1")
            self.assertLessEqual(evidence["elapsed_seconds"], 90.0)
            self.assertIn("http://127.0.0.1:", stdout.getvalue())

    def test_scenario_failure_and_budget_paths_do_not_fake_pass(self) -> None:
        with FakeStack(apply_status="PROCESSING") as stack, self.clean_env():
            failed = self._scenario(stack)
        self.assertFalse(failed["ok"])
        self.assertIn("PENDING_APPROVAL", failed["error"])
        self.assertTrue(any(step["name"] == "buyer_chat_apply_refund" and not step["ok"]
                            for step in failed["steps"]))

        with FakeStack(pending_present=False) as stack, self.clean_env():
            missing = self._scenario(stack)
        self.assertFalse(missing["ok"])
        self.assertIn("90001", missing["error"])

        with FakeStack(actor_authenticated=False) as stack, self.clean_env():
            unauthenticated = self._scenario(stack)
        self.assertFalse(unauthenticated["ok"])
        self.assertIn("REFUND_APPROVED", unauthenticated["error"])

        with FakeStack(delay_seconds=0.05) as stack, self.clean_env(), \
                mock.patch.object(demo, "BUDGET_SECONDS", 0.01):
            timed_out = self._scenario(stack)
        self.assertFalse(timed_out["ok"])
        self.assertGreater(timed_out["elapsed_seconds"], 0.01)
        self.assertIn("90 秒预算超时", timed_out["error"])
        self.assertTrue(any(step["name"] == "budget_90s" and not step["ok"]
                            for step in timed_out["steps"]))

        with FakeStack(apply_status="PROCESSING") as stack, self.clean_env(), \
                tempfile.TemporaryDirectory() as temp_dir:
            env_path = Path(temp_dir) / ".env"
            env_path.write_text(
                "SHOPPILOT_LLM_MODE=demo\n"
                f"SHOPPILOT_IDENTITY_DEMO_PASSWORD={DEMO_PASSWORD}\n"
                f"SHOPPILOT_INTERNAL_TOKEN={INTERNAL_TOKEN}\n",
                encoding="utf-8",
                newline="\n",
            )
            evidence_path = Path(temp_dir) / "evidence.json"
            with redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
                exit_code = demo.main([
                    "--mode", "demo",
                    "--base-url", stack.url,
                    "--bizmock-url", stack.url,
                    "--env-file", str(env_path),
                    "--evidence", str(evidence_path),
                    "--wait-seconds", "5",
                ])
            evidence = json.loads(evidence_path.read_text(encoding="utf-8"))
        self.assertEqual(exit_code, 1)
        self.assertFalse(evidence["ok"])
        self.assertIn("PENDING_APPROVAL", evidence["error"])
        self.assertLessEqual(evidence["elapsed_seconds"], 90.0)

    def test_evidence_sanitizes_sensitive_keys_and_phone_numbers(self) -> None:
        synthetic_phone = "138" + "00001234"
        with mock.patch.object(demo, "git_head_sha", return_value="b" * 40):
            evidence = demo.build_evidence(
                requested_mode="demo",
                effective_mode="demo",
                llm_base_url="mock://none",
                steps=[{
                    "name": "example",
                    "ok": True,
                    "token": "should-not-leak",
                    "phone": synthetic_phone,
                    "error": f"联系 {synthetic_phone}",
                }],
                elapsed_seconds=1.0,
                ok=True,
                error=f"token=should-not-leak phone={synthetic_phone}",
            )
        dumped = json.dumps(evidence, ensure_ascii=False)
        self.assertNotIn("should-not-leak", dumped)
        self.assertNotIn(synthetic_phone, dumped)
        self.assertNotIn('"token"', dumped)
        self.assertNotIn('"phone"', dumped)
        self.assertIn("REDACTED", dumped)

    def test_script_is_stdlib_only_and_defaults_are_demo_and_loopback(self) -> None:
        source = SCRIPT.read_text(encoding="utf-8")
        tree = ast.parse(source)
        imported_roots: set[str] = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                imported_roots.update(alias.name.split(".")[0] for alias in node.names)
            elif isinstance(node, ast.ImportFrom) and node.module:
                imported_roots.add(node.module.split(".")[0])
        self.assertTrue(imported_roots <= set(sys.stdlib_module_names), imported_roots)
        for banned in ("smtplib", "requests", "httpx", "websocket", "feishu"):
            self.assertNotIn(banned, imported_roots)

        parser = demo.build_parser()
        defaults = vars(parser.parse_args([]))
        self.assertEqual(defaults["mode"], "demo")
        self.assertFalse(defaults["up"])
        self.assertTrue(demo.is_loopback_url(defaults["base_url"]))
        self.assertTrue(demo.is_loopback_url(defaults["bizmock_url"]))
        self.assertEqual(defaults["evidence"], str(demo.DEFAULT_EVIDENCE))
        self.assertEqual(demo.DEFAULT_EVIDENCE.name, "evidence.json")
        self.assertTrue(demo.DEFAULT_EVIDENCE.parent.name.endswith("demo"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
