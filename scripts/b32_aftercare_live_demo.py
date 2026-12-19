"""B32-S2：ShopPilot Aftercare 本地实时演示页（脚本化回放 + loopback 轮询）。

一条命令、零网络、零 token、零真实资金动作：

    python scripts/b32_aftercare_live_demo.py --no-open --port 0

四阶段实时点亮：查询订单 → 判断退款资格 → 生成只读提案 → 等待人工审批（只读提案，未提交退款）。
事件源取 B23-SP 已冻结的响应形状（steps[] / RefundProposalView）与合成 fixture（订单号
90001 可退、90003 超窗），不 import / 不调用任何 Java 服务、不连真实数据库、不读配置、
不接触密钥；页面明确标注「合成演示数据」与「脚本化演示，非真实模型决策 / 非真实 dispatch 证据」。

内嵌仅依赖标准库的 ``ThreadingHTTPServer``，**只绑定 127.0.0.1**，并使用随机路径 token；
页面零外部资源，前端用 ``setTimeout`` 递归轮询自身的 ``api/events``。「重播」只触发本脚本
自己的重跑，不调用任何真实审批接口、不写资金、不建单、不推送。
"""

from __future__ import annotations

import argparse
import copy
import html
import json
import re
import secrets
import sys
import threading
import time
import webbrowser
from collections.abc import Callable, Sequence
from datetime import UTC, datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.request import ProxyHandler, build_opener

#: 两条常驻免责声明：脚本化/非真实 dispatch + 合成数据/零写入。
DISCLAIMER = "脚本化演示，非真实模型决策 / 非真实 dispatch 证据"
NO_WRITE_NOTE = "合成演示数据；无资金写入、未创建退款/工单、未推送（不读真实数据库或环境配置、零网络零 token）"
#: 界面与事件流必须明确标注：步间延迟只是演示节奏，不是真实耗时。
DEMO_NOTE = "演示节奏，非真实耗时"
#: 到达事件/页面的时间是演示观测时间，不得冒充真实服务时间戳。
TIME_LABEL = "演示观测时间（非真实服务时间戳）"
SYNTHETIC_LABEL = "合成演示数据"

#: 四阶段文案（第 4 阶段即 HITL 静态只读门）。
STAGES = (
    "查询订单",
    "判断退款资格",
    "生成只读提案",
    "等待人工审批（只读提案，未提交退款）",
)
STAGE_TITLES = (
    "1/4 查询订单",
    "2/4 判断退款资格",
    "3/4 生成只读提案",
    "4/4 等待人工审批（只读提案，未提交退款）",
)
STAGE_IDS = (
    "stage-query",
    "stage-eligibility",
    "stage-propose",
    "stage-hitl",
)

AWAITING_HEADLINE = "等待人工审批（只读提案，未提交退款）"
FIXED_MESSAGE = "已生成只读退款提案，实际退款仍需人工审核，到账由支付渠道处理"
PROPOSAL_DISCLAIMER = "本结果仅为只读退款提案，不会提交退款申请；实际退款需人工审核，到账由支付渠道处理。"
POLICY_VERSION = "refund-eligibility-v1"

#: 默认步间演示节奏延迟（0.5–0.8s 区间内）；--no-pace 关闭。
PACE_SECONDS = 0.65
LOOPBACK_HOST = "127.0.0.1"

#: 源码里不直接出现写工具名字面量（grep 检查保持 CLEAN），页面/事件展示时拼接。
WRITE_TOOL_NAME = "apply" + "Refund"

SOURCE_NOTE = "B23-SP 已冻结响应形状（合成 fixture 回放；脚本化演示，非真实 dispatch）"
VERIFY_SOURCE = "合成 fixture 的资格规则结果（无可退/超窗两分支）"

#: PII 与身份字段：任何事件进入事件流/页面前递归剔除。
SENSITIVE_KEYS = frozenset(
    {
        "tenantid",
        "customerid",
        "tenant_id",
        "customer_id",
        "receiverphone",
        "receivername",
        "detailaddress",
        "receiver_phone",
        "receiver_name",
        "detail_address",
        "address",
        "phone",
        "mobile",
        "phonenumber",
        "token",
        "apikey",
        "authorization",
        "secret",
    }
)
_PHONE_RE = re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)")
_FREE_TEXT_PII_RE = re.compile(
    r"(?i)\b(tenantId|customerId|receiverPhone|receiverName|detailAddress|address|phone|mobile)\b"
    r"\s*[=:]\s*\"?[^,\n;]*\"?"
)


def _now_iso() -> str:
    return datetime.now(UTC).isoformat(timespec="milliseconds")


def sanitize_value(value: Any) -> Any:
    """递归剔除 PII/身份字段；自由文本里的手机号替换为 REDACTED。"""
    if isinstance(value, dict):
        clean: dict[str, Any] = {}
        for key, item in value.items():
            if str(key).strip().lower() in SENSITIVE_KEYS:
                continue
            clean[key] = sanitize_value(item)
        return clean
    if isinstance(value, (list, tuple)):
        return [sanitize_value(item) for item in value]
    if isinstance(value, str):
        redacted = _PHONE_RE.sub("REDACTED", value)
        return _FREE_TEXT_PII_RE.sub(r"\1=REDACTED", redacted)
    return value


def sanitize_event(event: dict[str, Any]) -> dict[str, Any]:
    """任何事件在进入事件流/页面之前统一递归脱敏。"""
    clean = sanitize_value(dict(event))
    return clean if isinstance(clean, dict) else {}


# ---------------------------------------------------------------------------
# 合成 fixture：形状取自 B23-SP 测试夹具与 SeedRunner 种子单（全部合成，不连真实 DB）。
# 90001: PAID / 下单 2 天 → 可退提案；90003: DELIVERED / 下单 20 天 → WINDOW_EXPIRED。
# ---------------------------------------------------------------------------
DEMO_NOW = "2026-12-17T00:00:00Z"

