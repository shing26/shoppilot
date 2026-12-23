"""Seed isolated local demo data for the item 262 visual evidence run.

The script only talks to the local stack. It calls the same public/demo APIs the
application uses; it does not write production fixtures or alter backend rules.
All seeded ids carry a run suffix so repeated runs do not collide with old Redis
conversations or feedback rows.
"""

from __future__ import annotations

import json
import os
import re
import time
from pathlib import Path

import requests


ROOT = Path(__file__).resolve().parents[2]
OUT = Path(__file__).resolve().parent
BASE = "http://127.0.0.1:8082"
BIZ = "http://127.0.0.1:8091"
TICKET = "http://127.0.0.1:8092"
TICKET_ID_RE = re.compile(r"T\d{6,}-[A-Za-z0-9]+")


def load_env() -> dict[str, str]:
    values: dict[str, str] = {}
    for raw in (ROOT / ".env").read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip().strip("'\"")
    return values


def json_body(response: requests.Response):
    try:
        return response.json()
    except ValueError:
        return {"text": response.text[:500]}


def main() -> None:
    env = load_env()
    session = requests.Session()
    session.trust_env = False
    run = os.environ.get("AFTERCARE_RUN_ID") or time.strftime("r%m%d%H%M%S")
    if len(run) > 20:
        raise SystemExit("AFTERCARE_RUN_ID must be at most 20 chars")

    reset = session.post(
        BIZ + "/api/admin/demo/reset",
        headers={"X-Internal-Token": env["SHOPPILOT_INTERNAL_TOKEN"]},
        timeout=60,
    )
    print("reset", reset.status_code)
    reset.raise_for_status()

    buyer_token = session.post(
        BASE + "/auth/mock-token",
        json={"tenantId": "T001", "customerId": "C001"},
        timeout=30,
    ).json()["token"]
    agent_token = session.post(
        BASE + "/auth/demo-login",
        json={"tenantId": "T001", "role": "agent"},
        timeout=30,
    ).json()["token"]
    buyer_headers = {"Authorization": f"Bearer {buyer_token}"}
    agent_headers = {"Authorization": f"Bearer {agent_token}"}
    ops_headers = {**agent_headers, "X-Ops-Token": env["SHOPPILOT_OPS_TOKEN"]}

    def chat(query: str, conversation_id: str, idempotency: str | None = None):
        response = session.post(
            BASE + "/api/v1/support/chat",
            headers={**buyer_headers, "X-Conversation-Id": conversation_id},
            json={"query": query, "idempotencyToken": idempotency or conversation_id},
            timeout=180,
        )
        response.raise_for_status()
        body = json_body(response)
        print(
            "chat",
            conversation_id,
            response.status_code,
            "intent",
            body.get("intent"),
            "citations",
            len(body.get("citations") or []),
            "ticket",
            body.get("ticketId"),
        )
        return body

    def pending_refunds() -> list[dict]:
        response = session.get(
            BASE + "/api/v1/support/ops/refunds/pending",
            headers=agent_headers,
            timeout=30,
        )
        response.raise_for_status()
        return response.json()

    def list_tickets() -> list[dict]:
        response = session.get(
            BASE + "/api/v1/support/ops/tickets",
            headers=agent_headers,
            timeout=30,
        )
        response.raise_for_status()
        return response.json()

    # ── 1. Two real pending refund requests for the refunds review page ──────
    refund_conversations = {
        "90001": f"refund-{run}-90001",
        "90002": f"refund-{run}-90002",
    }
    for order_no, conversation_id in refund_conversations.items():
        chat(
            f"订单 {order_no} 我要申请退款，商品有质量问题",
            conversation_id,
            f"{conversation_id}-q",
        )

    for _ in range(30):
        orders = {item.get("orderNo") for item in pending_refunds()}
        if set(refund_conversations) <= orders:
            break
        time.sleep(0.5)
    pending_orders = sorted(item.get("orderNo") for item in pending_refunds())
    print("pending refunds", pending_orders)
    if not set(refund_conversations) <= set(pending_orders):
        raise RuntimeError(f"refund seed did not create both pending rows: {pending_orders}")

    # ── 2. Knowledge flywheel: pending, reviewed, drafted, effective ─────────
    def feedback(conversation_id: str, reason: str) -> dict:
        response = session.post(
            BASE + "/api/v1/support/chat/feedback",
            headers=buyer_headers,
            json={
                "conversationId": conversation_id,
                "verdict": "DOWN",
                "reason": reason,
            },
            timeout=30,
        )
        print("feedback", conversation_id, response.status_code)
        response.raise_for_status()
        body = json_body(response)
        if not body.get("feedbackId"):
            raise RuntimeError(f"feedback was not persisted: {body}")
        return body

    def review(feedback_id: str) -> None:
        response = session.patch(
            BASE + f"/api/v1/support/ops/feedback/{feedback_id}/review",
            headers=agent_headers,
            json={"note": "已确认问题范围，进入附稿。"},
            timeout=30,
        )
        print("feedback review", feedback_id, response.status_code)
        response.raise_for_status()

    def file_revision(feedback_id: str, title: str, revision_body: str) -> dict:
        response = session.post(
            BASE + f"/api/v1/support/ops/feedback/{feedback_id}/revision",
            headers=agent_headers,
            json={
                "title": title,
                "body": revision_body,
                "intent": "POLICY_RETURN",
                "domain": "ECOMMERCE",
                "scope": "SHOP",
            },
            timeout=30,
        )
        print("revision file", feedback_id, response.status_code)
        response.raise_for_status()
        return json_body(response)

    def seed_feedback(kind: str, query: str, reason: str) -> str:
        conversation_id = f"kb-{run}-{kind}"
        answer = chat(query, conversation_id, f"{conversation_id}-q")
        if not answer.get("citations"):
            raise RuntimeError(f"chat for {kind} returned no citations; cannot seed clause chips")
        ack = feedback(conversation_id, reason)
        rule_ids = ack.get("ruleIds") or []
        print("feedback", kind, ack.get("feedbackId"), "ruleIds", len(rule_ids))
        if not rule_ids:
            raise RuntimeError(f"feedback for {kind} returned no ruleIds")
        return ack["feedbackId"]

    effective_feedback = seed_feedback(
        "effective",
        "换货申请有时间限制吗？",
        "换货政策缺少时效说明，买家不知道多久内可以申请。",
    )
    review(effective_feedback)
    effective_revision = file_revision(
        effective_feedback,
        "换货申请时效补充",
        "签收后 7 个自然日内可提交换货申请；生鲜类商品请在签收后 6 小时内联系客服并上传问题凭证。",
    )
    publish = session.post(
        BASE + f"/api/v1/support/ops/knowledge/revisions/{effective_revision['id']}/publish",
        headers=agent_headers,
        timeout=300,
    )
    print("revision publish", publish.status_code, effective_revision.get("id"))
    if not publish.ok:
        raise RuntimeError(f"publish failed: HTTP {publish.status_code} {publish.text[:300]}")

    draft_feedback = seed_feedback(
        "draft",
        "七天无理由退货的运费谁承担？",
        "退货政策没有说明运费承担方，买家不知道退货运费由谁出。",
    )
    review(draft_feedback)
    draft_revision = file_revision(
        draft_feedback,
        "七天无理由退货运费口径",
        "本店七天无理由退货由买家承担退回运费；质量问题或错发漏发由店铺承担，需在签收后 48 小时内提交凭证。",
    )

    ready_feedback = seed_feedback(
        "ready",
        "生鲜商品坏了怎么申请理赔？",
        "生鲜坏果理赔缺少凭证清单，买家不知道需要先拍照留档。",
    )
    review(ready_feedback)

    # Newest pending feedback: the walkthrough marks this one reviewed and files it.
    pending_feedback = seed_feedback(
        "pending",
        "七天无理由从哪天开始计算？",
        "回答没有说明七天无理由从签收次日还是当天开始计算。",
    )

    # ── 3. Web widget conversations: one taken over, one real fallback ticket ─
    widget_headers = {"X-Widget-Key": "demo-widget-key"}

    def widget(visitor_id: str, message: str) -> dict:
        response = session.post(
            BASE + "/api/v1/widget/chat",
            headers=widget_headers,
            json={"visitorId": visitor_id, "message": message},
            timeout=180,
        )
        print("widget", visitor_id, response.status_code)
        response.raise_for_status()
        return json_body(response)

    agent_visitor = f"agent-{run}"
    widget(agent_visitor, "订单 90001 的物流到哪了？")
    takeover = session.post(
        BASE + f"/api/v1/support/ops/channel-conversations/web:{agent_visitor}/takeover",
        headers=agent_headers,
        timeout=30,
    )
    print("conversation takeover", takeover.status_code)
    takeover.raise_for_status()
    reply = session.post(
        BASE + f"/api/v1/support/ops/channel-conversations/web:{agent_visitor}/reply",
        headers=agent_headers,
        json={"text": "已为您核对，包裹正在派送中，预计今天送达。"},
        timeout=30,
    )
    print("conversation reply", reply.status_code)
    reply.raise_for_status()

    linked_visitor = f"linked-{run}"
    widget(linked_visitor, "帮我查一下订单 90002 的订单详情")
    put_fault = session.put(
        BASE + "/api/v1/support/ops/llm-fault",
        headers=ops_headers,
        json={"mode": "timeout"},
        timeout=30,
    )
    print("llm-fault timeout", put_fault.status_code)
    put_fault.raise_for_status()
    try:
        fallback_reply = widget(linked_visitor, "订单 90002 的售后什么时候能处理？")
    finally:
        reset_fault = session.put(
            BASE + "/api/v1/support/ops/llm-fault",
            headers=ops_headers,
            json={"mode": "none"},
            timeout=30,
        )
        print("llm-fault none", reset_fault.status_code)
    answer_text = str(fallback_reply.get("answer") or "")
    match = TICKET_ID_RE.search(answer_text)
    if not match:
        raise RuntimeError(f"fallback answer did not contain a ticket id: {answer_text[:200]}")
    linked_ticket_id = match.group(0)
    print("linked ticket", linked_ticket_id)

    conversations_response = session.get(
        BASE + "/api/v1/support/ops/channel-conversations",
        headers=agent_headers,
        timeout=30,
    )
    conversations_response.raise_for_status()
    conversations = conversations_response.json().get("conversations", [])
    linked_id = f"web:{linked_visitor}"
    linked_conversation = next(
        (item for item in conversations if item.get("conversationId") == linked_id),
        None,
    )
    if not linked_conversation:
        raise RuntimeError(f"seeded conversation {linked_id} was not listed")
    if not any(linked_ticket_id in (message.get("text") or "")
               for message in linked_conversation.get("messages", [])):
        raise RuntimeError("fallback ticket id is missing from the conversation messages")
    tickets = list_tickets()
    if not any(ticket.get("id") == linked_ticket_id for ticket in tickets):
        raise RuntimeError(f"fallback ticket {linked_ticket_id} was not in the ticket queue")

    memory_response = session.get(
        BASE + f"/api/v1/support/ops/memory/{linked_id}",
        headers=agent_headers,
        params={"customerId": "C001"},
        timeout=30,
    )
    memory = memory_response.json() if memory_response.ok else {}
    print(
        "memory",
        memory_response.status_code,
        "summary",
        bool(memory.get("summary")),
        "slots",
        sorted((memory.get("slots") or {}).keys()),
    )

    # ── 4. A couple of real queue tickets for queue variety ──────────────────
    ticket_headers = {
        "Content-Type": "application/json",
        "X-Internal-Token": env["SHOPPILOT_INTERNAL_TOKEN"],
        "X-Tenant-Id": "T001",
        "X-Customer-Id": "C001",
    }
    ticket_seeds = [
        {
            "source": "DEGRADE",
            "customerId": "C001",
            "reason": "EMOTION_ESCALATION",
            "userQuery": "商品破损了，我要求马上处理。",
            "transcript": "买家：商品破损了，我要求马上处理。\n系统：情绪升级，已转人工。",
            "priority": "high",
        },
        {
            "source": "DEGRADE",
            "customerId": "C001",
            "reason": "LLM_UNAVAILABLE",
            "userQuery": "订单 90001 的退款什么时候到账？",
            "transcript": "买家：订单 90001 的退款什么时候到账？\n系统：已转人工跟进。",
            "priority": "normal",
        },
    ]
    for item in ticket_seeds:
        response = session.post(TICKET + "/api/tickets", headers=ticket_headers, json=item, timeout=30)
        print("ticket", item["reason"], response.status_code)
        response.raise_for_status()

    summary = {
        "runId": run,
        "pendingRefundOrders": pending_orders,
        "refundConversations": refund_conversations,
        "pendingFeedbackId": pending_feedback,
        "readyFeedbackId": ready_feedback,
        "draftFeedbackId": draft_feedback,
        "draftRevisionId": draft_revision.get("id"),
        "effectiveFeedbackId": effective_feedback,
        "effectiveRevisionId": effective_revision.get("id"),
        "linkedConversationId": linked_id,
        "linkedTicketId": linked_ticket_id,
        "agentConversationId": f"web:{agent_visitor}",
    }
    (OUT / "seed-summary.json").write_text(
        json.dumps(summary, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print(json.dumps(summary, ensure_ascii=False))


if __name__ == "__main__":
    main()
