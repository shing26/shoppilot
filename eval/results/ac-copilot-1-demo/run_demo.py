#!/usr/bin/env python3
"""AC-COPILOT-1 演示证据：种子会话 → 坐席接管出草稿+引用 → 人工采纳/修改/拒绝 → 审计核查。

只使用仓库合成演示数据（T001 / C001 / 订单 90001），不写入任何凭据或真实 PII。
口令与 ops token 从环境变量或仓库根 `.env` 读取，不写入报告。
"""
from __future__ import annotations

import argparse
import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
OUT = Path(__file__).resolve().parent

TENANT = "T001"
OTHER_TENANT = "T002"
CUSTOMER = "C001"
ORDER_NO = "90001"
PHONE_RE = re.compile(r"(?<!\d)(1[3-9]\d{9})(?!\d)")


BASE = ""


def load_env() -> dict[str, str]:
    values: dict[str, str] = {}
    path = ROOT / ".env"
    if path.exists():
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
            text = line.strip()
            if not text or text.startswith("#") or "=" not in text:
                continue
            key, value = text.split("=", 1)
            values[key.strip()] = value.strip().strip('"').strip("'")
    for key in ("SHOPPILOT_IDENTITY_DEMO_PASSWORD", "SHOPPILOT_OPS_TOKEN",
                "SHOPPILOT_REDIS_HOST", "SHOPPILOT_REDIS_PORT"):
        if os.environ.get(key):
            values[key] = os.environ[key]
    return values


def request(method: str, path: str, payload=None, token: str | None = None,
            headers: dict | None = None, timeout: int = 180):
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(BASE + path, data=data, method=method)
    if data is not None:
        req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for key, value in (headers or {}).items():
        if value:
            req.add_header(key, value)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")


def parse_json(raw: str):
    try:
        return json.loads(raw)
    except json.JSONDecodeError:
        return None


def mask_pii(value: str) -> str:
    return PHONE_RE.sub(lambda m: m.group(1)[:3] + "****" + m.group(1)[-4:], value or "")


def login(tenant: str, username: str, password: str) -> str:
    status, raw = request("POST", "/auth/login",
                          {"tenantId": tenant, "username": username, "password": password})
    body = parse_json(raw)
    if status != 200 or not isinstance(body, dict) or not body.get("token"):
        raise SystemExit(f"login failed tenant={tenant} user={username}: status={status}")
    return body["token"]


def iso(value: datetime) -> str:
    return value.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")


def seed_conversation(redis_client, conversation_id: str, messages: list[dict],
                      summary: str | None, slots: dict | None, at: datetime) -> None:
    conversation = {
        "conversationId": conversation_id,
        "channel": "web",
        "tenantId": TENANT,
        "customerId": CUSTOMER,
        "status": "BOT",
        "assignee": None,
        "unread": 1,
        "messages": messages,
        "lastMessage": messages[-1]["text"] if messages else "",
        "lastAt": iso(at),
        "handoffTicketId": None,
    }
    redis_client.set(f"shoppilot:channel-inbox:{TENANT}:{conversation_id}",
                     json.dumps(conversation, ensure_ascii=False), ex=604800)
    redis_client.sadd(f"shoppilot:channel-inbox-index:{TENANT}", conversation_id)
    redis_client.expire(f"shoppilot:channel-inbox-index:{TENANT}", 604800)
    if summary is not None:
        memory = {
            "conversationId": conversation_id,
            "summary": summary,
            "slots": slots or {},
            "status": "ACTIVE",
            "deleted": False,
            "updatedAt": iso(at),
        }
        redis_client.set(f"shoppilot:memory:{TENANT}:{CUSTOMER}:{conversation_id}",
                         json.dumps(memory, ensure_ascii=False), ex=604800)


def citation_record(citation: dict) -> dict:
    return {
        "kind": citation.get("kind"),
        "ruleId": citation.get("ruleId"),
        "heading": citation.get("heading"),
        "doc": citation.get("doc"),
        "orderNo": citation.get("orderNo"),
        "field": citation.get("field"),
        "value": citation.get("value"),
        "source": citation.get("source"),
    }