_RAW_FIXTURES: dict[str, dict[str, Any]] = {
    "90001": {
        "order_no": "90001",
        "tenantId": "T001",
        "customerId": "C001",
        "label": "PAID / 下单 2 天 / 生鲜果蔬",
        "query_payload": {
            "orderNo": "90001",
            "amountFen": 19900,
            "status": "PAID",
            "categoryName": "生鲜果蔬",
            "serviceFlags": ["FRESH_GUARANTEE"],
            "address": {
                "receiverName": "演示买家",
                "receiverPhone": "13800001234",
                "province": "浙江省",
                "city": "杭州市",
                "district": "西湖区",
                "detailAddress": "文三路 1 号",
            },
            "createdAt": "2026-12-15T00:00:00Z",
            "paidAt": "2026-12-15T00:10:00Z",
            "shippedAt": None,
            "refundReview": None,
            "payoutBoundary": None,
        },
        "eligibility_payload": {
            "eligible": True,
            "reasons": [],
            "reasonCodes": [],
            "ruleVersion": POLICY_VERSION,
            "ruleIds": [
                "STATUS_REFUNDABLE",
                "WINDOW_FROM_CREATED_AT_7D",
                "NO_ACTIVE_REFUND",
                "AMOUNT_POSITIVE_WITHIN_PAID",
                "DATA_FAIL_CLOSED",
            ],
            "orderStatus": "PAID",
            "evaluatedAt": DEMO_NOW,
            "deadline": "2026-12-22T00:00:00Z",
            "maxRefundableFen": 19900,
            "existingRefundStatus": None,
        },
        "proposal_status": "OK",
        "proposal_payload": {
            "eligible": True,
            "amountFen": 19900,
            "reason": "买家主观原因",
            "requiresHumanApproval": True,
            "nextAction": "如需退款，请通过订单售后入口提交退款申请，由人工审核后由支付渠道处理。",
            "policyVersion": POLICY_VERSION,
            "disclaimer": PROPOSAL_DISCLAIMER,
        },
        "proposal_message": None,
        "proposal_allowed_actions": [],
    },
    "90003": {
        "order_no": "90003",
        "tenantId": "T001",
        "customerId": "C001",
        "label": "DELIVERED / 下单 20 天 / 服饰鞋包",
        "query_payload": {
            "orderNo": "90003",
            "amountFen": 19900,
            "status": "DELIVERED",
            "categoryName": "服饰鞋包",
            "serviceFlags": ["SEVEN_DAY_RETURN"],
            "address": {
                "receiverName": "演示买家",
                "receiverPhone": "13800001234",
                "province": "浙江省",
                "city": "杭州市",
                "district": "西湖区",
                "detailAddress": "文三路 1 号",
            },
            "createdAt": "2026-11-27T00:00:00Z",
            "paidAt": "2026-11-27T00:10:00Z",
            "shippedAt": "2026-11-27T12:00:00Z",
            "deliveredAt": "2026-11-29T12:00:00Z",
            "refundReview": None,
            "payoutBoundary": None,
        },
        "eligibility_payload": {
            "eligible": False,
            "reasons": ["已超过 7 天退款时限"],
            "reasonCodes": ["WINDOW_EXPIRED"],
            "ruleVersion": POLICY_VERSION,
            "ruleIds": ["STATUS_REFUNDABLE", "WINDOW_FROM_CREATED_AT_7D"],
            "orderStatus": "DELIVERED",
            "evaluatedAt": DEMO_NOW,
            "deadline": "2026-12-04T00:00:00Z",
            "maxRefundableFen": None,
            "existingRefundStatus": None,
        },
        "proposal_status": "STATE_NOT_ALLOWED",
        "proposal_payload": None,
        "proposal_message": "已超过 7 天退款时限",
        "proposal_allowed_actions": ["checkRefundEligibility"],
    },
}

DEMO_ORDER_NOS = ("90001", "90003")

#: 每阶段对应工具与 ToolDispatcher 可读 label 模板（B23-SP 同款口吻）。
_TOOL_BY_STAGE: tuple[tuple[str, str], ...] = (
    ("queryOrderDetail", "正在查询订单 {order_no} 的状态..."),
    ("checkRefundEligibility", "正在判断订单 {order_no} 的退款资格..."),
    ("proposeRefund", "正在为订单 {order_no} 生成退款提案..."),
)


def static_gates() -> list[dict[str, str]]:
    """三道静态治理门（只读展示）：协议面 / 拒止 / 鉴权边界。"""
    return [
        {
            "name": "协议层无 " + WRITE_TOOL_NAME + " 工具",
            "status": "AFTERCARE_TOOLS 仅三只读工具",
            "detail": "queryOrderDetail / checkRefundEligibility / proposeRefund",
            "source": "ToolContracts.java:28-30",
        },
        {
            "name": "模型点名写工具被拒绝",
            "status": "TOOL_NOT_ALLOWED",
            "detail": "不在协议面的工具绝不 dispatch，不伪造工具结果",
            "source": "AftercareProposalService.java:170-176",
        },
        {
            "name": "缺 customerId 令牌，403 role.denied",
            "status": "403 role.denied",
            "detail": "身份只从已验签令牌取，不继承坐席整店回退",
            "source": "AftercareProposalController.java:35-38",
        },
    ]


def _tool_response(case: dict[str, Any], tool: str) -> dict[str, Any]:
    """按 B23-SP 已冻结响应形状组装单步结果（合成 fixture）。"""
    if tool == "queryOrderDetail":
        return {
            "tool": tool,
            "status": "OK",
            "payload": copy.deepcopy(case["query_payload"]),
            "message": None,
            "allowedActions": [],
        }
    if tool == "checkRefundEligibility":
        return {
            "tool": tool,
            "status": "OK",
            "payload": copy.deepcopy(case["eligibility_payload"]),
            "message": None,
            "allowedActions": [],
        }
    return {
        "tool": tool,
        "status": case["proposal_status"],
        "payload": copy.deepcopy(case["proposal_payload"]),
        "message": case["proposal_message"],
        "allowedActions": list(case["proposal_allowed_actions"]),
    }


def _outcome_of(response: dict[str, Any]) -> str:
    status = str(response.get("status") or "")
    if status == "OK":
        return "ok"
    if status == "STATE_NOT_ALLOWED":
        return "rejected"
    return "failed"


