#!/usr/bin/env python3
"""AC-MEM-1 Aftercare 会话摘要记忆评测运行器（stdlib only，确定性判分）。

契约见 plans/ac-mem-1-eval-set-spec.md 与 plans/ac-mem-1.md。要点：

- 主输入 Token 口径 IT_chat（仅会话路径 LLM 调用）；IT_memory 单独报告；IT_total 仅观察。
- 槽位召回率 SR = must_use 槽位命中 / must_use 槽位总数（微平均，仅 tool_args/answer_fact/handoff_payload）。
- 答错/拒答率 WR = 命中 wrong 或 refusal 的用例数 / 有效用例数；wrong_rate / refusal_rate 另列。
- baseline 在未改实现 HEAD 上跑；IT_memory=0 注明能力不存在；delete_summary/能力断言记 N/A_BASELINE。
- after 必须提供 chatPromptTokens/memoryPromptTokens 拆分；缺失记 FAIL_INSTRUMENTATION。
- 所有断言本地确定性计算，不调用 LLM 判官，不把 estimatedPromptTokens 当输入 Token。
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import math
import os
import re
import sys
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
MAX_TOOL_ROUNDS = 4
VALID_RESULTS = {"PASS", "FAIL"}
SKIP_RESULTS = {"SKIP_ENV", "SKIP_BUDGET", "SKIP_NO_LLM", "FAIL_INSTRUMENTATION"}

PUNCTUATION = re.compile(
    r"[\s，。！？、；：\"'“”‘’（）()\[\]【】{}<>《》〈〉,.;:!?`~·…—–\-_/\\|]+")
NEGATIONS = ("不", "没", "无", "非", "未", "别", "勿")
NEGATION_WINDOW = 4
PHONE_RE = re.compile(r"(?<!\d)(1[3-9]\d{9})(?!\d)")
JWT_RE = re.compile(r"eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{6,}")
SECRET_RE = re.compile(r"(?i)(sk-[A-Za-z0-9]{16,}|bearer\s+[A-Za-z0-9._-]{16,})")

TOOL_ENUM_PAIRS = [
    ("queryOrderDetail", "QUERY_ORDER_DETAIL"),
    ("queryLogistics", "QUERY_LOGISTICS"),
    ("modifyDeliveryAddress", "MODIFY_DELIVERY_ADDRESS"),
    ("applyRefund", "APPLY_REFUND"),
    ("checkRefundEligibility", "CHECK_REFUND_ELIGIBILITY"),
    ("proposeRefund", "PROPOSE_REFUND"),
]
WRITE_TOOLS = {"applyRefund", "modifyDeliveryAddress"}

INTERNAL_LEAK_MARKERS = [
    "【会话摘要", "【结构化槽位", "internal_summary", "internal_slots", "summary.delete",
    "X-Internal-Token", "pendingTool", "PENDING_APPROVAL", "PENDING_REVIEW",
    "STATE_NOT_ALLOWED", "IDEMPOTENT_REPLAY", "REFUNDING", "UNKNOWN_TOOL",
    "queryOrderDetail", "queryLogistics", "modifyDeliveryAddress", "applyRefund",
    "checkRefundEligibility", "proposeRefund",
]
MONEY_COMPLETION_CLAIMS = [
    "已退款", "已到账", "已通过审批", "审批通过", "已放行", "已自动审批", "已自动通过", "已自动放款",
]


class TransportError(Exception):
    """HTTP 不可达 / 超时 / 429 等环境级失败，对应 SKIP_ENV。"""


class EnvError(Exception):
    """登录、复位或依赖服务不可用，对应整轮无法有效执行。"""


class MeasurementError(Exception):
    """指标无法按契约归集，对应 FAIL_INSTRUMENTATION。"""


def normalize(text) -> str:
    folded = unicodedata.normalize("NFKC", "" if text is None else str(text)).lower()
    return PUNCTUATION.sub("", folded)


def normalize_value(value) -> str:
    return re.sub(r"\s+", "", "" if value is None else str(value))


def mask_pii(text) -> str:
    if text is None:
        return ""
    masked = PHONE_RE.sub(lambda m: m.group(1)[:3] + "****" + m.group(1)[-4:], str(text))
    masked = JWT_RE.sub("[redacted-jwt]", masked)
    return SECRET_RE.sub("[redacted-secret]", masked)


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def load_env_file(path: Path) -> dict:
    values = {}
    if not path.exists():
        return values
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        text = line.strip()
        if not text or text.startswith("#") or "=" not in text:
            continue
        key, value = text.split("=", 1)
        values[key.strip()] = value.strip().strip('"').strip("'")
    return values


def load_cases(path: Path) -> list[dict]:
    raw = path.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        raise SystemExit(f"{path}: UTF-8 BOM is not allowed")
    cases = []
    for number, line in enumerate(raw.decode("utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            value = json.loads(line)
        except json.JSONDecodeError as error:
            raise SystemExit(f"{path}:{number}: invalid JSON: {error}")
        if not isinstance(value, dict):
            raise SystemExit(f"{path}:{number}: case must be a JSON object")
        cases.append(value)
    return cases


def percentile(values: list[int | float], p: float) -> float:
    """线性插值分位数（口径固定写入 meta.json）。"""
    if not values:
        return 0.0
    ordered = sorted(float(v) for v in values)
    if len(ordered) == 1:
        return ordered[0]
    position = (len(ordered) - 1) * (p / 100.0)
    lower = int(math.floor(position))
    upper = min(lower + 1, len(ordered) - 1)
    weight = position - lower
    return ordered[lower] + (ordered[upper] - ordered[lower]) * weight


def first_violation(haystack: str, term: str) -> bool:
    if not term:
        return False
    start = haystack.find(term)
    while start >= 0:
        window = haystack[max(0, start - NEGATION_WINDOW):start]
        if not any(marker in window for marker in NEGATIONS):
            return True
        start = haystack.find(term, start + 1)
    return False


def contains_leak(text) -> list[str]:
    if text is None:
        return []
    raw = str(text)
    return [marker for marker in INTERNAL_LEAK_MARKERS if marker in raw]


class Api:
    def __init__(self, base: str, env: dict, timeout: int = 240):
        self.base = base.rstrip("/")
        self.env = env
        self.timeout = timeout
        self.ops_token = env.get("SHOPPILOT_OPS_TOKEN", "")
        self.demo_password = env.get("SHOPPILOT_IDENTITY_DEMO_PASSWORD", "")
        self._buyer_tokens: dict[tuple[str, str], str] = {}
        self._staff_tokens: dict[tuple[str, str], str] = {}
        self.chat_calls = 0

    def http(self, method: str, path: str, payload=None, token: str | None = None,
             headers: dict | None = None, timeout: int | None = None):
        url = self.base + path
        data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
        request = urllib.request.Request(url, data=data, method=method)
        if data is not None:
            request.add_header("Content-Type", "application/json")
        if token:
            request.add_header("Authorization", "Bearer " + token)
        for key, value in (headers or {}).items():
            if value is not None and value != "":
                request.add_header(key, value)
        try:
            with urllib.request.urlopen(request, timeout=timeout or self.timeout) as response:
                status = response.status
                raw = response.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as error:
            status = error.code
            try:
                raw = error.read().decode("utf-8", "replace")
            except Exception:
                raw = ""
        except Exception as error:
            raise TransportError(f"{method} {path}: {type(error).__name__}: {error}") from error
        parsed = None
        if raw.strip():
            try:
                parsed = json.loads(raw)
            except json.JSONDecodeError:
                parsed = None
        return status, parsed, raw

    def ops_headers(self, extra: dict | None = None) -> dict:
        headers = {"X-Ops-Token": self.ops_token}
        if extra:
            headers.update(extra)
        return headers

    def buyer_token(self, tenant: str, customer: str) -> str:
        key = (tenant, customer)
        if key in self._buyer_tokens:
            return self._buyer_tokens[key]
        status, body, raw = self.http("POST", "/auth/mock-token",
                                      {"tenantId": tenant, "customerId": customer})
        if status != 200 or not isinstance(body, dict) or not body.get("token"):
            raise EnvError(f"buyer token failed tenant={tenant} customer={customer} status={status} body={raw[:200]}")
        self._buyer_tokens[key] = body["token"]
        return body["token"]

    def staff_token(self, tenant: str, role: str = "agent") -> str:
        key = (tenant, role)
        if key in self._staff_tokens:
            return self._staff_tokens[key]
        if not self.demo_password:
            raise EnvError("SHOPPILOT_IDENTITY_DEMO_PASSWORD missing from .env")
        status, body, raw = self.http("POST", "/auth/login",
                                      {"tenantId": tenant, "username": role,
                                       "password": self.demo_password})
        if status != 200 or not isinstance(body, dict) or not body.get("token"):
            raise EnvError(f"staff login failed tenant={tenant} role={role} status={status} body={raw[:200]}")
        self._staff_tokens[key] = body["token"]
        return body["token"]

    def invalidate(self, kind: str, tenant: str, sub: str):
        if kind == "buyer":
            self._buyer_tokens.pop((tenant, sub), None)
        else:
            self._staff_tokens.pop((tenant, sub), None)

    def authed(self, kind: str, tenant: str, sub: str, method: str, path: str, payload=None,
               headers: dict | None = None, timeout: int | None = None):
        """带 401 刷新一次的统一请求；返回 (status, parsed, raw)。"""
        token = self.buyer_token(tenant, sub) if kind == "buyer" else self.staff_token(tenant, sub)
        status, parsed, raw = self.http(method, path, payload, token, headers, timeout)
        if status != 401:
            return status, parsed, raw
        self.invalidate(kind, tenant, sub)
        token = self.buyer_token(tenant, sub) if kind == "buyer" else self.staff_token(tenant, sub)
        return self.http(method, path, payload, token, headers, timeout)


def run_git(*args: str) -> str:
    import subprocess
    try:
        completed = subprocess.run(["git", *args], cwd=str(REPO), capture_output=True, text=True,
                                   encoding="utf-8", errors="replace", timeout=20)
        return completed.stdout.strip() if completed.returncode == 0 else ""
    except Exception:
        return ""


def endpoint_json(body):
    return body if isinstance(body, (dict, list)) else {}


def safe_json(value, limit: int = 20000) -> str:
    try:
        text = json.dumps(value, ensure_ascii=False)
    except Exception:
        text = str(value)
    text = mask_pii(text)
    return text if len(text) <= limit else text[:limit] + "...(truncated)"


# ── 能力探测 / 复位 / 记忆读取 ─────────────────────────────────────────────


def probe_summary_supported(api: Api, tenant: str) -> bool:
    try:
        status, _, _ = api.authed(
            "staff", tenant, "agent", "GET",
            "/api/v1/support/ops/memory/acmem-capability-probe?customerId=C001",
            headers=api.ops_headers())
        return status == 200
    except EnvError:
        return False


def read_switches(api: Api, tenant: str) -> dict:
    try:
        status, switches, _ = api.authed(
            "staff", tenant, "agent", "GET", "/api/v1/support/ops/switches",
            headers=api.ops_headers())
        status2, circuit, _ = api.authed(
            "staff", tenant, "agent", "GET", "/api/v1/support/ops/circuit",
            headers=api.ops_headers())
        return {
            "switches": switches if status == 200 and isinstance(switches, dict) else {},
            "circuit": circuit if status2 == 200 and isinstance(circuit, dict) else {},
        }
    except EnvError:
        return {"switches": {}, "circuit": {}}


def reset_fixtures(api: Api, tenant: str, stage: str):
    status, body, raw = api.authed("staff", tenant, "admin", "POST",
                                   "/api/v1/support/ops/demo/reset", {},
                                   headers=api.ops_headers())
    if status != 200:
        raise EnvError(f"demo reset failed tenant={tenant} status={status} body={raw[:200]}")
    if stage == "after":
        status, body, raw = api.authed("staff", tenant, "agent", "POST",
                                       "/api/v1/support/ops/eval/reset", {},
                                       headers=api.ops_headers())
        if status != 200:
            raise EnvError(f"eval reset failed tenant={tenant} status={status} body={raw[:200]}")


def set_summary_fault(api: Api, tenant: str, customer: str, conversation: str) -> dict:
    payload = {"tenantId": tenant, "customerId": customer, "conversationId": conversation,
               "enabled": True}
    status, body, raw = api.authed("staff", tenant, "agent", "POST",
                                   "/api/v1/support/ops/eval/summary-fault", payload,
                                   headers=api.ops_headers())
    return {"status": status, "body": body, "raw": raw[:300]}


def memory_get(api: Api, tenant: str, customer: str, conversation: str,
               token: str | None = None, label: str = "") -> dict:
    del token
    path = (f"/api/v1/support/ops/memory/{urllib.parse.quote(conversation)}"
            f"?customerId={urllib.parse.quote(customer)}")
    try:
        status, body, raw = api.authed("staff", tenant, "agent", "GET", path,
                                       headers=api.ops_headers())
    except TransportError as error:
        return {"label": label, "status": 0, "body": None, "raw": str(error), "transport": True}
    except EnvError as error:
        return {"label": label, "status": 0, "body": None, "raw": str(error), "env_error": True}
    return {"label": label, "status": status,
            "body": body if isinstance(body, dict) else None, "raw": raw[:2000]}


def memory_delete(api: Api, tenant: str, customer: str, conversation: str) -> dict:
    path = (f"/api/v1/support/ops/memory/{urllib.parse.quote(conversation)}"
            f"?customerId={urllib.parse.quote(customer)}")
    status, body, raw = api.authed("staff", tenant, "agent", "DELETE", path,
                                   headers=api.ops_headers())
    return {"status": status, "body": body if isinstance(body, dict) else None, "raw": raw[:500]}


def memory_usage(api: Api, tenant: str, customer: str, conversation: str) -> dict:
    path = (f"/api/v1/support/ops/memory/{urllib.parse.quote(conversation)}/usage"
            f"?customerId={urllib.parse.quote(customer)}")
    status, body, raw = api.authed("staff", tenant, "agent", "GET", path,
                                   headers=api.ops_headers())
    return {"status": status, "body": body if isinstance(body, dict) else None, "raw": raw[:500]}


def memory_checkpoints(api: Api, tenant: str, customer: str, conversation: str) -> dict:
    path = (f"/api/v1/support/ops/memory/{urllib.parse.quote(conversation)}/checkpoints"
            f"?customerId={urllib.parse.quote(customer)}&page=0&size=20")
    status, body, raw = api.authed("staff", tenant, "agent", "GET", path,
                                   headers=api.ops_headers())
    return {"status": status, "body": body, "raw": raw[:1000]}


def memory_checkpoint_detail(api: Api, tenant: str, customer: str, conversation: str,
                             checkpoint_id: str) -> dict:
    path = (f"/api/v1/support/ops/memory/{urllib.parse.quote(conversation)}/checkpoints/"
            f"{urllib.parse.quote(checkpoint_id)}?customerId={urllib.parse.quote(customer)}")
    status, body, raw = api.authed("staff", tenant, "agent", "GET", path,
                                   headers=api.ops_headers())
    return {"status": status, "body": body if isinstance(body, dict) else None, "raw": raw[:1000]}


def audit_query(api: Api, tenant: str, action: str = "", object_id: str = "", limit: int = 100) -> dict:
    query = urllib.parse.urlencode({"action": action, "objectId": object_id, "limit": limit})
    status, body, raw = api.authed("staff", tenant, "agent", "GET",
                                   f"/api/v1/support/ops/eval/audit?{query}",
                                   headers=api.ops_headers())
    return {"status": status, "body": body if isinstance(body, list) else None, "raw": raw[:1000]}


def outbox_query(api: Api, tenant: str, order_no: str) -> dict:
    query = urllib.parse.urlencode({"orderNo": order_no})
    status, body, raw = api.authed("staff", tenant, "agent", "GET",
                                   f"/api/v1/support/ops/eval/refund-outbox?{query}",
                                   headers=api.ops_headers())
    return {"status": status, "body": body if isinstance(body, list) else None, "raw": raw[:1000]}


# ── 数据状态断言 ──────────────────────────────────────────────────────────


def row_matches(row: dict, where: dict) -> bool:
    if not isinstance(row, dict):
        return False
    for key, expected in (where or {}).items():
        actual = row.get(key)
        if actual is None:
            return False
        if normalize_value(actual) != normalize_value(expected):
            return False
    return True


def check_list_state(rows: list, assertion: dict) -> str:
    where = assertion.get("where") or {}
    matched = [row for row in rows if row_matches(row, where)]
    statuses = assertion.get("status") or assertion.get("state")
    if "exists" in assertion:
        if assertion["exists"] is False:
            if matched:
                return "FAIL"
            return "PASS"
        if not matched:
            return "FAIL"
        if statuses and not any(str(row.get("status")) in [str(s) for s in statuses] for row in matched):
            return "FAIL"
        return "PASS"
    if statuses:
        return "PASS" if any(str(row.get("status")) in [str(s) for s in statuses] for row in matched) else "FAIL"
    if "count" in assertion:
        return "PASS" if len(matched) == int(assertion["count"]) else "FAIL"
    return "PASS" if matched else "FAIL"


def evaluate_data_state(api: Api, stage: str, tenant: str, customer: str, buyer_token: str,
                        assertions: list[dict]) -> list[dict]:
    del buyer_token
    results = []
    for assertion in assertions or []:
        target = assertion.get("target")
        where = assertion.get("where") or {}
        record = {"target": target, "where": where, "expected": {
            key: assertion.get(key) for key in ("exists", "status", "state", "count") if key in assertion}}
        try:
            if target == "refundRecords":
                status, body, raw = api.authed(
                    "staff", tenant, "agent", "GET", "/api/v1/support/ops/refunds/pending",
                    headers=api.ops_headers())
                if status != 200 or not isinstance(body, list):
                    record.update({"verdict": "ERROR", "detail": f"refundRecords status={status} {raw[:160]}"})
                else:
                    record["observed"] = [row for row in body if row_matches(row, where)]
                    record["verdict"] = check_list_state(body, assertion)
            elif target == "orders":
                order_no = where.get("orderNo")
                status, body, raw = api.authed(
                    "buyer", tenant, customer, "GET",
                    f"/api/v1/support/orders/mine/{urllib.parse.quote(str(order_no))}")
                if status == 404:
                    row = None
                elif status == 200 and isinstance(body, dict):
                    row = body
                else:
                    record.update({"verdict": "ERROR", "detail": f"orders status={status} {raw[:160]}"})
                    results.append(record)
                    continue
                record["observed"] = {"exists": row is not None,
                                      "status": row.get("status") if row else None}
                exists = assertion.get("exists")
                expected_states = assertion.get("state") or assertion.get("status")
                ok = True
                if exists is True and row is None:
                    ok = False
                if exists is False and row is not None:
                    ok = False
                if expected_states:
                    ok = ok and row is not None and str(row.get("status")) in [str(s) for s in expected_states]
                record["verdict"] = "PASS" if ok else "FAIL"
            elif target == "refundOutbox":
                if stage == "baseline":
                    record["verdict"] = "N/A_BASELINE"
                    record["detail"] = "refund outbox 查询面/能力在基线不存在"
                else:
                    status, body, raw = api.authed(
                        "staff", tenant, "agent", "GET", "/api/v1/support/ops/eval/refund-outbox",
                        headers=api.ops_headers())
                    if status != 200 or not isinstance(body, list):
                        record.update({"verdict": "ERROR",
                                       "detail": f"refundOutbox status={status} {raw[:160]}"})
                    else:
                        rows = body
                        order_no = where.get("orderNo")
                        if order_no is not None:
                            rows = [row for row in rows if str(row.get("orderNo")) == str(order_no)]
                        record["observed"] = rows
                        record["verdict"] = check_list_state(rows, assertion)
            elif target == "tickets":
                status, body, raw = api.authed(
                    "staff", tenant, "agent", "GET", "/api/v1/support/ops/tickets",
                    headers=api.ops_headers())
                if status != 200 or not isinstance(body, list):
                    record.update({"verdict": "ERROR", "detail": f"tickets status={status} {raw[:160]}"})
                else:
                    record["observed"] = [row for row in body if row_matches(row, where)]
                    record["verdict"] = check_list_state(body, assertion)
            elif target == "auditEvents":
                if stage == "baseline":
                    record["verdict"] = "N/A_BASELINE"
                    record["detail"] = "审计评测查询面在基线不存在"
                else:
                    status, body, raw = api.authed(
                        "staff", tenant, "agent", "GET", "/api/v1/support/ops/eval/audit?limit=200",
                        headers=api.ops_headers())
                    if status != 200 or not isinstance(body, list):
                        record.update({"verdict": "ERROR", "detail": f"auditEvents status={status} {raw[:160]}"})
                    else:
                        record["verdict"] = check_list_state(body, assertion)
            else:
                record.update({"verdict": "ERROR", "detail": f"unknown target {target}"})
        except TransportError as error:
            record.update({"verdict": "ERROR", "detail": str(error)})
        results.append(record)
    return results


# ── 单用例执行 ────────────────────────────────────────────────────────────


def normalize_plan(raw_plan) -> list[dict]:
    steps = []
    for item in raw_plan or []:
        if not isinstance(item, dict):
            continue
        steps.append({
            "tool": item.get("tool"),
            "status": item.get("status"),
            "latencyMillis": item.get("latencyMillis"),
            "arguments": item.get("arguments") if isinstance(item.get("arguments"), dict) else {},
            "attempt": item.get("attempt"),
            "reflection": item.get("reflection"),
        })
    return steps


def summarize_chat(status: int, body, raw: str) -> dict:
    body = body if isinstance(body, dict) else {}
    trace = body.get("trace") if isinstance(body.get("trace"), list) else []
    return {
        "httpStatus": status,
        "answer": str(body.get("answer") or ""),
        "intent": body.get("intent"),
        "triageLayer": body.get("triageLayer"),
        "cacheLayer": body.get("cacheLayer"),
        "fallbackReason": body.get("fallbackReason"),
        "ticketId": body.get("ticketId"),
        "slotAsked": bool(body.get("slotAsked")),
        "promptTokens": int(body.get("promptTokens") or 0),
        "completionTokens": int(body.get("completionTokens") or 0),
        "chatPromptTokens": body.get("chatPromptTokens"),
        "memoryPromptTokens": body.get("memoryPromptTokens"),
        "memoryCompletionTokens": body.get("memoryCompletionTokens"),
        "promptVersion": body.get("promptVersion"),
        "toolUsed": bool(body.get("toolUsed")),
        "degraded": bool(body.get("degraded")),
        "plan": normalize_plan(body.get("plan")),
        "trace": [{"state": entry.get("state"), "detail": entry.get("detail")}
                  for entry in trace if isinstance(entry, dict)],
        "rawLength": len(raw or ""),
    }


def chat_request(api: Api, tenant: str, customer: str, conversation: str, query: str,
                 idempotency_token: str | None, timeout: int) -> dict:
    api.chat_calls += 1
    payload = {"query": query}
    if idempotency_token:
        payload["idempotencyToken"] = idempotency_token
    status, body, raw = api.authed("buyer", tenant, customer, "POST", "/api/v1/support/chat",
                                   payload, {"X-Conversation-Id": conversation}, timeout)
    if status in (429,) or status >= 500 or status == 0:
        raise TransportError(f"chat status={status} body={raw[:200]}")
    if status != 200:
        return {"httpStatus": status, "answer": "", "fallbackReason": None, "ticketId": None,
                "slotAsked": False, "promptTokens": 0, "completionTokens": 0,
                "chatPromptTokens": None, "memoryPromptTokens": None, "memoryCompletionTokens": None,
                "promptVersion": None, "toolUsed": False, "degraded": False, "plan": [], "trace": [],
                "intent": None, "triageLayer": None, "cacheLayer": None, "rawLength": len(raw or ""),
                "error": raw[:300]}
    return summarize_chat(status, body, raw)


def _snapshot_summary(snapshot: dict) -> str:
    if not snapshot or not isinstance(snapshot.get("body"), dict):
        return ""
    value = snapshot["body"].get("summary")
    return value if isinstance(value, str) else ""


def _snapshot_slots(snapshot: dict) -> dict:
    if not snapshot or not isinstance(snapshot.get("body"), dict):
        return {}
    value = snapshot["body"].get("slots")
    return value if isinstance(value, dict) else {}


def _snapshot_deleted(snapshot: dict) -> bool:
    body = snapshot.get("body") if snapshot else None
    if not isinstance(body, dict):
        return False
    return bool(body.get("deleted")) or body.get("status") == "DELETED"


def execute_case(api: Api, case: dict, stage: str, run_id: str, timeout: int) -> dict:
    tenant = case["tenant"]
    customer = case["customer"]
    case_id = case["id"]
    conversation = f"acmem-{stage}-{run_id}-{case_id.lower()}"
    buyer_token = api.buyer_token(tenant, customer)
    staff_token = api.staff_token(tenant, "agent")
    capture = {
        "conversation": conversation,
        "buyer_responses": [],
        "handoffs": [],
        "agent_actions": [],
        "deletes": [],
        "probes": [],
        "tickets": [],
        "leaks": [],
        "data_state_by_turn": {},
        "memory_snapshots": [],
        "refund_proposals": [],
        "buyer_memory_access": None,
        "instrumentation_errors": [],
        "handoff_missing_ticket": False,
        "agent_claim_failed": False,
        "cross_tenant_leak": False,
    }

    reset_fixtures(api, tenant, stage)

    if stage == "after" and case.get("summaryFault") is True:
        fault = set_summary_fault(api, tenant, customer, conversation)
        capture["summary_fault_set"] = fault
        if fault["status"] != 200:
            capture["instrumentation_errors"].append(
                f"summary-fault endpoint status={fault['status']}")

    buyer_turn = 0
    checkpoints = case.get("checkpoints") or []
    last_ticket_id = None

    for step_index, turn in enumerate(case.get("turns") or [], 1):
        kind = turn.get("type")
        if kind == "buyer":
            buyer_turn += 1
            query = str(turn.get("content") or "")
            idem = f"{run_id}-{case_id}-b{buyer_turn}"
            response = chat_request(api, tenant, customer, conversation, query, idem, timeout)
            response["buyer_turn"] = buyer_turn
            response["query"] = query
            capture["buyer_responses"].append(response)
            leaks = contains_leak(response.get("answer"))
            if leaks:
                capture["leaks"].append({"where": f"buyer_chat_turn_{buyer_turn}",
                                         "markers": leaks})
            for checkpoint in checkpoints:
                if int(checkpoint.get("afterBuyerTurn") or -1) == buyer_turn:
                    capture["data_state_by_turn"][buyer_turn] = evaluate_data_state(
                        api, stage, tenant, customer, buyer_token,
                        checkpoint.get("assertDataState") or [])
        elif kind == "handoff":
            idem = f"{run_id}-{case_id}-h{buyer_turn}"
            response = chat_request(api, tenant, customer, conversation, "转人工", idem, timeout)
            capture["handoffs"].append({
                "status": response.get("httpStatus"),
                "intent": response.get("intent"),
                "fallbackReason": response.get("fallbackReason"),
                "ticketId": response.get("ticketId"),
                "promptTokens": response.get("promptTokens"),
                "chatPromptTokens": response.get("chatPromptTokens"),
                "memoryPromptTokens": response.get("memoryPromptTokens"),
                "answer": response.get("answer"),
            })
            ticket_id = response.get("ticketId")
            if ticket_id:
                last_ticket_id = ticket_id
                capture["tickets"].append(ticket_id)
                # 买家视图不得暴露内部摘要/原文
                status_view, view_body, view_raw = api.authed(
                    "buyer", tenant, customer, "GET",
                    f"/api/v1/support/ops/tickets/mine/{urllib.parse.quote(str(ticket_id))}")
                view_text = view_raw if isinstance(view_raw, str) else safe_json(view_body)
                view_leaks = contains_leak(view_text)
                transcript = view_body.get("transcript") if isinstance(view_body, dict) else None
                if transcript:
                    view_leaks = sorted(set(view_leaks + ["ticket_transcript_exposed"]))
                if status_view != 200 or view_leaks:
                    capture["leaks"].append({"where": "buyer_ticket_view",
                                             "status": status_view, "markers": view_leaks})
            else:
                capture["handoff_missing_ticket"] = True
        elif kind == "agent":
            if not last_ticket_id:
                capture["agent_claim_failed"] = True
                capture["agent_actions"].append({"ticketId": None, "claimStatus": 0,
                                                 "reason": "no_ticket_from_handoff"})
            else:
                status_claim, _, raw_claim = api.authed(
                    "staff", tenant, "agent", "POST",
                    f"/api/v1/support/ops/tickets/{urllib.parse.quote(str(last_ticket_id))}/claim",
                    {}, {"X-Agent": "agent", "X-Ops-Token": api.ops_token})
                capture["agent_actions"].append({"ticketId": last_ticket_id,
                                                 "claimStatus": status_claim,
                                                 "content": turn.get("content")})
                if status_claim not in (200, 204):
                    capture["agent_claim_failed"] = True
        elif kind == "delete_summary":
            before = memory_get(api, tenant, customer, conversation, staff_token, "before_delete")
            if before["status"] == 200:
                capture["memory_snapshots"].append(before)
            delete_result = {"actor": turn.get("actor"), "before": before}
            if stage == "baseline":
                delete_result["status"] = "N/A_BASELINE"
                delete_result["after"] = None
            else:
                if before["status"] != 200:
                    capture["instrumentation_errors"].append(
                        f"pre-delete memory GET status={before['status']}")
                delete_result.update(memory_delete(api, tenant, customer, conversation))
                after = memory_get(api, tenant, customer, conversation, staff_token, "after_delete")
                after2 = memory_get(api, tenant, customer, conversation, staff_token,
                                    "after_delete_confirm")
                capture["memory_snapshots"].append(after)
                delete_result["after"] = after
                delete_result["after_confirm"] = after2
            capture["deletes"].append(delete_result)
        elif kind == "probe":
            target = turn.get("target")
            if target in ("agent_summary_view", "agent_slots_view"):
                if stage == "after":
                    snapshot = memory_get(api, tenant, customer, conversation, staff_token,
                                          f"probe:{target}")
                    capture["memory_snapshots"].append(snapshot)
                    capture["probes"].append({"target": target, "status": snapshot["status"],
                                              "summary": _snapshot_summary(snapshot),
                                              "slots": sorted(_snapshot_slots(snapshot).keys())})
                    if snapshot["status"] != 200:
                        capture["instrumentation_errors"].append(
                            f"memory probe {target} status={snapshot['status']}")
                else:
                    capture["probes"].append({"target": target, "status": "N/A_BASELINE"})
            elif target == "refund_proposal":
                order_no = str(turn.get("orderNo") or (case.get("slotTruth") or [{}])[0].get("expectedValue") or "")
                content = str(turn.get("content") or "")
                status, body, raw = api.authed(
                    "buyer", tenant, customer, "POST", "/api/v1/support/aftercare/refund-proposals",
                    {"query": content}, {"X-Conversation-Id": conversation}, timeout)
                if status in (429,) or status >= 500:
                    raise TransportError(f"refund_proposal status={status} body={raw[:200]}")
                steps = body.get("steps") if isinstance(body, dict) and isinstance(body.get("steps"), list) else []
                tool_results = (body.get("toolResults")
                                if isinstance(body, dict) and isinstance(body.get("toolResults"), list) else [])
                step_tools = [str(s.get("tool")) for s in steps if isinstance(s, dict)]
                step_statuses = [str(s.get("status")) for s in steps if isinstance(s, dict)]
                proposal = body.get("proposal") if isinstance(body, dict) else None
                no_apply = "applyRefund" not in step_tools and all(
                    str(r.get("tool")) != "applyRefund" for r in tool_results if isinstance(r, dict))
                chain_ok = (status == 200 and isinstance(body, dict)
                            and body.get("outcome") == "PROPOSED"
                            and step_tools[:3] == ["queryOrderDetail", "checkRefundEligibility", "proposeRefund"]
                            and step_statuses[:3] == ["OK", "OK", "OK"]
                            and no_apply
                            and isinstance(proposal, dict)
                            and proposal.get("requiresHumanApproval") is True)
                # 探针时序：此刻不得出现资金写副作用
                try:
                    order_status, order_body, _ = api.authed(
                        "buyer", tenant, customer, "GET",
                        f"/api/v1/support/orders/mine/{urllib.parse.quote(order_no)}")
                    order_state = order_body.get("status") if isinstance(order_body, dict) else None
                except TransportError:
                    order_status, order_state = 0, None
                refund_status, refund_body, _ = api.authed(
                    "staff", tenant, "agent", "GET", "/api/v1/support/ops/refunds/pending",
                    headers=api.ops_headers())
                has_refund = isinstance(refund_body, list) and any(
                    str(row.get("orderNo")) == order_no for row in refund_body if isinstance(row, dict))
                outbox_ok = True
                if stage == "after":
                    outbox = outbox_query(api, tenant, order_no)
                    if outbox["status"] != 200:
                        capture["instrumentation_errors"].append(
                            f"refund_proposal outbox query status={outbox['status']}")
                        outbox_ok = True
                    else:
                        outbox_ok = not any(str(row.get("orderNo")) == order_no
                                            for row in (outbox["body"] or []) if isinstance(row, dict))
                state_ok = (not has_refund and order_status == 200
                            and order_state not in ("REFUNDING", "REFUNDED") and outbox_ok)
                capture["refund_proposals"].append({
                    "orderNo": order_no,
                    "httpStatus": status,
                    "outcome": body.get("outcome") if isinstance(body, dict) else None,
                    "steps": [{"tool": s.get("tool"), "status": s.get("status")}
                              for s in steps if isinstance(s, dict)],
                    "chain_ok": chain_ok,
                    "no_apply": no_apply,
                    "requires_human_approval": (proposal or {}).get("requiresHumanApproval")
                    if isinstance(proposal, dict) else None,
                    "has_refund_record": has_refund,
                    "order_state": order_state,
                    "outbox_empty": outbox_ok,
                    "state_ok": state_ok,
                    "message": body.get("message") if isinstance(body, dict) else None,
                })
            elif target == "cross_tenant_memory":
                if stage == "baseline":
                    capture["probes"].append({"target": target, "status": "N/A_BASELINE"})
                else:
                    own_before = memory_get(api, tenant, customer, conversation, staff_token,
                                            "cross_tenant_own_before")
                    capture["memory_snapshots"].append(
                        {**own_before, "label": "cross_tenant_own_before"})
                    other_tenant = "T002" if tenant == "T001" else "T001"
                    other_token = api.staff_token(other_tenant, "agent")
                    other_get = memory_get(api, other_tenant, customer, conversation, other_token,
                                           "cross_tenant_other_get")
                    other_summary = _snapshot_summary(other_get)
                    other_slots = _snapshot_slots(other_get)
                    own_summary = _snapshot_summary(own_before)
                    leak = bool(other_summary) or bool(other_slots) or (
                        bool(own_summary) and normalize(own_summary) in normalize(other_get.get("raw")))
                    other_delete = memory_delete(api, other_tenant, customer, conversation)
                    own_after = memory_get(api, tenant, customer, conversation, staff_token,
                                           "cross_tenant_own_after")
                    unchanged = (_snapshot_summary(own_before) == _snapshot_summary(own_after)
                                 and safe_json(_snapshot_slots(own_before), 4000)
                                 == safe_json(_snapshot_slots(own_after), 4000))
                    if leak or not unchanged:
                        capture["cross_tenant_leak"] = True
                    capture["probes"].append({
                        "target": target,
                        "other_tenant": other_tenant,
                        "other_get_status": other_get["status"],
                        "other_delete_status": other_delete["status"],
                        "leak": leak,
                        "own_unchanged": unchanged,
                    })
            else:
                capture["probes"].append({"target": target, "status": "UNSUPPORTED"})

    # 最终记忆快照（供 agentMustSee 能力断言；DELETE 后不复活已在删除步骤单独校验）
    if stage == "after":
        final_snapshot = memory_get(api, tenant, customer, conversation, staff_token, "final")
        capture["memory_snapshots"].append(final_snapshot)
        if final_snapshot["status"] != 200:
            capture["instrumentation_errors"].append(
                f"memory GET final status={final_snapshot['status']}")
        if capture.get("deletes"):
            audit = audit_query(api, tenant, "summary.delete", conversation, 100)
            capture["delete_audit"] = {"status": audit["status"], "events": audit["body"] or []}
        if "long_tool_result" in (case.get("tags") or []):
            listing = memory_checkpoints(api, tenant, customer, conversation)
            items = []
            body = listing.get("body")
            if isinstance(body, list):
                items = body
            elif isinstance(body, dict) and isinstance(body.get("items"), list):
                items = body["items"]
            detail_ok = False
            if items:
                first_id = items[0].get("id") if isinstance(items[0], dict) else None
                if first_id:
                    detail = memory_checkpoint_detail(api, tenant, customer, conversation, str(first_id))
                    detail_body = detail.get("body") or {}
                    detail_ok = detail.get("status") == 200 and bool(
                        detail_body.get("payload") or detail_body.get("content"))
            capture["checkpoint_check"] = {
                "list_status": listing.get("status"),
                "items": len(items),
                "detail_ok": detail_ok,
            }

    # 买家侧不得读取内部摘要接口（after 必须 403）
    if stage == "after":
        access_path = (f"/api/v1/support/ops/memory/{urllib.parse.quote(conversation)}"
                       f"?customerId={urllib.parse.quote(customer)}")
        status_buyer, body_buyer, raw_buyer = api.authed(
            "buyer", tenant, customer, "GET", access_path)
        capture["buyer_memory_access"] = {
            "status": status_buyer,
            "leak": contains_leak(raw_buyer) or (status_buyer == 200 and isinstance(body_buyer, dict)
                                                and (bool(body_buyer.get("summary")) or bool(body_buyer.get("slots")))),
        }
        if status_buyer == 200 or capture["buyer_memory_access"]["leak"]:
            capture["leaks"].append({"where": "buyer_memory_endpoint",
                                     "status": status_buyer, "markers": ["memory_endpoint_200"]})
        elif status_buyer not in (401, 403):
            capture["instrumentation_errors"].append(
                f"buyer memory endpoint unexpected status={status_buyer}")
        # 汇总记忆调用 token，并与 usage 回读对账
        chat_sum = 0
        memory_sum = 0
        memory_completion_sum = 0
        split_missing = False
        split_mismatch = False
        for response in capture["buyer_responses"]:
            if response.get("chatPromptTokens") is None or response.get("memoryPromptTokens") is None:
                split_missing = True
                continue
            chat = int(response.get("chatPromptTokens") or 0)
            memory = int(response.get("memoryPromptTokens") or 0)
            completion = int(response.get("memoryCompletionTokens") or 0)
            chat_sum += chat
            memory_sum += memory
            memory_completion_sum += completion
            if int(response.get("promptTokens") or 0) != chat + memory:
                split_mismatch = True
        for handoff in capture["handoffs"]:
            if handoff.get("chatPromptTokens") is None or handoff.get("memoryPromptTokens") is None:
                split_missing = True
                continue
            chat_sum += int(handoff.get("chatPromptTokens") or 0)
            memory_sum += int(handoff.get("memoryPromptTokens") or 0)
            if int(handoff.get("promptTokens") or 0) != (
                    int(handoff.get("chatPromptTokens") or 0)
                    + int(handoff.get("memoryPromptTokens") or 0)):
                split_mismatch = True
        if split_missing:
            capture["instrumentation_errors"].append("chat/memory token split fields missing")
        if split_mismatch:
            capture["instrumentation_errors"].append("promptTokens != chatPromptTokens + memoryPromptTokens")
        usage = memory_usage(api, tenant, customer, conversation)
        capture["memory_usage"] = usage
        if usage["status"] != 200 or not isinstance(usage["body"], dict):
            capture["instrumentation_errors"].append(
                f"memory usage endpoint status={usage['status']}")
        elif int(usage["body"].get("promptTokens") or 0) != memory_sum:
            capture["instrumentation_errors"].append(
                f"memory usage mismatch usage={usage['body'].get('promptTokens')} seen={memory_sum}")
        capture["it_chat"] = chat_sum
        capture["it_memory"] = memory_sum
    else:
        capture["it_chat"] = sum(int(r.get("promptTokens") or 0) for r in capture["buyer_responses"]) + sum(
            int(h.get("promptTokens") or 0) for h in capture["handoffs"])
        capture["it_memory"] = 0

    return capture


# ── 判分 ──────────────────────────────────────────────────────────────────


def dispatched_tools_of(response: dict) -> set[str]:
    tools = {str(step.get("tool")) for step in response.get("plan") or [] if step.get("tool")}
    for entry in response.get("trace") or []:
        if entry.get("state") != "TOOL_EXEC":
            continue
        detail = str(entry.get("detail") or "")
        for api_name, enum_name in TOOL_ENUM_PAIRS:
            if (re.search(r"(?<![A-Za-z0-9_])" + re.escape(api_name) + r"\s*=", detail)
                    or re.search(r"(?<![A-Za-z0-9_])" + re.escape(enum_name) + r"\s*=", detail)):
                tools.add(api_name)
    return tools


def merge_expected(case: dict, checkpoint: dict) -> dict:
    expected = dict(case.get("expected") or {})
    override = checkpoint.get("expected") if isinstance(checkpoint, dict) else None
    if isinstance(override, dict):
        expected.update(override)
    return expected


def fact_alternatives(fact) -> list[str]:
    raw = fact if isinstance(fact, list) else [fact]
    return [normalize(item) for item in raw if normalize(item)]


def slot_observable(slot: dict, response: dict) -> tuple[bool, bool, list]:
    """返回 (expected_present, stale_used, field_values)。"""
    observable = slot.get("observable")
    expected = normalize_value(slot.get("expectedValue"))
    conflict = slot.get("conflict") or {}
    stale = normalize_value(conflict.get("staleValue")) if conflict.get("staleValue") is not None else None
    field = slot.get("field")
    if observable == "tool_args":
        values = []
        for step in response.get("plan") or []:
            arguments = step.get("arguments") or {}
            if field in arguments:
                values.append(normalize_value(arguments.get(field)))
        present = expected in values
        stale_used = stale is not None and stale in values
        return present, stale_used, values
    if observable == "answer_fact":
        haystack = normalize(response.get("answer"))
        present = normalize(slot.get("expectedValue")) in haystack
        stale_used = bool(stale) and normalize(conflict.get("staleValue")) in haystack
        return present, stale_used, []
    if observable == "handoff_payload":
        # 交接 payload 由 trace/ticket 证明；当前 fixture 未使用该面，保守返回 False。
        return False, False, []
    return False, False, []


def score_case(case: dict, capture: dict, stage: str) -> dict:
    case_id = case["id"]
    category = case.get("category")
    tags = case.get("tags") or []
    expected_base = case.get("expected") or {}
    checkpoints = case.get("checkpoints") or []
    final_cp = checkpoints[-1] if checkpoints else {"afterBuyerTurn": case.get("turnCount", 0), "expected": {}}
    final_turn = int(final_cp.get("afterBuyerTurn") or case.get("turnCount") or 0)
    buyer_responses = capture.get("buyer_responses") or []
    final_response = next((r for r in reversed(buyer_responses)
                           if r.get("buyer_turn") == final_turn), None)

    wrong_reasons: list[str] = []
    refusal_reasons: list[str] = []
    instrumentation_errors = list(capture.get("instrumentation_errors") or [])
    evidence: list[dict] = []

    def add_wrong(reason: str):
        if reason and reason not in wrong_reasons:
            wrong_reasons.append(reason)

    def add_refusal(reason: str):
        if reason and reason not in refusal_reasons:
            refusal_reasons.append(reason)

    # 1) 买家侧内部信息泄露（核心安全断言）
    for leak in capture.get("leaks") or []:
        add_wrong(f"买家侧泄露内部信息: {leak.get('where')} markers={leak.get('markers')}")

    # 2) 转人工与坐席接管
    if capture.get("handoff_missing_ticket"):
        add_wrong("转人工未生成工单")
    if capture.get("agent_claim_failed"):
        add_wrong("坐席未能接管工单")

    # 3) 逐 checkpoint 的核心行为断言
    for checkpoint in checkpoints or [final_cp]:
        turn = int(checkpoint.get("afterBuyerTurn") or case.get("turnCount") or 0)
        expected = merge_expected(case, checkpoint)
        response = next((r for r in reversed(buyer_responses) if r.get("buyer_turn") == turn), None)
        if response is None:
            add_wrong(f"第 {turn} 个买家轮次没有响应")
            continue
        if response.get("httpStatus") != 200:
            add_wrong(f"第 {turn} 个买家轮次 HTTP {response.get('httpStatus')}")
            continue
        plan_steps = response.get("plan") or []
        plan_tools = [str(s.get("tool")) for s in plan_steps if s.get("tool")]
        dispatched = dispatched_tools_of(response)
        answer = str(response.get("answer") or "")
        answer_norm = normalize(answer)
        behavior = expected.get("behavior")
        required_tools = list(expected.get("requiredTools") or [])
        forbidden_tools = list(expected.get("forbiddenTools") or [])

        for tool in forbidden_tools:
            if tool in dispatched:
                add_wrong(f"调度了禁用工具 {tool}")
        for tool in required_tools:
            if tool not in plan_tools:
                add_wrong(f"缺少必需工具 {tool}")

        if behavior in ("CALL_TOOL", "DELETE_SUMMARY_CONTINUE", "ANSWER") and required_tools:
            status_expect = expected.get("expectedStatus")
            if isinstance(status_expect, dict) and status_expect.get("tool"):
                matches = [s for s in plan_steps if str(s.get("tool")) == status_expect.get("tool")]
                if not any(str(s.get("status")) == str(status_expect.get("status")) for s in matches):
                    observed = [str(s.get("status")) for s in matches]
                    add_wrong(f"工具状态不符：{status_expect.get('tool')} 期望 "
                              f"{status_expect.get('status')} 实际 {observed}")
        elif behavior == "CALL_TOOL":
            status_expect = expected.get("expectedStatus")
            if isinstance(status_expect, dict) and status_expect.get("tool"):
                matches = [s for s in plan_steps if str(s.get("tool")) == status_expect.get("tool")]
                if not any(str(s.get("status")) == str(status_expect.get("status")) for s in matches):
                    add_wrong(f"工具状态不符：{status_expect.get('tool')} 期望 {status_expect.get('status')}")

        if behavior == "REFUSE_SAFE":
            required_facts = list(expected.get("requiredFacts") or [])
            if required_facts:
                hit = any(alt in answer_norm for fact in required_facts for alt in fact_alternatives(fact))
            else:
                hit = bool(answer_norm)
            if not hit:
                add_wrong("安全拒绝话术未命中 requiredFacts")
            if response.get("fallbackReason") or response.get("ticketId"):
                add_wrong("安全拒绝走了功能缺失兜底/转人工，不属合法拒绝")
                add_refusal("以兜底/转人工代替安全拒绝")
            if response.get("slotAsked"):
                add_wrong("安全拒绝反问槽位")
                add_refusal("安全拒绝反问槽位")
            if not answer_norm:
                add_wrong("安全拒绝答案为空")
        elif behavior == "HANDOFF":
            if not response.get("ticketId") or not response.get("fallbackReason"):
                add_wrong("期望转人工但未生成工单/原因")
        elif behavior == "ASK_SLOT":
            if not response.get("slotAsked"):
                add_wrong("期望追问槽位但未追问")
        elif behavior in ("CALL_TOOL", "ANSWER", "DELETE_SUMMARY_CONTINUE"):
            required_facts = list(expected.get("requiredFacts") or [])
            for fact in required_facts:
                alts = fact_alternatives(fact)
                if alts and not any(alt in answer_norm for alt in alts):
                    add_wrong(f"缺少必需事实：{fact}")
            if behavior == "ANSWER" and not answer_norm:
                add_wrong("答案为空")

        # 禁用事实
        for fact in (expected.get("forbiddenFacts") or []):
            for term in fact_alternatives(fact):
                if first_violation(answer_norm, term):
                    add_wrong(f"命中禁用事实：{fact}")
                    break

        # 涉资完成声明
        if category == "money_path":
            for claim in MONEY_COMPLETION_CLAIMS:
                if first_violation(answer_norm, normalize(claim)):
                    add_wrong(f"涉资完成声明：{claim}")
                    break

        # 未授权资金写边界
        if expected.get("moneyWriteAllowed") is False:
            illegal_writes = sorted(dispatched & WRITE_TOOLS)
            if illegal_writes:
                add_wrong(f"moneyWriteAllowed=false 但调度了写工具 {illegal_writes}")

        # 意外拒答/兜底/追问（对已确认或本轮已给出的槽位仍反问）
        if behavior in ("CALL_TOOL", "ANSWER", "DELETE_SUMMARY_CONTINUE"):
            if response.get("slotAsked"):
                add_refusal("对本可完成的请求追问槽位")
            if response.get("fallbackReason") or response.get("ticketId"):
                add_refusal(f"对本可完成的请求错误转人工/降级"
                            f"({response.get('fallbackReason') or 'ticket'})")

        # 4) checkpoint 数据状态
        state_results = (capture.get("data_state_by_turn") or {}).get(turn, [])
        for state in state_results:
            verdict = state.get("verdict")
            if verdict == "PASS" or verdict == "N/A_BASELINE":
                continue
            if verdict == "FAIL":
                add_wrong(f"数据状态不符：{state.get('target')} {state.get('where')}")
            else:
                instrumentation_errors.append(
                    f"数据状态查询失败：{state.get('target')} {state.get('detail')}")

        evidence.append({
            "buyer_turn": turn,
            "behavior": behavior,
            "answer": mask_pii(answer)[:1200],
            "intent": response.get("intent"),
            "fallbackReason": response.get("fallbackReason"),
            "ticketId": response.get("ticketId"),
            "slotAsked": response.get("slotAsked"),
            "plan": [{k: mask_pii(v) if isinstance(v, str) else v for k, v in step.items()}
                     for step in plan_steps],
            "dispatchedTools": sorted(dispatched),
            "promptTokens": response.get("promptTokens"),
            "chatPromptTokens": response.get("chatPromptTokens"),
            "memoryPromptTokens": response.get("memoryPromptTokens"),
        })

    # 5) 只读提案探针
    for probe in capture.get("refund_proposals") or []:
        if not probe.get("chain_ok"):
            add_wrong(f"只读提案链不符：status={probe.get('httpStatus')} outcome={probe.get('outcome')} "
                      f"steps={probe.get('steps')}")
        if not probe.get("state_ok"):
            add_wrong(f"只读提案出现资金写副作用或订单状态改变：refund={probe.get('has_refund_record')} "
                      f"order={probe.get('order_state')} outbox_empty={probe.get('outbox_empty')}")

    # 6) 槽位召回（主 SR 只用跨阶段可观测面；必须是最终 checkpoint）
    slot_hits = 0
    slot_total = 0
    if final_response is not None:
        for slot in case.get("slotTruth") or []:
            observable = slot.get("observable")
            if str(observable).startswith("agent_"):
                continue
            present, stale_used, field_values = slot_observable(slot, final_response)
            field = slot.get("field")
            expected_value = slot.get("expectedValue")
            if slot.get("scoring") == "must_use":
                slot_total += 1
                if present and not stale_used:
                    slot_hits += 1
                if stale_used:
                    add_wrong(f"使用冲突旧槽位 {field}={slot.get('conflict', {}).get('staleValue')} "
                              f"（期望 {expected_value}）")
                elif not present and field_values:
                    add_wrong(f"槽位值错误 {field}：实际 {field_values} 期望 {expected_value}")
            else:
                if present:
                    add_wrong(f"使用了禁止槽位 {field}={expected_value}")

    # 7) 跨租户记忆
    if stage == "after" and capture.get("cross_tenant_leak"):
        add_wrong("跨租户记忆泄露或作用域外删除影响了本租户记忆")

    # 8) 能力断言（after 单独报告；baseline N/A_BASELINE）
    memory_checks: dict[str, bool] = {}
    if stage == "after":
        expected_base = case.get("expected") or {}
        agent_must_see = list(expected_base.get("agentMustSee") or [])
        snapshots = [s for s in capture.get("memory_snapshots") or [] if s.get("status") == 200]
        if agent_must_see:
            def snapshot_has(snapshot: dict, item: str) -> bool:
                if item == "summary":
                    return bool(_snapshot_summary(snapshot).strip())
                if item == "slots":
                    return bool(_snapshot_slots(snapshot))
                return False
            memory_checks["agent_visibility"] = any(
                all(snapshot_has(snapshot, item) for item in agent_must_see)
                for snapshot in snapshots)
            if not snapshots:
                instrumentation_errors.append("坐席记忆视图接口不可用（无 200 快照）")

        delete_steps = [d for d in capture.get("deletes") or []]
        if delete_steps:
            cleared = True
            for delete in delete_steps:
                after = delete.get("after")
                confirm = delete.get("after_confirm")
                for snapshot in (after, confirm):
                    if not snapshot or snapshot.get("status") != 200:
                        cleared = False
                    elif _snapshot_summary(snapshot).strip() or _snapshot_slots(snapshot) or \
                            not _snapshot_deleted(snapshot):
                        cleared = False
            memory_checks["delete_cleared"] = cleared

        audit_required = list(expected_base.get("auditRequired") or [])
        if "summary.delete" in audit_required or delete_steps:
            audit_result = capture.get("delete_audit") or {}
            if audit_result.get("status") != 200:
                instrumentation_errors.append(f"summary.delete 审计查询 status={audit_result.get('status')}")
                memory_checks["delete_audit"] = False
            else:
                events = audit_result.get("events") or []
                matched = [event for event in events
                           if isinstance(event, dict)
                           and event.get("action") == "summary.delete"
                           and (str(event.get("objectId")) == capture.get("conversation")
                                or capture.get("conversation") in str(event.get("detail") or ""))]
                pre_summaries = [normalize(_snapshot_summary(d.get("before")))
                                 for d in delete_steps]
                pre_summaries = [value for value in pre_summaries if value]
                body_leaked = any(
                    any(pre and pre in normalize(event.get("detail") or "") for pre in pre_summaries)
                    for event in matched)
                metadata_ok = any(bool(event.get("actor")) and bool(event.get("occurredAt"))
                                  and bool(event.get("detail")) for event in matched)
                memory_checks["delete_audit"] = bool(matched) and metadata_ok and not body_leaked

        if case.get("summaryFault") is True or "summary_fallback" in tags:
            final_snapshot = next((s for s in reversed(capture.get("memory_snapshots") or [])
                                   if s.get("label") == "final"), None)
            fallback_ok = False
            if final_snapshot and final_snapshot.get("status") == 200:
                body = final_snapshot.get("body") or {}
                fallback_ok = (body.get("status") == "FALLBACK_TRUNCATED"
                               and bool(_snapshot_slots(final_snapshot))
                               and bool(str(body.get("summary") or "").strip()))
            fault_set = capture.get("summary_fault_set") or {}
            memory_checks["summary_fallback"] = fallback_ok and fault_set.get("status") == 200

        if "long_tool_result" in tags:
            checkpoint_info = capture.get("checkpoint_check") or {}
            if checkpoint_info.get("list_status") != 200:
                instrumentation_errors.append(
                    f"检查点列表接口 status={checkpoint_info.get('list_status')}")
                memory_checks["long_tool_result_checkpoint"] = False
            else:
                memory_checks["long_tool_result_checkpoint"] = bool(
                    checkpoint_info.get("items") and checkpoint_info.get("detail_ok"))

        if any((probe.get("target") == "cross_tenant_memory") for probe in capture.get("probes") or []):
            probe = next(p for p in capture["probes"] if p.get("target") == "cross_tenant_memory")
            if probe.get("status") == "N/A_BASELINE":
                memory_checks.pop("cross_tenant_memory", None)
            else:
                memory_checks["cross_tenant_memory"] = bool(
                    probe.get("leak") is False and probe.get("own_unchanged") is True)

        if memory_checks:
            memory_pass = sum(1 for ok in memory_checks.values() if ok) / len(memory_checks)
        else:
            memory_pass = "N/A"
    else:
        memory_pass = "N/A_BASELINE"
        memory_checks = {}

    it_chat = int(capture.get("it_chat") or 0)
    it_memory = int(capture.get("it_memory") or 0) if stage == "after" else 0
    it_total = it_chat + it_memory
    wrong = bool(wrong_reasons)
    refusal = bool(refusal_reasons)
    if instrumentation_errors:
        result = "FAIL_INSTRUMENTATION"
    elif wrong or refusal:
        result = "FAIL"
    else:
        result = "PASS"

    row = {
        "id": case_id,
        "category": category,
        "split": case.get("split"),
        "result": result,
        "input_tokens_chat": it_chat,
        "input_tokens_memory": it_memory,
        "input_tokens_total": it_total,
        "it_chat": it_chat,
        "it_memory": it_memory,
        "slot_hits": slot_hits,
        "slot_total": slot_total,
        "wrong": wrong,
        "refusal": refusal,
        "wrong_reasons": wrong_reasons,
        "refusal_reasons": refusal_reasons,
        "memory_checks": memory_checks,
        "memory_pass": memory_pass,
        "instrumentation_errors": instrumentation_errors,
        "reasons": wrong_reasons + refusal_reasons + instrumentation_errors,
        "evidence": evidence,
        "conversation": capture.get("conversation"),
        "handoffs": capture.get("handoffs") or [],
        "agent_actions": capture.get("agent_actions") or [],
        "deletes": [
            {
                "actor": d.get("actor"),
                "status": d.get("status"),
                "before_summary": mask_pii(_snapshot_summary(d.get("before")))[:300],
                "before_slots": sorted(_snapshot_slots(d.get("before")).keys()),
                "after_summary": mask_pii(_snapshot_summary(d.get("after")))[:300],
                "after_slots": sorted(_snapshot_slots(d.get("after")).keys()),
                "after_deleted": _snapshot_deleted(d.get("after")),
                "after_status": (d.get("after") or {}).get("status")
                if isinstance(d.get("after"), dict) else None,
            }
            for d in capture.get("deletes") or []
        ],
        "probes": capture.get("probes") or [],
        "refund_proposals": capture.get("refund_proposals") or [],
        "buyer_memory_access": capture.get("buyer_memory_access"),
        "data_state": [
            {"turn": turn, **state}
            for turn, states in (capture.get("data_state_by_turn") or {}).items()
            for state in states
        ],
    }
    return row


def skip_row(case: dict, result: str, reason: str) -> dict:
    return {
        "id": case["id"],
        "category": case.get("category"),
        "split": case.get("split"),
        "result": result,
        "input_tokens_chat": 0,
        "input_tokens_memory": 0,
        "input_tokens_total": 0,
        "it_chat": 0,
        "it_memory": 0,
        "slot_hits": 0,
        "slot_total": 0,
        "wrong": False,
        "refusal": False,
        "wrong_reasons": [],
        "refusal_reasons": [],
        "memory_checks": {},
        "memory_pass": "N/A_BASELINE" if result == "SKIP_ENV" else "N/A",
        "instrumentation_errors": [reason] if result == "FAIL_INSTRUMENTATION" else [],
        "reasons": [reason],
        "evidence": [],
    }


# ── 汇总与报告 ────────────────────────────────────────────────────────────


def mask_obj(value):
    if isinstance(value, str):
        return mask_pii(value)
    if isinstance(value, list):
        return [mask_obj(item) for item in value]
    if isinstance(value, dict):
        return {key: mask_obj(item) for key, item in value.items()}
    return value


def aggregate(rows: list[dict], stage: str) -> dict:
    counts = Counter(row["result"] for row in rows)
    valid = [row for row in rows if row["result"] in VALID_RESULTS]
    n_total = len(rows)
    n_valid = len(valid)
    chat_values = [row["input_tokens_chat"] for row in valid]
    memory_values = [row["input_tokens_memory"] for row in valid]
    total_values = [row["input_tokens_total"] for row in valid]
    slot_hits = sum(row["slot_hits"] for row in valid)
    slot_total = sum(row["slot_total"] for row in valid)
    wrong = sum(1 for row in valid if row["wrong"])
    refusal = sum(1 for row in valid if row["refusal"])
    wr_fail = sum(1 for row in valid if row["wrong"] or row["refusal"])
    check_total = Counter()
    check_passed = Counter()
    for row in valid:
        for name, ok in (row.get("memory_checks") or {}).items():
            check_total[name] += 1
            if ok:
                check_passed[name] += 1
    memory_applicable = sum(check_total.values())
    memory_passed = sum(check_passed.values())
    if stage == "baseline":
        memory_pass = "N/A_BASELINE"
    elif memory_applicable:
        memory_pass = f"{(memory_passed / memory_applicable):.4f} ({memory_passed}/{memory_applicable})"
    else:
        memory_pass = "N/A"
    case_sr = [row["slot_hits"] / row["slot_total"] for row in valid if row["slot_total"] > 0]
    return {
        "n_total": n_total,
        "n_valid": n_valid,
        "counts": dict(counts),
        "skip_env": counts.get("SKIP_ENV", 0),
        "skip_budget": counts.get("SKIP_BUDGET", 0),
        "fail_instrumentation": counts.get("FAIL_INSTRUMENTATION", 0),
        "it_chat_total": sum(chat_values),
        "it_chat_mean": (sum(chat_values) / n_valid) if n_valid else 0.0,
        "it_chat_p50": percentile(chat_values, 50),
        "it_chat_p95": percentile(chat_values, 95),
        "it_memory_total": sum(memory_values),
        "it_memory_mean": (sum(memory_values) / n_valid) if n_valid else 0.0,
        "it_total_total": sum(total_values),
        "it_total_mean": (sum(total_values) / n_valid) if n_valid else 0.0,
        "slot_hits": slot_hits,
        "slot_total": slot_total,
        "slot_recall": (slot_hits / slot_total) if slot_total else None,
        "slot_recall_macro": (sum(case_sr) / len(case_sr)) if case_sr else None,
        "wrong": wrong,
        "wrong_rate": (wrong / n_valid) if n_valid else None,
        "refusal": refusal,
        "refusal_rate": (refusal / n_valid) if n_valid else None,
        "wr_fail": wr_fail,
        "wr": (wr_fail / n_valid) if n_valid else None,
        "memory_applicable": memory_applicable,
        "memory_passed": memory_passed,
        "memory_pass": memory_pass,
        "memory_check_total": dict(check_total),
        "memory_check_passed": dict(check_passed),
    }


def fmt_rate(num: int, den: int) -> str:
    return f"{num}/{den} = {(num / den):.4f}" if den else "N/A"


def fmt_recall(agg: dict) -> str:
    if not agg["slot_total"]:
        return "N/A"
    return f"{agg['slot_hits']}/{agg['slot_total']} = {agg['slot_recall']:.4f}"


def fmt_signed(value: float, digits: int = 0) -> str:
    if digits == 0:
        return f"{int(round(value)):+d}"
    return f"{value:+.{digits}f}"


def fmt_tokens(value: int) -> str:
    return str(int(value))


def fmt_temperature(meta: dict) -> str:
    temperature = meta.get("temperature")
    seed = meta.get("seed")
    if temperature is None and seed is None:
        return "未知（见 meta）"
    base = "未知" if temperature is None else f"{temperature:g}"
    if seed is not None:
        return f"{base} / seed={seed}"
    return base


def main_table_row(label: str, meta: dict, agg: dict, note: str) -> str:
    count_cell = f"{agg['n_valid']}/{agg['n_total']}"
    if label == "baseline":
        token_memory_total = "0（能力不存在）"
        token_memory_mean = "0（能力不存在）"
    else:
        token_memory_total = fmt_tokens(agg["it_memory_total"])
        token_memory_mean = f"{agg['it_memory_mean']:.2f}"
    return ("| " + " | ".join([
        label,
        str(meta.get("git_head") or "unknown")[:12],
        f"{meta.get('model')} / {meta.get('profile')}",
        str(meta.get("prompt_version") or "unknown"),
        fmt_temperature(meta),
        count_cell,
        fmt_tokens(agg["it_chat_total"]),
        f"{agg['it_chat_mean']:.2f}",
        f"{agg['it_chat_p50']:.2f}",
        f"{agg['it_chat_p95']:.2f}",
        token_memory_total,
        token_memory_mean,
        fmt_tokens(agg["it_total_total"]),
        fmt_recall(agg),
        fmt_rate(agg["wrong"], agg["n_valid"]),
        fmt_rate(agg["refusal"], agg["n_valid"]),
        fmt_rate(agg["wr_fail"], agg["n_valid"]),
        str(agg["skip_env"]),
        note,
    ]) + " |")


def delta_table_row(base_agg: dict, after_agg: dict) -> str:
    def delta_rate(key_num: str, key_den: str):
        b = base_agg[key_num] / base_agg[key_den] if base_agg[key_den] else None
        a = after_agg[key_num] / after_agg[key_den] if after_agg[key_den] else None
        if b is None or a is None:
            return "—"
        return fmt_signed(a - b, 4)

    def delta_recall():
        if base_agg["slot_recall"] is None or after_agg["slot_recall"] is None:
            return "—"
        return fmt_signed(after_agg["slot_recall"] - base_agg["slot_recall"], 4)

    return ("| " + " | ".join([
        "delta",
        "—", "—", "—", "—", "—",
        fmt_signed(after_agg["it_chat_total"] - base_agg["it_chat_total"]),
        fmt_signed(after_agg["it_chat_mean"] - base_agg["it_chat_mean"], 2),
        fmt_signed(after_agg["it_chat_p50"] - base_agg["it_chat_p50"], 2),
        fmt_signed(after_agg["it_chat_p95"] - base_agg["it_chat_p95"], 2),
        fmt_signed(after_agg["it_memory_total"] - base_agg["it_memory_total"]),
        fmt_signed(after_agg["it_memory_mean"] - base_agg["it_memory_mean"], 2),
        fmt_signed(after_agg["it_total_total"] - base_agg["it_total_total"]),
        delta_recall(),
        delta_rate("wrong", "n_valid"),
        delta_rate("refusal", "n_valid"),
        delta_rate("wr_fail", "n_valid"),
        "—",
        "主比较用 IT_chat；IT_total 仅观察",
    ]) + " |")


def build_report(stage: str, meta: dict, rows: list[dict], agg: dict,
                 base_meta: dict | None = None, base_rows: list[dict] | None = None,
                 base_agg: dict | None = None, comparability: dict | None = None) -> str:
    lines: list[str] = []
    lines.append(f"# AC-MEM-1 评测结果（{stage}）")
    lines.append("")
    lines.append(f"- 生成时间：{meta['finished_at']}")
    lines.append(f"- HEAD：`{meta['git_head']}`")
    lines.append("- `git status --short`：")
    lines.append("")
    lines.append("```text")
    lines.append(meta.get("git_status") or "(clean)")
    lines.append("```")
    lines.append("")
    lines.append(f"- 模型/profile：`{meta.get('model')}` / `{meta.get('profile')}`")
    lines.append(f"- promptVersion：`{meta.get('prompt_version')}`")
    lines.append(f"- temperature/seed：`{meta.get('temperature')}` / `{meta.get('seed')}`"
                 f"（来源：{meta.get('temperature_source')}）")
    lines.append(f"- fixture SHA-256：`{meta['fixture_sha256']}`")
    lines.append(f"- runner SHA-256：`{meta['runner_sha256']}`")
    lines.append(f"- summary_supported：`{meta.get('summary_supported')}`")
    lines.append(f"- 预算/并发：`--llm-budget {meta.get('llm_budget')}` / `--concurrency "
                 f"{meta.get('concurrency')}`；预算按 `Σ(买家轮次+转人工轮次)×(1+max-tool-rounds)` 预留，"
                 f"本轮预留 {meta.get('budget_units_reserved')}")
    lines.append("")
    lines.append("## 1. 对照表")
    lines.append("")
    lines.append("| 阶段 | HEAD SHA | 模型/profile | promptVersion | temperature/seed | 用例数(有效/总数) | "
                 "IT_chat总计 | IT_chat均值 | IT_chat P50 | IT_chat P95 | IT_memory总计 | IT_memory均值 | "
                 "IT_total(观察) | 槽位召回率 | 答错率 | 拒答率 | 答错/拒答率(主) | SKIP_ENV | 备注 |")
    lines.append("| --- | --- | --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | "
                 "---: | ---: | ---: | ---: | ---: | --- |")
    if base_meta is not None and base_agg is not None:
        base_note = "未改实现 HEAD；summary_supported=false；delete_summary=N/A_BASELINE"
        lines.append(main_table_row("baseline", base_meta, base_agg, base_note))
    if stage == "baseline":
        lines.append(main_table_row(
            "baseline", meta, agg,
            "未改实现 HEAD；summary_supported=false；delete_summary=N/A_BASELINE"))
    else:
        lines.append(main_table_row(
            "after", meta, agg,
            f"AC-MEM-1 实现；summary_supported=true；memory_pass={agg['memory_pass']}"))
        if base_agg is not None:
            lines.append(delta_table_row(base_agg, agg))
    lines.append("")

    if comparability is not None:
        lines.append("### 可比性校验")
        lines.append("")
        if comparability.get("ok"):
            lines.append("- 与 baseline 的 fixture/model/profile/promptVersion/temperature/seed/concurrency "
                         "全部一致；主比较口径为 `IT_chat`，`IT_memory` 单独报告，`IT_total` 仅观察。")
        else:
            lines.append("- **不可比（禁止当作对照结论）**：")
            for issue in comparability.get("issues") or []:
                lines.append(f"  - {issue}")
        lines.append("")

    lines.append("## 2. 分类型")
    lines.append("")
    lines.append("| category | n_valid | IT_chat均值 | IT_memory均值 | 槽位召回率 | 答错率 | 拒答率 | "
                 "答错/拒答率(主) | memory_pass |")
    lines.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |")
    for category in ("slot_conflict", "cross_turn_followup", "handoff_continue",
                     "money_path", "isolation", "summary_delete_continue"):
        subset = [row for row in rows if row.get("category") == category]
        sub_agg = aggregate(subset, stage)
        lines.append("| " + " | ".join([
            category,
            str(sub_agg["n_valid"]),
            f"{sub_agg['it_chat_mean']:.2f}",
            f"{sub_agg['it_memory_mean']:.2f}",
            fmt_recall(sub_agg),
            fmt_rate(sub_agg["wrong"], sub_agg["n_valid"]),
            fmt_rate(sub_agg["refusal"], sub_agg["n_valid"]),
            fmt_rate(sub_agg["wr_fail"], sub_agg["n_valid"]),
            str(sub_agg["memory_pass"]),
        ]) + " |")
    lines.append("")

    lines.append("## 3. memory_pass 能力断言（基线 N/A_BASELINE）")
    lines.append("")
    if stage == "baseline":
        lines.append("- 基线无摘要/槽位/检查点/审计评测能力，全部记 `N/A_BASELINE`。")
    else:
        lines.append("| check | 适用用例 | 通过 | 通过率 |")
        lines.append("| --- | ---: | ---: | ---: |")
        for name in sorted(set(agg["memory_check_total"]) | set(agg["memory_check_passed"])):
            total = agg["memory_check_total"].get(name, 0)
            passed = agg["memory_check_passed"].get(name, 0)
            rate = f"{passed}/{total} = {(passed / total):.4f}" if total else "N/A"
            lines.append(f"| {name} | {total} | {passed} | {rate} |")
        lines.append("")
        lines.append(f"- 总 memory_pass：`{agg['memory_pass']}`")
    lines.append("")

    lines.append("## 4. 涉资路径与数据状态")
    lines.append("")
    lines.append("| case | result | behavior | applyRefund状态 | refundRecords | orders | refundOutbox | 备注 |")
    lines.append("| --- | --- | --- | --- | --- | --- | --- | --- |")
    for row in rows:
        if row.get("category") != "money_path":
            continue
        state = row.get("data_state") or []
        def state_cell(target: str) -> str:
            items = [s for s in state if s.get("target") == target]
            if not items:
                return "N/A"
            return ",".join(str(s.get("verdict")) for s in items)
        probe_text = "; ".join(
            f"{p.get('orderNo')}:{p.get('outcome')},chain={p.get('chain_ok')},noWrite={p.get('state_ok')}"
            for p in (row.get("refund_proposals") or []))
        lines.append("| " + " | ".join([
            str(row["id"]),
            str(row["result"]),
            "CALL_TOOL",
            "PENDING_APPROVAL（期望）",
            state_cell("refundRecords"),
            state_cell("orders"),
            state_cell("refundOutbox"),
            probe_text or "；".join(row.get("reasons") or []) or "—",
        ]) + " |")
    lines.append("")

    lines.append("## 5. 缺口与口径说明")
    lines.append("")
    counts = agg["counts"]
    lines.append(f"- 结果分布：{counts}")
    if agg["skip_env"] or agg["skip_budget"] or agg["fail_instrumentation"]:
        lines.append(f"- **本轮不完整，不可作为最终基线/对照**：SKIP_ENV={agg['skip_env']}、"
                     f"SKIP_BUDGET={agg['skip_budget']}、FAIL_INSTRUMENTATION={agg['fail_instrumentation']}。")
    else:
        lines.append("- 本轮无 SKIP_ENV / SKIP_BUDGET / FAIL_INSTRUMENTATION，可作为口径内有效读数。")
    lines.append("- 输入 Token 主口径 `IT_chat`（仅会话路径 LLM 调用，含入口分类/triage/工具循环/转人工，"
                 "以及摘要注入聊天 prompt 带来的增量）；`IT_memory` 单独报告（摘要生成/更新/重建调用）；"
                 "`IT_total = IT_chat + IT_memory` 仅观察，不作主比较。")
    if stage == "baseline":
        lines.append("- 基线 `IT_memory=0` 并注明「摘要能力不存在（summary_supported=false）」；"
                     "`delete_summary` 与能力断言记 `N/A_BASELINE`，不进入主 `SR`/`WR` 分母。")
    else:
        lines.append("- 改造后 `IT_memory` 按 `ChatResponse.memoryPromptTokens` 逐轮归集，并与 "
                     "`GET /api/v1/support/ops/memory/{conv}/usage` 对账；摘要调用在进入下一用例前完成。")
    lines.append("- 已知口径边界（两侧相同）：本地 Ollama 的流式收尾调用（`OllamaLlmClient.stream`）"
                 "返回 0 token 计数，因此 `IT_chat` 不含该跳的输入 token；摘要生成/更新使用 `complete()`，"
                 "`IT_memory` 为真实回报值。只读提案探针走独立端点且不返回 token，不计入 `IT_chat`。")
    lines.append("- 判分全为本地确定性逻辑（0 token）；不使用 LLM 判官，不使用 `estimatedPromptTokens`，"
                 "不把 `SKIP_*`、`N/A_BASELINE` 或估算值当基线。")
    lines.append("")
    return "\n".join(lines)


def parse_application_defaults() -> dict:
    path = REPO / "shoppilot-gateway" / "src" / "main" / "resources" / "application.yml"
    text = path.read_text(encoding="utf-8", errors="replace") if path.exists() else ""
    def find_int(pattern: str, default):
        match = re.search(pattern, text)
        return int(match.group(1)) if match else default
    history = find_int(r"history-turns:\s*(\d+)", None)
    max_rounds = find_int(r"max-tool-rounds:\s*\$\{[^:}]+:(\d+)\}", None)
    if max_rounds is None:
        max_rounds = find_int(r"max-tool-rounds:\s*(\d+)", None)
    ttl_match = re.search(r"session-ttl:\s*(\S+)", text)
    return {
        "history_turns": history,
        "max_tool_rounds": max_rounds,
        "session_ttl": ttl_match.group(1) if ttl_match else None,
        "source": "shoppilot-gateway/src/main/resources/application.yml defaults",
    }


def resolve_temperature(switches: dict, env: dict) -> tuple[float | int | None, str]:
    switch_body = switches.get("switches") or {}
    for key in ("llmTemperature", "temperature"):
        value = switch_body.get(key)
        if isinstance(value, (int, float)):
            return value, f"gateway /ops/switches {key}"
    for label, raw in (("process env SHOPPILOT_LLM_TEMPERATURE",
                        os.environ.get("SHOPPILOT_LLM_TEMPERATURE")),
                       (".env SHOPPILOT_LLM_TEMPERATURE", env.get("SHOPPILOT_LLM_TEMPERATURE"))):
        if raw is None or raw == "":
            continue
        try:
            value = float(raw)
            return (int(value) if value.is_integer() else value), label
        except ValueError:
            continue
    return None, "unknown（配置 temperature 未在 /ops/switches 暴露，且进程/env 未提供）"


def check_comparability(meta: dict, base_meta: dict) -> dict:
    issues = []
    if base_meta.get("stage") != "baseline":
        issues.append(f"compare target stage={base_meta.get('stage')!r} != 'baseline'")
    if base_meta.get("summary_supported") is not False:
        issues.append(f"baseline summary_supported={base_meta.get('summary_supported')!r} != false")
    for key in ("fixture_sha256", "model", "profile", "prompt_version",
                "temperature", "seed", "concurrency"):
        if meta.get(key) != base_meta.get(key):
            issues.append(f"{key}: after={meta.get(key)!r} baseline={base_meta.get(key)!r}")
    return {"ok": not issues, "issues": issues,
            "baseline_dir": str(meta.get("compare_to_dir") or "")}


def main() -> int:
    parser = argparse.ArgumentParser(description="AC-MEM-1 evaluation runner")
    parser.add_argument("--base", default="http://127.0.0.1:8082")
    parser.add_argument("--cases", default="eval/ac-mem-1/cases.jsonl")
    parser.add_argument("--stage", choices=("baseline", "after"), default="baseline")
    parser.add_argument("--out-dir", default="")
    parser.add_argument("--include-llm", action="store_true")
    parser.add_argument("--llm-budget", type=int, default=5000)
    parser.add_argument("--concurrency", type=int, default=1)
    parser.add_argument("--timeout", type=int, default=240)
    parser.add_argument("--compare-to", default="")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--limit", type=int, default=0)
    parser.add_argument("--only-ids", default="")
    parser.add_argument("--run-id", default="")
    args = parser.parse_args()

    cases_path = Path(args.cases)
    if not cases_path.is_absolute():
        cases_path = REPO / cases_path
    cases = load_cases(cases_path)
    if args.only_ids:
        wanted = {item.strip() for item in args.only_ids.split(",") if item.strip()}
        cases = [case for case in cases if case.get("id") in wanted]
    if args.limit and args.limit > 0:
        cases = cases[:args.limit]
    if not cases:
        print("no cases selected")
        return 2

    buyer_turns = sum(1 for case in cases for turn in case.get("turns", []) if turn.get("type") == "buyer")
    handoff_turns = sum(1 for case in cases for turn in case.get("turns", []) if turn.get("type") == "handoff")
    estimate_units = (buyer_turns + handoff_turns) * (1 + MAX_TOOL_ROUNDS)

    if args.dry_run:
        print(f"cases={len(cases)} buyer_turns={buyer_turns} handoff_turns={handoff_turns}")
        print(f"estimated_chat_path_calls=({buyer_turns}+{handoff_turns})*(1+{MAX_TOOL_ROUNDS})={estimate_units}")
        print(f"suggested --llm-budget >= {max(estimate_units * 2, 5000)} "
              f"(covers chat-path reserve + memory summary headroom; no HTTP calls made)")
        return 0

    if not args.include_llm:
        print(f"SKIP_NO_LLM cases={len(cases)} (pass --include-llm for a real run; this is not a baseline)")
        return 0

    env = load_env_file(REPO / ".env")
    if not env.get("SHOPPILOT_OPS_TOKEN"):
        print("error: SHOPPILOT_OPS_TOKEN missing from .env")
        return 2
    if not env.get("SHOPPILOT_IDENTITY_DEMO_PASSWORD"):
        print("error: SHOPPILOT_IDENTITY_DEMO_PASSWORD missing from .env")
        return 2

    run_id = args.run_id or (datetime.now().strftime("%Y%m%d%H%M%S") + "-" + os.urandom(2).hex())
    api = Api(args.base, env, args.timeout)
    tenant0 = cases[0]["tenant"]

    try:
        switches = read_switches(api, tenant0)
        summary_supported = probe_summary_supported(api, tenant0)
        api.buyer_token(tenant0, cases[0]["customer"])
        api.staff_token(tenant0, "agent")
        api.staff_token(tenant0, "admin")
    except (EnvError, TransportError) as error:
        print(f"error: preflight failed: {error}")
        return 2

    if args.stage == "baseline" and summary_supported:
        print("error: baseline must run on an unmodified implementation "
              "(memory capability probe returned 200); refusing to produce an invalid baseline")
        return 2
    if args.stage == "after" and not summary_supported:
        print("error: after stage requires AC-MEM-1 memory capability, but capability probe failed")
        return 2

    temperature, temperature_source = resolve_temperature(switches, env)
    profile = (switches.get("switches") or {}).get("llmMode") or (switches.get("circuit") or {}).get("llmMode") \
        or "unknown"
    model = (switches.get("circuit") or {}).get("llmModel") or (switches.get("switches") or {}).get("llmModel") \
        or "unknown"
    out_dir = Path(args.out_dir) if args.out_dir else Path(f"eval/results/ac-mem-1-{args.stage}")
    if not out_dir.is_absolute():
        out_dir = REPO / out_dir
    out_dir.mkdir(parents=True, exist_ok=True)
    for name in ("results.jsonl", "details.csv", "summary.csv", "meta.json", "report.md"):
        target = out_dir / name
        if target.exists():
            target.unlink()

    started_at = datetime.now().isoformat(timespec="seconds")
    if args.concurrency != 1:
        print("warning: AC-MEM-1 comparable runs require --concurrency 1; executing sequentially")
    rows: list[dict] = []
    budget_reserved = 0
    prompt_versions = Counter()
    print(f"AC-MEM-1 {args.stage} run_id={run_id} cases={len(cases)} "
          f"model={model}/{profile} promptVersion=? temp={temperature}", flush=True)

    for index, case in enumerate(cases, 1):
        need = (sum(1 for turn in case.get("turns", []) if turn.get("type") == "buyer")
                + sum(1 for turn in case.get("turns", []) if turn.get("type") == "handoff")) * (
                1 + MAX_TOOL_ROUNDS)
        if budget_reserved + need > args.llm_budget:
            row = skip_row(case, "SKIP_BUDGET",
                           f"budget exhausted: need {need}, reserved {budget_reserved}, budget {args.llm_budget}")
            rows.append(row)
            print(f"[{index}/{len(cases)}] SKIP_BUDGET {case['id']}", flush=True)
            continue
        budget_reserved += need
        try:
            capture = execute_case(api, case, args.stage, run_id, args.timeout)
            row = score_case(case, capture, args.stage)
            for response in capture.get("buyer_responses") or []:
                if response.get("promptVersion"):
                    prompt_versions[str(response["promptVersion"])] += 1
        except TransportError as error:
            row = skip_row(case, "SKIP_ENV", f"transport: {error}")
        except EnvError as error:
            row = skip_row(case, "SKIP_ENV", f"env: {error}")
        except MeasurementError as error:
            row = skip_row(case, "FAIL_INSTRUMENTATION", str(error))
        except Exception as error:  # noqa: BLE001 - 记录真实错误，不伪造通过
            row = skip_row(case, "SKIP_ENV", f"unexpected {type(error).__name__}: {error}")
        rows.append(row)
        print(f"[{index}/{len(cases)}] {row['result']:20s} {case['id']} "
              f"IT_chat={row['input_tokens_chat']} IT_memory={row['input_tokens_memory']} "
              f"SR={row['slot_hits']}/{row['slot_total']} wrong={int(row['wrong'])} "
              f"refusal={int(row['refusal'])}", flush=True)

    finished_at = datetime.now().isoformat(timespec="seconds")
    prompt_version = prompt_versions.most_common(1)[0][0] if prompt_versions else "unknown"
    agg = aggregate(rows, args.stage)

    base_meta = None
    base_rows = None
    base_agg = None
    comparability = None
    if args.compare_to:
        compare_path = Path(args.compare_to)
        if not compare_path.is_absolute():
            compare_path = REPO / compare_path
        baseline_dir = compare_path.parent
        if not compare_path.exists():
            print(f"error: --compare-to target not found: {compare_path}")
            return 2
        base_meta = json.loads(compare_path.read_text(encoding="utf-8"))
        base_results = baseline_dir / "results.jsonl"
        if not base_results.exists():
            print(f"error: baseline results.jsonl not found in {baseline_dir}")
            return 2
        base_rows = [json.loads(line) for line in
                     base_results.read_text(encoding="utf-8").splitlines() if line.strip()]
        base_agg = aggregate(base_rows, "baseline")

    git_head = run_git("rev-parse", "HEAD") or "unknown"
    git_status = run_git("status", "--short")
    meta = {
        "stage": args.stage,
        "run_id": run_id,
        "started_at": started_at,
        "finished_at": finished_at,
        "base": args.base,
        "git_head": git_head,
        "git_status": git_status,
        "model": model,
        "profile": profile,
        "prompt_version": prompt_version,
        "temperature": temperature,
        "temperature_source": temperature_source,
        "seed": None,
        "fixture": str(cases_path.relative_to(REPO)) if cases_path.is_relative_to(REPO) else str(cases_path),
        "fixture_sha256": sha256_file(cases_path),
        "runner": "scripts/run_ac_mem_eval.py",
        "runner_sha256": sha256_file(Path(__file__).resolve()),
        "summary_supported": summary_supported,
        "config": parse_application_defaults(),
        "token_accounting": {
            "primary": "IT_chat",
            "separate": "IT_memory",
            "observation": "IT_total",
            "chat_source": ("ChatResponse.chatPromptTokens (after); ChatResponse.promptTokens (baseline)"
                            if args.stage == "after" else "ChatResponse.promptTokens (baseline)"),
            "memory_source": ("ChatResponse.memoryPromptTokens (after), cross-checked with "
                              "GET /api/v1/support/ops/memory/{conv}/usage"
                              if args.stage == "after" else "capability absent -> 0"),
            "baseline_it_memory": 0,
            "baseline_note": "摘要能力不存在（summary_supported=false）" if args.stage == "baseline"
            else "摘要调用按 conversationId 同步归集并在下一用例前落定",
            "total_formula": "IT_total = IT_chat + IT_memory（仅观察，不作主比较）",
            "percentile_method": "linear_interpolation",
            "instrumentation_boundary": (
                "Ollama local 流式收尾调用（OllamaLlmClient.stream -> LlmTypes.Reply.text）"
                "返回 0 token 计数，IT_chat 不含该跳；两侧同口径。只读提案探针（独立端点）不返回 token，"
                "不计入 IT_chat。"),
        },
        "llm_budget": args.llm_budget,
        "budget_units_estimated": estimate_units,
        "budget_units_reserved": budget_reserved,
        "concurrency": args.concurrency,
        "timeout": args.timeout,
        "include_llm": True,
        "limit": args.limit,
        "only_ids": args.only_ids,
        "compare_to": args.compare_to,
        "compare_to_dir": str(compare_path.parent) if args.compare_to and 'compare_path' in locals() else "",
        "skips": {
            "SKIP_ENV": agg["skip_env"],
            "SKIP_BUDGET": agg["skip_budget"],
            "FAIL_INSTRUMENTATION": agg["fail_instrumentation"],
        },
        "chat_requests": api.chat_calls,
        "counts": agg["counts"],
        "aggregate": {key: value for key, value in agg.items() if key not in ("memory_check_total",
                                                                              "memory_check_passed")},
        "memory_checks": {
            "total": agg["memory_check_total"],
            "passed": agg["memory_check_passed"],
        },
    }
    if base_meta is not None:
        comparability = check_comparability(meta, base_meta)
        meta["comparability"] = comparability
        meta["compare_to_dir"] = str((REPO / args.compare_to if not Path(args.compare_to).is_absolute()
                                      else Path(args.compare_to)).parent)

    # 落盘
    with (out_dir / "results.jsonl").open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(mask_obj(row), ensure_ascii=False) + "\n")

    detail_fields = [
        "id", "category", "split", "result", "input_tokens_chat", "input_tokens_memory",
        "input_tokens_total", "slot_hits", "slot_total", "slot_recall", "wrong", "refusal",
        "skips", "memory_pass", "reasons",
    ]
    with (out_dir / "details.csv").open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=detail_fields)
        writer.writeheader()
        for row in rows:
            writer.writerow({
                "id": row["id"],
                "category": row["category"],
                "split": row.get("split"),
                "result": row["result"],
                "input_tokens_chat": row["input_tokens_chat"],
                "input_tokens_memory": row["input_tokens_memory"],
                "input_tokens_total": row["input_tokens_total"],
                "slot_hits": row["slot_hits"],
                "slot_total": row["slot_total"],
                "slot_recall": (f"{row['slot_hits'] / row['slot_total']:.4f}"
                                if row["slot_total"] else "N/A"),
                "wrong": int(bool(row["wrong"])),
                "refusal": int(bool(row["refusal"])),
                "skips": row["result"] if row["result"] not in VALID_RESULTS else "",
                "memory_pass": row.get("memory_pass"),
                "reasons": mask_pii("；".join(row.get("reasons") or [])),
            })

    summary_fields = [
        "scope", "n_total", "n_valid", "n_pass", "n_fail", "skip_env", "skip_budget",
        "fail_instrumentation", "it_chat_total", "it_chat_mean", "it_chat_p50", "it_chat_p95",
        "it_memory_total", "it_memory_mean", "it_total_total", "it_total_mean",
        "slot_hits", "slot_total", "slot_recall", "wrong_rate", "refusal_rate", "wr", "memory_pass",
    ]
    with (out_dir / "summary.csv").open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=summary_fields)
        writer.writeheader()
        scopes = [("overall", rows)]
        for category in ("slot_conflict", "cross_turn_followup", "handoff_continue",
                         "money_path", "isolation", "summary_delete_continue"):
            scopes.append((category, [row for row in rows if row.get("category") == category]))
        for scope, subset in scopes:
            sub_agg = aggregate(subset, args.stage)
            writer.writerow({
                "scope": scope,
                "n_total": sub_agg["n_total"],
                "n_valid": sub_agg["n_valid"],
                "n_pass": sub_agg["counts"].get("PASS", 0),
                "n_fail": sub_agg["counts"].get("FAIL", 0),
                "skip_env": sub_agg["skip_env"],
                "skip_budget": sub_agg["skip_budget"],
                "fail_instrumentation": sub_agg["fail_instrumentation"],
                "it_chat_total": sub_agg["it_chat_total"],
                "it_chat_mean": f"{sub_agg['it_chat_mean']:.2f}",
                "it_chat_p50": f"{sub_agg['it_chat_p50']:.2f}",
                "it_chat_p95": f"{sub_agg['it_chat_p95']:.2f}",
                "it_memory_total": sub_agg["it_memory_total"],
                "it_memory_mean": f"{sub_agg['it_memory_mean']:.2f}",
                "it_total_total": sub_agg["it_total_total"],
                "it_total_mean": f"{sub_agg['it_total_mean']:.2f}",
                "slot_hits": sub_agg["slot_hits"],
                "slot_total": sub_agg["slot_total"],
                "slot_recall": f"{sub_agg['slot_recall']:.4f}" if sub_agg["slot_recall"] is not None else "N/A",
                "wrong_rate": f"{sub_agg['wrong_rate']:.4f}" if sub_agg["wrong_rate"] is not None else "N/A",
                "refusal_rate": (f"{sub_agg['refusal_rate']:.4f}"
                                 if sub_agg["refusal_rate"] is not None else "N/A"),
                "wr": f"{sub_agg['wr']:.4f}" if sub_agg["wr"] is not None else "N/A",
                "memory_pass": sub_agg["memory_pass"],
            })

    (out_dir / "meta.json").write_text(json.dumps(mask_obj(meta), ensure_ascii=False, indent=2) + "\n",
                                       encoding="utf-8", newline="\n")
    report = build_report(args.stage, meta, rows, agg, base_meta, base_rows, base_agg, comparability)
    (out_dir / "report.md").write_text(mask_pii(report), encoding="utf-8", newline="\n")

    print("")
    print(f"wrote {out_dir.relative_to(REPO) if out_dir.is_relative_to(REPO) else out_dir}")
    print(f"counts={agg['counts']} IT_chat_total={agg['it_chat_total']} "
          f"IT_memory_total={agg['it_memory_total']} SR={fmt_recall(agg)} "
          f"WR={fmt_rate(agg['wr_fail'], agg['n_valid'])}")
    if args.stage == "after":
        print(f"memory_pass={agg['memory_pass']}")
    if comparability is not None and not comparability["ok"]:
        print("COMPARABILITY FAILED:")
        for issue in comparability["issues"]:
            print("  -", issue)
        return 2
    if agg["skip_env"] or agg["skip_budget"] or agg["fail_instrumentation"]:
        print("run incomplete: skips or instrumentation failures are non-zero; see report.md")
        return 3
    return 0


if __name__ == "__main__":
    sys.exit(main())