def summarize_suggestion(suggestion: dict) -> dict:
    citations = suggestion.get("citations") or []
    return {
        "summaryPresent": bool(suggestion.get("summary")),
        "summaryLength": len(suggestion.get("summary") or ""),
        "slotKeys": sorted((suggestion.get("slots") or {}).keys()),
        "draftPresent": bool(suggestion.get("draft")),
        "draftLength": len(suggestion.get("draft") or ""),
        "draftId": suggestion.get("draftId") or "",
        "degraded": bool(suggestion.get("degraded")),
        "degradedReason": suggestion.get("degradedReason") or "",
        "citationCount": len(citations),
        "policyCitationCount": sum(1 for c in citations if c.get("kind") == "POLICY"),
        "orderFactCitationCount": sum(1 for c in citations if c.get("kind") == "ORDER_FACT"),
        "citations": [citation_record(c) for c in citations],
    }


def assert_valid_citations(citations: list[dict]) -> None:
    assert citations, "citations must not be empty for a draft"
    for citation in citations:
        if citation.get("kind") == "POLICY":
            assert citation.get("ruleId"), "POLICY citation missing ruleId"
            assert citation.get("heading"), "POLICY citation missing heading"
            assert citation.get("doc"), "POLICY citation missing doc"
            assert citation.get("source") == "HybridRetriever", "POLICY citation source mismatch"
        elif citation.get("kind") == "ORDER_FACT":
            assert citation.get("orderNo") == ORDER_NO, "ORDER_FACT citation orderNo mismatch"
            assert citation.get("field"), "ORDER_FACT citation missing field"
            assert citation.get("source") == "queryOrderDetail", "ORDER_FACT citation source mismatch"
        else:
            raise AssertionError(f"unknown citation kind: {citation.get('kind')}")
    assert any(c.get("kind") == "ORDER_FACT" for c in citations), "expected order fact citation"


def fetch_conversation(token: str, conversation_id: str) -> dict:
    encoded = urllib.parse.quote(conversation_id, safe="")
    status, raw = request("GET", f"/api/v1/support/ops/channel-conversations/{encoded}", token=token)
    assert status == 200, f"conversation detail failed: {status} {raw[:200]}"
    body = parse_json(raw)
    assert isinstance(body, dict), "conversation detail not JSON"
    return body


def fetch_audit(token: str, ops_token: str, action: str, object_id: str) -> list[dict]:
    query = urllib.parse.urlencode({"action": action, "objectId": object_id, "limit": 20})
    status, raw = request("GET", f"/api/v1/support/ops/eval/audit?{query}", token=token,
                          headers={"X-Ops-Token": ops_token})
    assert status == 200, f"audit query failed: {status} {raw[:200]}"
    rows = parse_json(raw)
    assert isinstance(rows, list), f"audit query not JSON list: {raw[:200]}"
    return rows


def assert_redacted_audit(rows: list[dict], expected_action: str, draft_id: str,
                          forbidden_texts: list[str]) -> dict:
    assert len(rows) == 1, f"expected 1 {expected_action} row, got {len(rows)}"
    row = rows[0]
    assert row.get("action") == expected_action, f"unexpected action {row.get('action')}"
    detail = row.get("detail") or ""
    assert draft_id in detail, "audit detail missing draftId"
    assert "decision=" in detail and "citationCount=" in detail, "audit detail missing decision/citationCount"
    for text in forbidden_texts:
        if text:
            assert text not in detail, "audit detail leaked reply/summary text"
    return {"action": row.get("action"), "actor": row.get("actor"),
            "objectId": row.get("objectId"), "detail": detail}