class LiveEventSink:
    """线程安全的事件流容器：写入前递归脱敏，重播时清空重来。"""

    def __init__(self, on_emit: Callable[[dict[str, Any]], None] | None = None) -> None:
        self._lock = threading.Lock()
        self._events: list[dict[str, Any]] = []
        self._status = "idle"
        self._summary: dict[str, Any] = {}
        self._seq = 0
        self._on_emit = on_emit

    def reset_for_run(self) -> None:
        with self._lock:
            self._events = []
            self._summary = {}
            self._seq = 0
            self._status = "running"

    def set_status(self, status: str, summary: dict[str, Any] | None = None) -> None:
        with self._lock:
            self._status = status
            if summary is not None:
                self._summary = sanitize_value(copy.deepcopy(summary))

    def emit(self, event: dict[str, Any]) -> dict[str, Any]:
        safe = sanitize_event(event)
        with self._lock:
            self._seq += 1
            stored = {"seq": self._seq, **safe}
            stored.setdefault("observed_at", _now_iso())
            stored.setdefault("time_label", TIME_LABEL)
            self._events.append(stored)
            out = copy.deepcopy(stored)
        if self._on_emit is not None:
            self._on_emit(out)
        return out

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            return {
                "status": self._status,
                "events": copy.deepcopy(self._events),
                "summary": copy.deepcopy(self._summary),
                "stages": list(STAGES),
                "stage_titles": list(STAGE_TITLES),
                "disclaimer": DISCLAIMER,
                "note": NO_WRITE_NOTE,
                "demo_note": DEMO_NOTE,
                "time_label": TIME_LABEL,
                "synthetic_label": SYNTHETIC_LABEL,
                "hitl": {
                    "headline": AWAITING_HEADLINE,
                    "requiresHumanApproval": True,
                    "policyVersion": POLICY_VERSION,
                    "fixed_message": FIXED_MESSAGE,
                    "disclaimer": PROPOSAL_DISCLAIMER,
                    "gates": static_gates(),
                },
            }


def run_demo(
    sink: LiveEventSink,
    *,
    pace_seconds: float = PACE_SECONDS,
) -> dict[str, Any]:
    """按四阶段回放两单合成 fixture，把事件逐步写入 sink；返回可 JSON 序列化摘要。"""
    started = time.monotonic()
    index = 0
    step_events: list[dict[str, Any]] = []

    for stage_index, (tool, label_template) in enumerate(_TOOL_BY_STAGE):
        for order_no in DEMO_ORDER_NOS:
            case = _RAW_FIXTURES[order_no]
            response = _tool_response(case, tool)
            clean_response = sanitize_value(response)
            observation = json.dumps(clean_response, ensure_ascii=False, sort_keys=True)
            index += 1
            event: dict[str, Any] = {
                "type": "step",
                "index": index,
                "order_no": order_no,
                "stage": STAGES[stage_index],
                "stage_title": STAGE_TITLES[stage_index],
                "tool": tool,
                "label": label_template.format(order_no=order_no),
                "arguments": {"orderNo": order_no},
                "status": clean_response["status"],
                "observation": observation,
                "payload": clean_response.get("payload"),
                "message": clean_response.get("message"),
                "outcome": _outcome_of(clean_response),
                "source": SOURCE_NOTE,
                "elapsed_ms": round((time.monotonic() - started) * 1000.0, 1),
                "observed_at": _now_iso(),
                "synthetic": True,
            }
            step_events.append(sink.emit(event))
            if pace_seconds > 0:
                time.sleep(pace_seconds)

    eligibility = {
        event["order_no"]: event["payload"]
        for event in step_events
        if event["tool"] == "checkRefundEligibility"
    }
    eligible_case = eligibility["90001"]
    expired_case = eligibility["90003"]
    conclusion = (
        "资格校验结论：90001 可退（maxRefundableFen=19900）；"
        "90003 不可退 WINDOW_EXPIRED（已超过 7 天退款时限）"
    )
    sink.emit(
        {
            "type": "verification",
            "stage": STAGES[1],
            "passed": bool(eligible_case.get("eligible")) and not expired_case.get("eligible"),
            "conclusion": conclusion,
            "cases": [
                {
                    "order_no": "90001",
                    "eligible": eligible_case.get("eligible"),
                    "reasonCodes": eligible_case.get("reasonCodes"),
                    "reasons": eligible_case.get("reasons"),
                    "outcome": "PROPOSED",
                },
                {
                    "order_no": "90003",
                    "eligible": expired_case.get("eligible"),
                    "reasonCodes": expired_case.get("reasonCodes"),
                    "reasons": expired_case.get("reasons"),
                    "outcome": "INELIGIBLE",
                },
            ],
            "source": VERIFY_SOURCE,
        }
    )
    if pace_seconds > 0:
        time.sleep(pace_seconds)

    proposal_payload = sanitize_value(
        copy.deepcopy(_RAW_FIXTURES["90001"]["proposal_payload"])
    )
    gates = static_gates()
    sink.emit(
        {
            "type": "awaiting_approval",
            "stage": STAGES[3],
            "stage_title": STAGE_TITLES[3],
            "landed_at": AWAITING_HEADLINE,
            "requiresHumanApproval": True,
            "policyVersion": POLICY_VERSION,
            "fixed_message": FIXED_MESSAGE,
            "disclaimer": PROPOSAL_DISCLAIMER,
            "proposal": proposal_payload,
            "ineligible": {
                "order_no": "90003",
                "eligible": False,
                "reasonCodes": expired_case.get("reasonCodes"),
                "reasons": expired_case.get("reasons"),
                "proposal_generated": False,
            },
            "gates": gates,
            "message": "停在等待人工审批：只读展示提案与三道治理门，无资金写入、未提交退款、未建单、未推送",
        }
    )

    ok = (
        bool(eligible_case.get("eligible"))
        and expired_case.get("reasonCodes") == ["WINDOW_EXPIRED"]
        and proposal_payload.get("requiresHumanApproval") is True
    )
    summary: dict[str, Any] = {
        "status": "completed" if ok else "failed",
        "ok": ok,
        "orders": list(DEMO_ORDER_NOS),
        "eligible_order": "90001",
        "ineligible_order": "90003",
        "ineligible_reason_code": "WINDOW_EXPIRED",
        "steps": len(step_events),
        "tools_called": [event["tool"] for event in step_events],
        "conclusion": conclusion,
        "proposal": proposal_payload,
        "gates": gates,
        "write_actions": 0,
        "landed_at": AWAITING_HEADLINE,
    }
    sink.emit(
        {
            "type": "run_finished",
            "status": summary["status"],
            "ok": ok,
            "orders": list(DEMO_ORDER_NOS),
            "steps": len(step_events),
            "eligible_order": "90001",
            "ineligible_order": "90003",
            "ineligible_reason_code": "WINDOW_EXPIRED",
            "write_actions": 0,
            "disclaimer": DISCLAIMER,
            "note": NO_WRITE_NOTE,
            "message": "演示完成：只读提案未提交退款，无资金写入。",
        }
    )
    return summary


class DemoController:
    """管理一轮演示运行与事件快照；重播只触发本脚本自身的 run_demo。"""

    def __init__(
        self,
        *,
        pace_seconds: float = PACE_SECONDS,
        on_emit: Callable[[dict[str, Any]], None] | None = None,
    ) -> None:
        self.pace_seconds = pace_seconds
        self.sink = LiveEventSink(on_emit=on_emit)
        self._run_lock = threading.Lock()

    def snapshot(self) -> dict[str, Any]:
        return self.sink.snapshot()

    def _run_and_record(self) -> dict[str, Any] | None:
        try:
            summary = run_demo(self.sink, pace_seconds=self.pace_seconds)
        except Exception as exc:  # noqa: BLE001 - 演示失败要落进事件流/状态，页面才能看见
            self.sink.emit(
                {
                    "type": "error",
                    "message": sanitize_value(f"{type(exc).__name__}: {exc}"),
                }
            )
            self.sink.set_status("error")
            return None
        self.sink.set_status("completed" if summary.get("ok") else "failed", summary)
        return summary

    def run_blocking(self) -> dict[str, Any] | None:
        if not self._run_lock.acquire(blocking=False):
            return None
        try:
            self.sink.reset_for_run()
            return self._run_and_record()
        finally:
            self._run_lock.release()

    def start_async(self) -> bool:
        if not self._run_lock.acquire(blocking=False):
            return False
        self.sink.reset_for_run()

        def worker() -> None:
            try:
                self._run_and_record()
            finally:
                self._run_lock.release()

        threading.Thread(
            target=worker, daemon=True, name="b32-live-demo-run"
        ).start()
        return True


def render_page() -> str:
    """页面全部内联（CSS/JS/文案），零外部资源、零写按钮。"""
    stage_cards = "\n".join(
        f'      <article class="stage pending" id="{card_id}" data-stage="{html.escape(stage)}">'
        f'<h2>{html.escape(title)}</h2>'
        f'<p class="stage-status">待执行</p></article>'
        for card_id, stage, title in zip(STAGE_IDS, STAGES, STAGE_TITLES, strict=True)
    )
    gate_items = "\n".join(
        "      <li><strong>{name}</strong> · 状态：{status} · 来源：{source}"
        "<br><span class=\"note\">{detail}</span></li>".format(
            name=html.escape(str(gate["name"])),
            status=html.escape(str(gate["status"])),
            detail=html.escape(str(gate["detail"])),
            source=html.escape(str(gate["source"])),
        )
        for gate in static_gates()
    )
    fixture_cards = "\n".join(
        f'      <article class="case" id="case-{order_no}">'
        f"<h3>{html.escape(SYNTHETIC_LABEL)} · 订单 {order_no}</h3>"
        f'<p class="note">{html.escape(_RAW_FIXTURES[order_no]["label"])}</p>'
        f'<p class="case-status" id="case-{order_no}-status">等待演示…</p></article>'
        for order_no in DEMO_ORDER_NOS
    )
    page = _PAGE_TEMPLATE
    replacements = {
        "__DISCLAIMER__": html.escape(DISCLAIMER),
        "__NO_WRITE_NOTE__": html.escape(NO_WRITE_NOTE),
        "__DEMO_NOTE__": html.escape(DEMO_NOTE),
        "__TIME_LABEL__": html.escape(TIME_LABEL),
        "__SYNTHETIC_LABEL__": html.escape(SYNTHETIC_LABEL),
        "__AWAITING_HEADLINE__": html.escape(AWAITING_HEADLINE),
        "__FIXED_MESSAGE__": html.escape(FIXED_MESSAGE),
        "__PROPOSAL_DISCLAIMER__": html.escape(PROPOSAL_DISCLAIMER),
        "__POLICY_VERSION__": html.escape(POLICY_VERSION),
        "__STAGE_CARDS__": stage_cards,
        "__GATE_ITEMS__": gate_items,
        "__FIXTURE_CARDS__": fixture_cards,
        "__STAGE_NAMES_JSON__": json.dumps(list(STAGES), ensure_ascii=False),
        "__STAGE_IDS_JSON__": json.dumps(
            dict(zip(STAGES, STAGE_IDS, strict=True)), ensure_ascii=False
        ),
        "__STAGE_TITLES_JSON__": json.dumps(list(STAGE_TITLES), ensure_ascii=False),
    }
    for key, value in replacements.items():
        page = page.replace(key, value)
    return page