def main() -> int:
    global BASE
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8082")
    parser.add_argument("--no-browser", action="store_true")
    args = parser.parse_args()
    BASE = args.base.rstrip("/")

    env = load_env()
    password = env.get("SHOPPILOT_IDENTITY_DEMO_PASSWORD", "")
    ops_token = env.get("SHOPPILOT_OPS_TOKEN", "")
    if not password or not ops_token:
        raise SystemExit("SHOPPILOT_IDENTITY_DEMO_PASSWORD / SHOPPILOT_OPS_TOKEN missing")

    import redis
    redis_client = redis.Redis(host=env.get("SHOPPILOT_REDIS_HOST", "127.0.0.1"),
                               port=int(env.get("SHOPPILOT_REDIS_PORT", "16379")),
                               decode_responses=True)

    stamp = datetime.now().strftime("%Y%m%d%H%M%S")
    now = datetime.now(timezone.utc)
    summary = "买家咨询订单 90001 的当前状态与处理进度。"
    slots = {
        "orderNo": {"value": ORDER_NO, "source": "business_query", "trusted": True},
        "orderStatus": {"value": "PAID", "source": "business_query", "trusted": True},
    }
    buyer_text = "请帮我查一下订单 90001 现在是什么状态，能否尽快处理？"

    def seed(suffix: str, *, with_buyer: bool = True, at: datetime | None = None,
             text: str | None = None) -> str:
        conversation_id = f"web:accopilot-{stamp}-{suffix}"
        at = at or now
        messages = ([{"role": "user", "text": text or buyer_text, "at": iso(at)}]
                    if with_buyer else
                    [{"role": "assistant", "text": "您好，请问有什么可以帮您？", "at": iso(at)}])
        seed_conversation(redis_client, conversation_id, messages,
                          summary if with_buyer else "", slots if with_buyer else {}, at)
        return conversation_id

    adopt_id = seed("adopt", at=now - timedelta(seconds=30))
    modify_id = seed("modify", at=now - timedelta(seconds=20))
    reject_id = seed("reject", at=now - timedelta(seconds=10))
    degraded_id = seed("degraded", with_buyer=False)
    ui_id = seed("ui", at=now + timedelta(seconds=5),
                 text="请帮我查一下订单 90001 现在是什么状态（UI 演示）")

    agent_token = login(TENANT, "agent", password)
    other_agent_token = login(OTHER_TENANT, "agent", password)
    buyer_token = login(TENANT, "buyer", password)
    ops_headers = {"X-Ops-Token": ops_token}

    def takeover(conversation_id: str) -> tuple[int, dict]:
        encoded = urllib.parse.quote(conversation_id, safe="")
        status, raw = request("POST", f"/api/v1/support/ops/channel-conversations/{encoded}/takeover",
                              token=agent_token, headers=ops_headers)
        body = parse_json(raw)
        return status, body if isinstance(body, dict) else {"raw": raw[:200]}

    report: dict = {
        "generatedAt": datetime.now().isoformat(timespec="seconds"),
        "base": BASE,
        "tenant": TENANT,
        "customer": CUSTOMER,
        "conversationIds": {
            "adopt": adopt_id, "modify": modify_id, "reject": reject_id,
            "degraded": degraded_id, "ui": ui_id,
        },
        "paths": {},
    }

    # 1) 采纳：接管 → 草稿与引用 → 未改直接发送 → adopted 审计
    status, body = takeover(adopt_id)
    assert status == 200, f"takeover failed: {status}"
    adoption_suggestion = body.get("copilot") or {}
    adopt_summary = summarize_suggestion(adoption_suggestion)
    assert not adopt_summary["degraded"], f"adopt draft degraded: {adopt_summary['degradedReason']}"
    assert adopt_summary["draftPresent"] and adopt_summary["draftId"], "draft missing"
    assert_valid_citations(adoption_suggestion.get("citations") or [])
    after_takeover = fetch_conversation(agent_token, adopt_id)
    auto_messages = [m for m in after_takeover.get("messages", []) if m.get("role") == "agent"]
    assert not auto_messages, "takeover must not auto-send agent reply"
    draft = adoption_suggestion.get("draft") or ""
    draft_id = adoption_suggestion.get("draftId") or ""
    citation_count = len(adoption_suggestion.get("citations") or [])
    encoded = urllib.parse.quote(adopt_id, safe="")
    status, raw = request("POST", f"/api/v1/support/ops/channel-conversations/{encoded}/reply",
                          {"text": draft, "draftId": draft_id, "draftText": draft,
                           "citationCount": citation_count},
                          token=agent_token, headers=ops_headers)
    assert status == 200, f"adopt reply failed: {status} {raw[:200]}"
    reply_body = parse_json(raw) or {}
    agent_messages = [m for m in (reply_body.get("conversation") or {}).get("messages", [])
                      if m.get("role") == "agent"]
    assert agent_messages and agent_messages[-1].get("text") == draft, "manual reply not recorded"
    adopted_rows = fetch_audit(agent_token, ops_token, "copilot.draft.adopted", adopt_id)
    report["paths"]["adopted"] = {
        "conversationId": adopt_id,
        "takeoverSuggestion": adopt_summary,
        "autoSent": False,
        "replyStatus": status,
        "audit": assert_redacted_audit(adopted_rows, "copilot.draft.adopted", draft_id,
                                       [draft[:10], summary[:8]]),
    }
    print("adopted path ok", adopt_summary["citationCount"], "citations")

    # 2) 修改：接管 → 编辑后发送 → modified 审计
    status, body = takeover(modify_id)
    assert status == 200, f"takeover failed: {status}"
    modify_suggestion = body.get("copilot") or {}
    modify_summary = summarize_suggestion(modify_suggestion)
    assert not modify_summary["degraded"], f"modify draft degraded: {modify_summary['degradedReason']}"
    assert_valid_citations(modify_suggestion.get("citations") or [])
    modify_draft = modify_suggestion.get("draft") or ""
    modify_draft_id = modify_suggestion.get("draftId") or ""
    edited = modify_draft + " 已为您加急跟进。"
    encoded = urllib.parse.quote(modify_id, safe="")
    status, raw = request("POST", f"/api/v1/support/ops/channel-conversations/{encoded}/reply",
                          {"text": edited, "draftId": modify_draft_id, "draftText": modify_draft,
                           "citationCount": len(modify_suggestion.get("citations") or [])},
                          token=agent_token, headers=ops_headers)
    assert status == 200, f"modify reply failed: {status} {raw[:200]}"
    modified_rows = fetch_audit(agent_token, ops_token, "copilot.draft.modified", modify_id)
    report["paths"]["modified"] = {
        "conversationId": modify_id,
        "takeoverSuggestion": modify_summary,
        "editedLength": len(edited),
        "replyStatus": status,
        "audit": assert_redacted_audit(modified_rows, "copilot.draft.modified", modify_draft_id,
                                       [modify_draft[:10], edited[:10], summary[:8]]),
    }
    print("modified path ok", modify_summary["citationCount"], "citations")

    # 3) 拒绝：接管 → 显式 reject-draft → rejected 审计，不发送
    status, body = takeover(reject_id)
    assert status == 200, f"takeover failed: {status}"
    reject_suggestion = body.get("copilot") or {}
    reject_summary = summarize_suggestion(reject_suggestion)
    assert not reject_summary["degraded"], f"reject draft degraded: {reject_summary['degradedReason']}"
    assert_valid_citations(reject_suggestion.get("citations") or [])
    reject_draft_id = reject_suggestion.get("draftId") or ""
    encoded = urllib.parse.quote(reject_id, safe="")
    status, raw = request("POST", f"/api/v1/support/ops/channel-conversations/{encoded}/reject-draft",
                          {"draftId": reject_draft_id,
                           "citationCount": len(reject_suggestion.get("citations") or [])},
                          token=agent_token, headers=ops_headers)
    assert status == 200, f"reject-draft failed: {status} {raw[:200]}"
    reject_body = parse_json(raw) or {}
    assert reject_body.get("decision") == "copilot.draft.rejected", "unexpected reject decision"
    rejected_messages = [m for m in fetch_conversation(agent_token, reject_id).get("messages", [])
                         if m.get("role") == "agent"]
    assert not rejected_messages, "reject-draft must not send or record agent reply"
    rejected_rows = fetch_audit(agent_token, ops_token, "copilot.draft.rejected", reject_id)
    report["paths"]["rejected"] = {
        "conversationId": reject_id,
        "takeoverSuggestion": reject_summary,
        "sent": False,
        "rejectStatus": status,
        "audit": assert_redacted_audit(rejected_rows, "copilot.draft.rejected", reject_draft_id,
                                       [(reject_suggestion.get("draft") or "")[:10], summary[:8]]),
    }
    print("rejected path ok", reject_summary["citationCount"], "citations")

    # 4) 降级：无买家消息 → 接管仍 200，无草稿、无引用、明确原因
    status, body = takeover(degraded_id)
    assert status == 200, f"degraded takeover failed: {status}"
    degraded_suggestion = body.get("copilot") or {}
    assert degraded_suggestion.get("degraded") is True, "expected degraded takeover"
    assert not degraded_suggestion.get("draft"), "degraded takeover must not return fake draft"
    assert not degraded_suggestion.get("draftId"), "degraded takeover must not return draftId"
    assert not degraded_suggestion.get("citations"), "degraded takeover must not return citations"
    assert degraded_suggestion.get("degradedReason"), "degraded takeover missing reason"
    report["paths"]["degraded"] = {
        "conversationId": degraded_id,
        "httpStatus": status,
        "suggestion": summarize_suggestion(degraded_suggestion),
    }
    print("degraded path ok:", degraded_suggestion.get("degradedReason"))

    # 5) 跨租户 / 买家侧隔离
    encoded_adopt = urllib.parse.quote(adopt_id, safe="")
    cross_status = {}
    cross_status["takeover"] = request(
        "POST", f"/api/v1/support/ops/channel-conversations/{encoded_adopt}/takeover",
        token=other_agent_token, headers=ops_headers)[0]
    cross_status["reply"] = request(
        "POST", f"/api/v1/support/ops/channel-conversations/{encoded_adopt}/reply",
        {"text": "cross tenant"}, token=other_agent_token, headers=ops_headers)[0]
    cross_status["rejectDraft"] = request(
        "POST", f"/api/v1/support/ops/channel-conversations/{encoded_adopt}/reject-draft",
        {"draftId": draft_id, "citationCount": 1}, token=other_agent_token, headers=ops_headers)[0]
    assert all(code == 404 for code in cross_status.values()), f"cross tenant not 404: {cross_status}"
    t2_rows = fetch_audit(other_agent_token, ops_token, "copilot.draft.adopted", adopt_id)
    assert t2_rows == [], f"cross tenant audit visible: {len(t2_rows)}"
    buyer_status = request(
        "GET", f"/api/v1/support/ops/channel-conversations/{encoded_adopt}", token=buyer_token)[0]
    buyer_list_status = request(
        "GET", "/api/v1/support/ops/channel-conversations", token=buyer_token)[0]
    assert buyer_status in (401, 403), f"buyer read ops detail not denied: {buyer_status}"
    assert buyer_list_status in (401, 403), f"buyer list ops not denied: {buyer_list_status}"
    report["isolation"] = {
        "crossTenantStatuses": cross_status,
        "crossTenantAuditRows": len(t2_rows),
        "buyerOpsDetailStatus": buyer_status,
        "buyerOpsListStatus": buyer_list_status,
    }
    print("isolation ok", cross_status, "buyer", buyer_status, buyer_list_status)

    # 6) 采纳率统计（三路径，仅按 action 计数）
    adopted_count = len(adopted_rows)
    modified_count = len(modified_rows)
    rejected_count = len(rejected_rows)
    total = adopted_count + modified_count + rejected_count
    report["adoptionRate"] = {
        "adopted": adopted_count,
        "modified": modified_count,
        "rejected": rejected_count,
        "total": total,
        "adoptedRate": round(adopted_count / total, 4) if total else None,
    }

    # 7) 浏览器：接管后草稿进编辑框、不自动发送、拒绝按钮可见并记审计
    browser = {"ok": False, "screenshots": []}
    if not args.no_browser:
        try:
            from playwright.sync_api import sync_playwright

            with sync_playwright() as playwright:
                chromium = playwright.chromium.launch(headless=True)
                page = chromium.new_page(viewport={"width": 1440, "height": 1000})
                page.goto(BASE + "/workspace/", wait_until="networkidle")
                page.get_by_role("button", name="用账号口令登录").click()
                page.fill('input[name="tenant"]', TENANT)
                page.fill('input[name="username"]', "agent")
                page.fill('input[name="password"]', password)
                page.get_by_role("button", name="登录", exact=True).click()
                page.get_by_role("button", name="渠道会话").wait_for(timeout=30000)
                page.get_by_role("button", name="渠道会话").click()
                page.locator("button.conversation-card").first.wait_for(timeout=30000)
                card = page.locator("button.conversation-card", has_text="UI 演示").first
                if card.count() == 0:
                    raise RuntimeError(f"ui conversation {ui_id} not found in workspace list")
                card.click()

                page.get_by_role("button", name="接管会话").click()
                page.locator("section.copilot-card").wait_for(timeout=120000)
                page.wait_for_function(
                    "() => { const el = document.querySelector('.conversation-reply textarea');"
                    " return el && el.value.trim().length > 0; }",
                    timeout=120000,
                )
                filled_length = page.evaluate(
                    "() => (document.querySelector('.conversation-reply textarea')?.value || '').trim().length")
                auto_agent_messages = page.locator(".conversation-messages li.agent").count()
                assert auto_agent_messages == 0, "UI takeover auto-sent an agent message"
                assert page.get_by_role("button", name="不采用草稿").count() == 1, "reject button missing"
                page.wait_for_timeout(300)
                draft_shot = OUT / "workspace-copilot-draft.png"
                page.screenshot(path=str(draft_shot), full_page=True)
                browser["screenshots"].append(draft_shot.name)

                page.get_by_role("button", name="不采用草稿").click()
                page.get_by_text("已记录「不采用」审计，可人工撰写回复。").wait_for(timeout=30000)
                page.wait_for_timeout(300)
                cleared = page.evaluate(
                    "() => (document.querySelector('.conversation-reply textarea')?.value || '') === ''")
                rejected_shot = OUT / "workspace-copilot-rejected.png"
                page.screenshot(path=str(rejected_shot), full_page=True)
                browser["screenshots"].append(rejected_shot.name)
                chromium.close()

            ui_rows = fetch_audit(agent_token, ops_token, "copilot.draft.rejected", ui_id)
            assert len(ui_rows) == 1, f"expected UI reject audit row, got {len(ui_rows)}"
            browser.update({
                "ok": True,
                "draftFilledLength": filled_length,
                "autoAgentMessages": auto_agent_messages,
                "rejectClearedTextarea": cleared,
                "uiAuditRows": len(ui_rows),
            })
            print("browser ok; screenshots:", browser["screenshots"])
        except Exception as failure:
            browser["error"] = str(failure)[:300]
            print("browser evidence unavailable:", browser["error"])
    report["browser"] = browser

    (OUT / "demo-evidence.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    adopted = report["paths"]["adopted"]
    modified = report["paths"]["modified"]
    rejected = report["paths"]["rejected"]
    lines = [
        "# AC-COPILOT-1 演示证据：接管出草稿+引用 → 人工决策 → 审计核查",
        "",
        f"- 生成时间：{report['generatedAt']}",
        f"- 环境：`{BASE}`（本分支 jar，偏移端口；Redis/Qdrant/ES/Ollama 复用本机）",
        f"- 租户/买家：`{TENANT}` / `{CUSTOMER}`；种子订单 `{ORDER_NO}`（合成演示数据）",
        "",
        "## 三路径与降级",
        "",
        f"- 采纳：`{adopt_id}`；草稿长度 {adopted['takeoverSuggestion']['draftLength']}；"
        f"引用 {adopted['takeoverSuggestion']['citationCount']} 条"
        f"（政策 {adopted['takeoverSuggestion']['policyCitationCount']} / 订单事实 {adopted['takeoverSuggestion']['orderFactCitationCount']}）；"
        "接管后无自动发送；reply 200；审计 `copilot.draft.adopted` 1 条（脱敏）。",
        f"- 修改：`{modify_id}`；草稿长度 {modified['takeoverSuggestion']['draftLength']}；"
        f"引用 {modified['takeoverSuggestion']['citationCount']} 条；编辑后长度 {modified['editedLength']}；"
        "reply 200；审计 `copilot.draft.modified` 1 条（脱敏）。",
        f"- 拒绝：`{reject_id}`；草稿长度 {rejected['takeoverSuggestion']['draftLength']}；"
        f"引用 {rejected['takeoverSuggestion']['citationCount']} 条；reject-draft 200 且未发送；"
        "审计 `copilot.draft.rejected` 1 条（脱敏）。",
        f"- 降级：`{degraded_id}`；接管 200；`degraded=true`、原因 `{report['paths']['degraded']['suggestion']['degradedReason']}`；"
        "草稿/草稿标识/引用均为空。",
        f"- 采纳率（按 `action` 统计三路径）：{report['adoptionRate']['adopted']}/"
        f"{report['adoptionRate']['total']} = {report['adoptionRate']['adoptedRate']}。",
        "",
        "## 隔离与脱敏",
        "",
        f"- 跨租户（T002 坐席访问 T001 会话）：takeover/reply/rejectDraft = "
        f"{report['isolation']['crossTenantStatuses']}；T002 审计查询返回 "
        f"{report['isolation']['crossTenantAuditRows']} 行。",
        f"- 买家侧访问 ops 通道会话：detail={report['isolation']['buyerOpsDetailStatus']}、"
        f"list={report['isolation']['buyerOpsListStatus']}。",
        "- 审计 detail 仅含 conversation / draftId / decision / citationCount；断言不含回复正文、编辑后正文或摘要文本。",
        "",
        "## 引用出处",
        "",
    ]
    for citation in adopted["takeoverSuggestion"]["citations"]:
        if citation["kind"] == "POLICY":
            lines.append(f"- POLICY: ruleId=`{citation['ruleId']}`，heading=`{mask_pii(citation['heading'])}`，"
                         f"doc=`{citation['doc']}`，source=`{citation['source']}`")
        else:
            lines.append(f"- ORDER_FACT: orderNo=`{citation['orderNo']}`，field=`{citation['field']}`，"
                         f"value=`{citation['value']}`，source=`{citation['source']}`")
    lines += [
        "",
        "## 浏览器证据（工作台）",
        "",
    ]
    if browser.get("ok"):
        for name in browser["screenshots"]:
            lines.append(f"- 截图：[`{name}`]({name})")
        lines.append(f"- 接管后草稿填入编辑框长度 {browser['draftFilledLength']}；"
                     f"接管后页面坐席消息数 {browser['autoAgentMessages']}（未自动发送）；"
                     f"点击「不采用草稿」后编辑框清空 = {browser['rejectClearedTextarea']}；"
                     f"UI 拒绝审计行 {browser['uiAuditRows']} 条。")
    else:
        lines.append(f"- 本轮未生成截图：{browser.get('error') or '已指定 --no-browser'}")
    lines += [
        "",
        "## 复跑方式",
        "",
        "```powershell",
        "# 本分支栈需以独立端口启动并注入 SHOPPILOT_IDENTITY_DEMO_PASSWORD / SHOPPILOT_OPS_TOKEN；",
        "# 或对已就绪栈直接运行：",
        f"python eval/results/ac-copilot-1-demo/run_demo.py --base {BASE}",
        "```",
        "",
        "脚本只使用仓库合成演示数据；口令/令牌不写入证据。完整机器可读结果见 `demo-evidence.json`。",
        "",
    ]
    (OUT / "report.md").write_text("\n".join(lines), encoding="utf-8")
    print(f"wrote demo evidence to {OUT}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