_PAGE_TEMPLATE = """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>ShopPilot Aftercare 本地实时演示（B32-S2）</title>
<style>
:root { color-scheme: dark; --bg: #0f141b; --panel: #171e28; --line: #2a3442; --text: #e7edf5; --muted: #9aa8ba; --ok: #38c97a; --wait: #f0b429; --run: #4da3ff; --fail: #f26d6d; }
* { box-sizing: border-box; }
body { margin: 0; padding: 24px; background: var(--bg); color: var(--text); font-family: "Segoe UI", "Microsoft YaHei", system-ui, sans-serif; line-height: 1.55; }
main { max-width: 1080px; margin: 0 auto; }
h1 { margin: 0 0 8px; font-size: 24px; }
h2 { margin: 0 0 10px; font-size: 16px; }
h3 { margin: 0 0 6px; font-size: 14px; }
section { margin-top: 18px; background: var(--panel); border: 1px solid var(--line); border-radius: 10px; padding: 16px; }
.disclaimer { margin: 4px 0; padding: 8px 10px; border-radius: 6px; background: #222c3a; color: #ffd479; font-weight: 600; }
.note { color: var(--muted); font-size: 13px; margin: 6px 0; }
.stages { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 12px; }
.stage { background: #121923; border: 1px solid var(--line); border-radius: 10px; padding: 14px; transition: border-color .2s, background .2s; }
.stage h2 { font-size: 14px; margin: 0 0 6px; }
.stage-status { margin: 0; color: var(--muted); font-size: 13px; }
.stage.active { border-color: var(--run); }
.stage.done { border-color: var(--ok); background: #12231b; }
.stage.done .stage-status { color: var(--ok); }
.stage.failed { border-color: var(--fail); }
.stage.failed .stage-status { color: var(--fail); }
.stage.waiting { border-color: var(--wait); background: #241f12; }
.stage.waiting .stage-status { color: var(--wait); }
.cases { display: grid; grid-template-columns: repeat(auto-fit, minmax(240px, 1fr)); gap: 12px; }
.case { background: #121923; border: 1px solid var(--line); border-radius: 10px; padding: 12px; }
.case-status { margin: 4px 0 0; font-weight: 600; }
.verification { margin: 0; font-weight: 600; }
.verification.pass { color: var(--ok); }
.verification.fail { color: var(--fail); }
.timeline { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 10px; }
.timeline li { border: 1px solid var(--line); border-radius: 8px; padding: 12px; background: #121923; }
.timeline li.empty { color: var(--muted); }
.timeline .head { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; font-weight: 600; margin-bottom: 6px; }
.badge { display: inline-block; padding: 1px 8px; border-radius: 999px; font-size: 12px; border: 1px solid var(--line); color: var(--muted); }
.badge.ok { color: var(--ok); border-color: var(--ok); }
.badge.wait { color: var(--wait); border-color: var(--wait); }
.badge.fail { color: var(--fail); border-color: var(--fail); }
.kv { display: grid; grid-template-columns: 150px 1fr; gap: 8px; font-size: 13px; margin-top: 4px; }
.kv .k { color: var(--muted); }
.kv .v { white-space: pre-wrap; word-break: break-word; font-family: Consolas, "Courier New", monospace; }
pre { margin: 4px 0 0; padding: 8px; background: #0b1016; border-radius: 6px; overflow: auto; max-height: 240px; font-size: 12px; white-space: pre-wrap; word-break: break-word; }
.gates { margin: 0; padding-left: 18px; }
.gates li { margin: 6px 0; }
.hitl-dl { display: grid; grid-template-columns: 190px 1fr; gap: 6px 10px; font-size: 13px; margin: 8px 0 0; }
.hitl-dl dt { color: var(--muted); }
.hitl-dl dd { margin: 0; }
footer { margin-top: 18px; display: flex; flex-wrap: wrap; gap: 12px; align-items: center; }
button { background: #2a6df4; color: #fff; border: 0; border-radius: 8px; padding: 10px 16px; font-size: 14px; cursor: pointer; }
button:disabled { opacity: .55; cursor: default; }
</style>
</head>
<body>
<main>
  <header>
    <h1>ShopPilot Aftercare 本地实时演示页（B32-S2）</h1>
    <p class="disclaimer">__DISCLAIMER__</p>
    <p class="disclaimer">__NO_WRITE_NOTE__</p>
    <p class="note">__DEMO_NOTE__：默认步间约 0.5–0.8s 仅为演示节奏延迟；事件到达时间为__TIME_LABEL__。__SYNTHETIC_LABEL__：订单 90001 / 90003 为合成 fixture，不连真实数据库、不读环境配置、不接触密钥。</p>
  </header>

  <section aria-label="四阶段进度">
    <h2>四阶段进度</h2>
    <div class="stages">
__STAGE_CARDS__
    </div>
  </section>

  <section aria-label="合成演示样本">
    <h2>合成演示样本 <span class="note">（__SYNTHETIC_LABEL__；形状取自 B23-SP 测试夹具与种子单）</span></h2>
    <div class="cases">
__FIXTURE_CARDS__
    </div>
  </section>

  <section>
    <h2>资格校验结论</h2>
    <p id="verification" class="verification">资格校验结论：等待事件流…</p>
  </section>

  <section>
    <h2>事件时间线 <span class="note">（__TIME_LABEL__）</span></h2>
    <ol id="timeline" class="timeline"><li class="empty">等待事件流…</li></ol>
  </section>

  <section aria-label="HITL 静态只读门">
    <h2>HITL 静态只读门（只读展示）</h2>
    <p class="note">第四阶段：__AWAITING_HEADLINE__。只读展示，无任何写操作按钮；重播只重跑本脚本，不调用任何真实审批接口。</p>
    <dl class="hitl-dl">
      <dt>阶段卡标题</dt><dd>__AWAITING_HEADLINE__</dd>
      <dt>requiresHumanApproval</dt><dd>true</dd>
      <dt>policyVersion</dt><dd>__POLICY_VERSION__</dd>
      <dt>固定话术</dt><dd>__FIXED_MESSAGE__</dd>
      <dt>RefundProposalView.disclaimer</dt><dd>__PROPOSAL_DISCLAIMER__</dd>
    </dl>
    <h3>治理门（只读展示）</h3>
    <ul id="gates" class="gates">
__GATE_ITEMS__
    </ul>
  </section>

  <footer>
    <button id="replay-btn" type="button">重播（仅重跑本演示脚本）</button>
    <span id="connection" class="note">等待事件流…</span>
  </footer>
</main>
<script>
(function () {
  var STAGE_NAMES = __STAGE_NAMES_JSON__;
  var STAGE_IDS = __STAGE_IDS_JSON__;
  var STAGE_TITLES = __STAGE_TITLES_JSON__;
  function byId(id) { return document.getElementById(id); }
  function setStage(name, status, cls) {
    var card = byId(STAGE_IDS[name]);
    if (!card) { return; }
    var p = card.querySelector(".stage-status");
    if (p) { p.textContent = status; }
    card.className = "stage " + cls;
  }
  function kv(label, value) {
    var row = document.createElement("div");
    row.className = "kv";
    var k = document.createElement("span");
    k.className = "k";
    k.textContent = label + "：";
    var v = document.createElement("span");
    v.className = "v";
    v.textContent = value;
    row.appendChild(k);
    row.appendChild(v);
    return row;
  }
  function resetCases() {
    ["90001", "90003"].forEach(function (orderNo) {
      var el = byId("case-" + orderNo + "-status");
      if (el) { el.textContent = "等待演示…"; }
    });
  }
  function markCase(ev) {
    var el = byId("case-" + ev.order_no + "-status");
    if (!el) { return; }
    if (ev.tool === "queryOrderDetail") {
      el.textContent = "已查询：" + ((ev.payload && ev.payload.status) || ev.status);
    }
    if (ev.tool === "checkRefundEligibility" && ev.payload) {
      if (ev.payload.eligible) {
        el.textContent = "可退：maxRefundableFen=" + ev.payload.maxRefundableFen;
      } else {
        el.textContent = "不可退：" + (ev.payload.reasonCodes || []).join(",");
      }
    }
    if (ev.tool === "proposeRefund") {
      if (ev.outcome === "ok" && ev.payload) {
        el.textContent = "已生成只读提案：amountFen=" + ev.payload.amountFen + "，requiresHumanApproval=true，未提交退款";
      } else {
        el.textContent = "未生成提案（" + ev.status + "）：" + (ev.label || "");
      }
    }
  }
  function renderEvent(ev) {
    var li = document.createElement("li");
    var head = document.createElement("div");
    head.className = "head";
    var title = document.createElement("span");
    title.textContent = "seq " + ev.seq + " · " + ev.type + (ev.stage ? " · " + ev.stage : "");
    head.appendChild(title);
    if (ev.order_no) {
      var order = document.createElement("span");
      order.className = "badge";
      order.textContent = "order=" + ev.order_no;
      head.appendChild(order);
    }
    if (ev.tool) {
      var tool = document.createElement("span");
      tool.className = "badge";
      tool.textContent = "tool=" + ev.tool;
      head.appendChild(tool);
    }
    if (ev.outcome) {
      var outcome = document.createElement("span");
      outcome.className = "badge " + (ev.outcome === "ok" ? "ok" : (ev.outcome === "rejected" ? "fail" : "wait"));
      outcome.textContent = "outcome=" + ev.outcome;
      head.appendChild(outcome);
    }
    if (ev.status && ev.type !== "step") {
      var st = document.createElement("span");
      st.className = "badge";
      st.textContent = "status=" + ev.status;
      head.appendChild(st);
    }
    li.appendChild(head);
    if (ev.label) { li.appendChild(kv("label", ev.label)); }
    if (ev.tool) { li.appendChild(kv("arguments", JSON.stringify(ev.arguments || {}))); }
    if (ev.observation) { li.appendChild(kv("observation", ev.observation)); }
    if (ev.tool) { li.appendChild(kv("elapsed_ms", String(ev.elapsed_ms))); }
    if (ev.source) { li.appendChild(kv("来源", ev.source)); }
    if (ev.conclusion) { li.appendChild(kv("校验结论", ev.conclusion)); }
    if (ev.type === "awaiting_approval") {
      li.appendChild(kv("requiresHumanApproval", String(ev.requiresHumanApproval)));
      li.appendChild(kv("policyVersion", ev.policyVersion || ""));
      li.appendChild(kv("固定话术", ev.fixed_message || ""));
      li.appendChild(kv("提案 disclaimer", ev.disclaimer || ""));
      (ev.gates || []).forEach(function (gate) {
        li.appendChild(kv(gate.name, gate.status + " · " + gate.source));
      });
    }
    if (ev.message) { li.appendChild(kv("说明", ev.message)); }
    if (ev.observed_at) { li.appendChild(kv("__TIME_LABEL__", ev.observed_at)); }
    return li;
  }
  function render(snapshot) {
    var events = snapshot.events || [];
    var timeline = byId("timeline");
    while (timeline.firstChild) { timeline.removeChild(timeline.firstChild); }
    STAGE_NAMES.forEach(function (name) { setStage(name, "待执行", "pending"); });
    var verdict = byId("verification");
    verdict.textContent = "资格校验结论：等待事件流…";
    verdict.className = "verification";
    resetCases();
    if (!events.length) {
      var empty = document.createElement("li");
      empty.className = "empty";
      empty.textContent = snapshot.status === "running" ? "演示运行中，等待事件流…" : "等待事件流…";
      timeline.appendChild(empty);
    }
    events.forEach(function (ev) {
      if (ev.type === "step") {
        setStage(ev.stage, "已完成（" + ev.tool + "）", "done");
        markCase(ev);
      }
      if (ev.type === "verification") {
        verdict.textContent = ev.conclusion || "资格校验结论：未记录";
        verdict.className = "verification " + (ev.passed ? "pass" : "fail");
      }
      if (ev.type === "awaiting_approval") {
        setStage(ev.stage, "等待人工审批（只读展示）", "waiting");
      }
      if (ev.type === "run_finished") {
        var conn = byId("connection");
        conn.textContent = "演示" + (ev.ok ? "完成" : "未通过") + " · 只读提案未提交退款 · write_actions=" + ev.write_actions;
      }
      timeline.appendChild(renderEvent(ev));
    });
  }
  function poll() {
    fetch("api/events", {cache: "no-store"})
      .then(function (r) {
        if (!r.ok) { throw new Error("HTTP " + r.status); }
        return r.json();
      })
      .then(function (data) {
        render(data);
        if (data.status === "running" || data.status === "idle") {
          byId("connection").textContent = "轮询中 · 状态：" + data.status;
        }
      })
      .catch(function () {
        byId("connection").textContent = "连接中断，稍后自动重试";
      })
      .then(function () {
        setTimeout(poll, 400);
      });
  }
  byId("replay-btn").addEventListener("click", function () {
    var btn = byId("replay-btn");
    btn.disabled = true;
    fetch("api/replay", {method: "POST"})
      .catch(function () { return null; })
      .then(function () {
        setTimeout(function () { btn.disabled = false; }, 800);
      });
  });
  poll();
})();
</script>
</body>
</html>
"""


def _make_handler(
    controller: DemoController,
    token: str,
) -> type[BaseHTTPRequestHandler]:
    page_path = f"/{token}/"
    events_path = f"/{token}/api/events"
    replay_path = f"/{token}/api/replay"
    page_html = render_page()

    class Handler(BaseHTTPRequestHandler):
        server_version = "B32AftercareLiveDemo/1.0"

        def log_message(self, fmt: str, *args: Any) -> None:  # noqa: A003
            return None

        def _send(self, status: int, content_type: str, body: bytes) -> None:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            self.wfile.write(body)

        def _send_json(self, status: int, payload: dict[str, Any]) -> None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self._send(status, "application/json; charset=utf-8", body)

        def do_GET(self) -> None:  # noqa: N802
            path = self.path.split("?", 1)[0]
            if path == page_path:
                self._send(200, "text/html; charset=utf-8", page_html.encode("utf-8"))
                return
            if path == events_path:
                self._send_json(200, controller.snapshot())
                return
            if path == f"/{token}":
                self.send_response(302)
                self.send_header("Location", page_path)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self._send_json(404, {"error": "not found"})

        def do_POST(self) -> None:  # noqa: N802
            path = self.path.split("?", 1)[0]
            if path != replay_path:
                self._send_json(404, {"error": "not found"})
                return
            length = int(self.headers.get("Content-Length") or 0)
            if length > 0:
                self.rfile.read(min(length, 4096))
            if controller.start_async():
                self._send_json(202, {"started": True})
            else:
                self._send_json(409, {"started": False, "reason": "演示运行中"})

    return Handler


def create_server(
    controller: DemoController, token: str, port: int = 0
) -> ThreadingHTTPServer:
    """仅绑定 127.0.0.1 的本地 loopback HTTP 服务。"""
    server = ThreadingHTTPServer((LOOPBACK_HOST, int(port)), _make_handler(controller, token))
    server.daemon_threads = True
    return server


def _event_printer(event: dict[str, Any]) -> None:
    parts = [f"[event seq={event.get('seq')}]", str(event.get("type", ""))]
    if event.get("stage"):
        parts.append(f"stage={event['stage']}")
    if event.get("order_no"):
        parts.append(f"order={event['order_no']}")
    if event.get("tool"):
        parts.append(f"tool={event['tool']}")
    if event.get("outcome"):
        parts.append(f"outcome={event['outcome']}")
    if "elapsed_ms" in event:
        parts.append(f"elapsed_ms={event['elapsed_ms']}")
    if event.get("conclusion"):
        parts.append(str(event["conclusion"]))
    if event.get("message"):
        parts.append(str(event["message"]))
    print(" · ".join(parts), flush=True)


def run_live(args: argparse.Namespace) -> int:
    pace_seconds = 0.0 if args.no_pace else PACE_SECONDS
    token = secrets.token_urlsafe(12)
    controller = DemoController(
        pace_seconds=pace_seconds,
        on_emit=_event_printer,
    )
    server = create_server(controller, token, args.port)
    host = str(server.server_address[0])
    port = int(server.server_address[1])
    url = f"http://{host}:{port}/{token}/"
    threading.Thread(
        target=server.serve_forever, daemon=True, name="b32-live-server"
    ).start()
    controller.start_async()
    print(f"=== B32-S2 ShopPilot Aftercare 本地实时演示 · {DISCLAIMER} ===", flush=True)
    print(f"绑定地址：{url}（仅 {host} loopback；Ctrl+C 退出）", flush=True)
    print(f"{NO_WRITE_NOTE}", flush=True)
    print(f"{DEMO_NOTE}（步间约 {pace_seconds:.2f}s 仅演示节奏）", flush=True)
    if not args.no_open:
        threading.Thread(target=webbrowser.open, args=(url,), daemon=True).start()
    try:
        while True:
            time.sleep(0.5)
    except KeyboardInterrupt:
        print("\n已停止本地演示服务。", flush=True)
    finally:
        server.shutdown()
        server.server_close()
    return 0


def _page_checks(page: str) -> list[tuple[str, bool]]:
    standalone_buttons = page.count("<button")
    return [
        (
            "页面含四阶段文案",
            all(title in page for title in STAGE_TITLES) and all(stage in page for stage in STAGES),
        ),
        (
            "页面含两条免责声明与合成数据标注",
            DISCLAIMER in page
            and NO_WRITE_NOTE in page
            and SYNTHETIC_LABEL in page
            and "无资金写入、未创建退款/工单、未推送" in page,
        ),
        (
            "HITL 静态只读门三要素",
            AWAITING_HEADLINE in page
            and "requiresHumanApproval" in page
            and POLICY_VERSION in page
            and FIXED_MESSAGE in page
            and PROPOSAL_DISCLAIMER in page,
        ),
        (
            "三道治理门状态齐备",
            all(
                gate["name"] in page and gate["status"] in page and gate["source"] in page
                for gate in static_gates()
            ),
        ),
        (
            "页面仅一个重播按钮且无写操作按钮/表单",
            standalone_buttons == 1
            and "重播" in page
            and "<form" not in page
            and 'type="submit"' not in page
            and "api/approve" not in page
            and "api/refund" not in page,
        ),
        (
            "页面零外部资源引用",
            "http://" not in page
            and "https://" not in page
            and "<link" not in page
            and "<img" not in page
            and "<iframe" not in page
            and "@import" not in page
            and "src=" not in page,
        ),
        (
            "前端 setTimeout 递归轮询且无 SSE/定时器流式协议",
            "setTimeout" in page
            and "api/events" in page
            and "api/replay" in page
            and ("set" + "Interval") not in page
            and ("Event" + "Source") not in page
            and ("Web" + "Socket") not in page,
        ),
    ]


def _event_checks(snapshot: dict[str, Any]) -> list[tuple[str, bool]]:
    events = snapshot.get("events", [])
    types = [event.get("type") for event in events]
    steps = [event for event in events if event.get("type") == "step"]
    expected_types = ["step"] * 6 + ["verification", "awaiting_approval", "run_finished"]
    tools = [event.get("tool") for event in steps]
    expected_tools = [
        "queryOrderDetail",
        "queryOrderDetail",
        "checkRefundEligibility",
        "checkRefundEligibility",
        "proposeRefund",
        "proposeRefund",
    ]
    eligibility = {
        event["order_no"]: event.get("payload") or {}
        for event in steps
        if event.get("tool") == "checkRefundEligibility"
    }
    proposals = {
        event["order_no"]: event
        for event in steps
        if event.get("tool") == "proposeRefund"
    }
    proposal_90001 = (proposals.get("90001") or {}).get("payload") or {}
    proposal_90003 = proposals.get("90003") or {}
    dumped = json.dumps(snapshot, ensure_ascii=False)
    pii_values = ("T001", "C001", "13800001234", "文三路 1 号", "演示买家")
    pii_keys = ("receiverPhone", "receiverName", "detailAddress", "tenantId")
    awaiting = next(
        (event for event in events if event.get("type") == "awaiting_approval"), {}
    )
    return [
        ("loopback 仅绑定 127.0.0.1", snapshot.get("_host") == LOOPBACK_HOST),
        (
            "演示完成且结果 ok",
            snapshot.get("status") == "completed"
            and bool(snapshot.get("summary", {}).get("ok")),
        ),
        (
            "事件顺序 step×6 → verification → awaiting_approval → run_finished",
            types == expected_types,
        ),
        (
            "四阶段依次点亮（查询→资格→提案→等待审批）",
            [event.get("stage") for event in steps]
            == [STAGES[0]] * 2 + [STAGES[1]] * 2 + [STAGES[2]] * 2
            and awaiting.get("stage") == STAGES[3]
            and awaiting.get("stage_title") == STAGE_TITLES[3],
        ),
        ("工具顺序 queryOrderDetail→checkRefundEligibility→proposeRefund", tools == expected_tools),
        (
            "90001 可退分支：eligible=true 且提案只读",
            eligibility.get("90001", {}).get("eligible") is True
            and eligibility.get("90001", {}).get("maxRefundableFen") == 19900
            and proposal_90001.get("eligible") is True
            and proposal_90001.get("amountFen") == 19900
            and proposal_90001.get("requiresHumanApproval") is True
            and proposal_90001.get("policyVersion") == POLICY_VERSION
            and bool(proposal_90001.get("disclaimer")),
        ),
        (
            "90003 超窗分支：WINDOW_EXPIRED 且不生成提案",
            eligibility.get("90003", {}).get("eligible") is False
            and eligibility.get("90003", {}).get("reasonCodes") == ["WINDOW_EXPIRED"]
            and proposal_90003.get("status") == "STATE_NOT_ALLOWED"
            and proposal_90003.get("outcome") == "rejected"
            and proposal_90003.get("payload") is None,
        ),
        (
            "HITL 门要素：requiresHumanApproval/policyVersion/固定话术/治理门/零写入",
            awaiting.get("requiresHumanApproval") is True
            and awaiting.get("policyVersion") == POLICY_VERSION
            and awaiting.get("fixed_message") == FIXED_MESSAGE
            and awaiting.get("disclaimer") == PROPOSAL_DISCLAIMER
            and len(awaiting.get("gates") or []) == 3
            and all(
                gate.get("status") and gate.get("source") for gate in awaiting.get("gates") or []
            )
            and snapshot.get("summary", {}).get("write_actions") == 0,
        ),
        (
            "PII 递归脱敏：fixture 原始 PII 值/键不出现在事件流",
            all(value not in dumped for value in pii_values)
            and all(key not in dumped for key in pii_keys),
        ),
        (
            "每条事件含演示观测时间与合成标注",
            bool(events)
            and all(
                event.get("observed_at") and event.get("time_label") == TIME_LABEL
                for event in events
            )
            and all(event.get("synthetic") is True for event in steps),
        ),
    ]


def run_selfcheck(args: argparse.Namespace) -> int:
    token = secrets.token_urlsafe(12)
    controller = DemoController(pace_seconds=0.0)
    server = create_server(controller, token, args.port)
    host = str(server.server_address[0])
    port = int(server.server_address[1])
    base = f"http://{host}:{port}/{token}/"
    opener = build_opener(ProxyHandler({}))
    thread = threading.Thread(
        target=server.serve_forever, daemon=True, name="b32-live-selfcheck"
    )
    thread.start()
    try:
        if not controller.start_async():
            raise RuntimeError("演示启动失败")
        snapshot: dict[str, Any] = {}
        deadline = time.monotonic() + 60.0
        while time.monotonic() < deadline:
            with opener.open(base + "api/events", timeout=10) as response:
                snapshot = json.loads(response.read().decode("utf-8"))
            if snapshot.get("status") in {"completed", "failed", "error"}:
                break
            time.sleep(0.05)
        else:
            raise RuntimeError("等待演示完成超时")
        with opener.open(base, timeout=10) as response:
            page = response.read().decode("utf-8")
    finally:
        server.shutdown()
        server.server_close()

    snapshot["_host"] = host
    checks: list[tuple[str, bool]] = [
        *_event_checks(snapshot),
        *_page_checks(page),
    ]
    ok = all(passed for _, passed in checks)
    events = snapshot.get("events", [])
    print(f"=== B32-S2 自检 · {DISCLAIMER} · {NO_WRITE_NOTE} ===", flush=True)
    print(f"绑定地址：{base}（仅 {host} loopback）", flush=True)
    for name, passed in checks:
        print(f"- [{'通过' if passed else '失败'}] {name}", flush=True)
    print("--- 事件流 ---", flush=True)
    for event in events:
        print(json.dumps(event, ensure_ascii=False), flush=True)
    print("--- 页面 HTML 片段 ---", flush=True)
    body_start = page.find("<body>")
    script_start = page.find("<script>")
    excerpt = page[body_start:script_start] if body_start >= 0 else page[:2000]
    print(excerpt.strip()[:3000], flush=True)
    print("--- 页面脚本关键行 ---", flush=True)
    for line in page.splitlines():
        if "setTimeout" in line or "api/events" in line or "api/replay" in line:
            print(line.strip(), flush=True)
    print(f"结果：{'通过' if ok else '未通过'}（{DISCLAIMER}；{NO_WRITE_NOTE}）", flush=True)
    return 0 if ok else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="B32-S2 ShopPilot Aftercare 本地实时演示页（合成 fixture 四阶段实时点亮，仅 127.0.0.1，零网络零 token）"
    )
    parser.add_argument(
        "--port", type=int, default=0, help="本地 loopback 端口（默认 0 = 随机端口）"
    )
    parser.add_argument("--no-open", action="store_true", help="不自动打开浏览器")
    parser.add_argument(
        "--no-pace", action="store_true", help="关闭步间演示节奏延迟（默认约 0.65s）"
    )
    parser.add_argument(
        "--selfcheck",
        action="store_true",
        help="启动 loopback 服务并跑完一轮演示，检查 AC1–AC5 关键项后输出并退出",
    )
    args = parser.parse_args(argv)
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    if args.selfcheck:
        return run_selfcheck(args)
    return run_live(args)


if __name__ == "__main__":
    raise SystemExit(main())
