"""Seed isolated local demo data for the item 262 visual evidence run.

The script only talks to the local stack. It calls the same public/demo APIs the
application uses; it does not write production fixtures or alter backend rules.
"""

from __future__ import annotations

import json
import time
from pathlib import Path

import requests


ROOT = Path(__file__).resolve().parents[2]
BASE = "http://127.0.0.1:8082"
BIZ = "http://127.0.0.1:8091"
TICKET = "http://127.0.0.1:8092"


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

    def chat(query: str, conversation_id: str, idempotency: str):
        response = session.post(
            BASE + "/api/v1/support/chat",
            headers={**buyer_headers, "X-Conversation-Id": conversation_id},
            json={"query": query, "idempotencyToken": idempotency},
            timeout=180,
        )
        print("chat", conversation_id, response.status_code, json_body(response).get("intent"))
        response.raise_for_status()
        return json_body(response)

    def pending_refunds():
        response = session.get(
            BASE + "/api/v1/support/ops/refunds/pending",
            headers=agent_headers,
            timeout=30,
        )
        response.raise_for_status()
        return response.json()

    # One completed approval gives the refunds page a real "today handled" row;
    # the other request stays pending for the first-screen detail panel.
    chat("订单 90002 我要申请退款，商品有质量问题", "demo262-refund-90002", "demo262-refund-90002")
    time.sleep(1)
    row = next((item for item in pending_refunds() if item.get("orderNo") == "90002"), None)
    if row:
        reviewed = session.post(
            BASE + f"/api/v1/support/ops/refunds/{row['refundId']}/review",
            headers=agent_headers,
            json={
                "decision": "APPROVE",
                "note": "已核验订单归属与商品问题，同意放行。",
            },
            timeout=60,
        )
        print("refund approve", reviewed.status_code, row["refundId"])
        reviewed.raise_for_status()

    chat("订单 90001 我要申请退款，商品有质量问题", "demo262-refund-90001", "demo262-refund-90001")
    time.sleep(1)
    print(
        "pending refunds",
        [(item.get("orderNo"), item.get("status")) for item in pending_refunds()],
    )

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
        return json_body(response)

    def review(feedback_id: str) -> None:
        response = session.patch(
            BASE + f"/api/v1/support/ops/feedback/{feedback_id}/review",
            headers=agent_headers,
            json={"note": "已确认问题范围，进入附稿。"},
            timeout=30,
        )
        print("feedback review", feedback_id, response.status_code)
        response.raise_for_status()

    def file_revision(feedback_id: str, title: str, body: str) -> dict:
        response = session.post(
            BASE + f"/api/v1/support/ops/feedback/{feedback_id}/revision",
            headers=agent_headers,
            json={
                "title": title,
                "body": body,
                "intent": "POLICY_RETURN",
                "domain": "ECOMMERCE",
                "scope": "SHOP",
            },
            timeout=30,
        )
        print("revision file", feedback_id, response.status_code)
        response.raise_for_status()
        return json_body(response)

    pending_feedback = feedback(
        "demo262-knowledge-pending",
        "回答没有说明生鲜签收后多久可以申请理赔。",
    )
    ready = feedback(
        "demo262-knowledge-ready",
        "生鲜坏果理赔缺少凭证清单，买家不知道需要先拍照留档。",
    )
    review(ready["feedbackId"])
    d = feedback("demo262-knowledge-draft", "退货政策没有说明运费承担方。")
    review(d["feedbackId"])
    draft = file_revision(
        d["feedbackId"],
        "七天无理由退货运费口径",
        "本店七天无理由退货由买家承担退回运费；质量问题或错发漏发由店铺承担，需在签收后 48 小时内提交凭证。",
    )
    e = feedback("demo262-knowledge-effective", "换货政策缺少时效说明。")
    review(e["feedbackId"])
    effective = file_revision(
        e["feedbackId"],
        "换货申请时效补充",
        "签收后 7 个自然日内可提交换货申请；生鲜类商品请在签收后 6 小时内联系客服并上传问题凭证。",
    )
    pub = session.post(
        BASE + f"/api/v1/support/ops/knowledge/revisions/{effective['id']}/publish",
        headers=agent_headers,
        timeout=300,
    )
    print("revision publish", pub.status_code, effective["id"])
    if not pub.ok:
        print("publish body", pub.text[:500])

    widget_headers = {"X-Widget-Key": "demo-widget-key"}
    widget_messages = [
        ("demo262-channel-bot", "订单 90001 的退款进度怎么查？"),
        ("demo262-channel-agent", "订单 90002 的退款为什么还没到账？"),
    ]
    for visitor, message in widget_messages:
        response = session.post(
            BASE + "/api/v1/widget/chat",
            headers=widget_headers,
            json={"visitorId": visitor, "message": message},
            timeout=180,
        )
        print("widget", visitor, response.status_code)
        response.raise_for_status()

    takeover = session.post(
        BASE + "/api/v1/support/ops/channel-conversations/web:demo262-channel-agent/takeover",
        headers=agent_headers,
        timeout=30,
    )
    print("conversation takeover", takeover.status_code)
    if takeover.ok:
        reply = session.post(
            BASE + "/api/v1/support/ops/channel-conversations/web:demo262-channel-agent/reply",
            headers=agent_headers,
            json={"text": "已为您核对，退款审核已通过，到账由支付渠道处理，请留意原支付账户。"},
            timeout=30,
        )
        print("conversation reply", reply.status_code)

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
            "reason": "LLM_TIMEOUT",
            "userQuery": "订单 90001 的退款什么时候到账？",
            "transcript": "买家：订单 90001 的退款什么时候到账？\n系统：已转人工跟进。",
            "priority": "normal",
        },
        {
            "source": "DEGRADE",
            "customerId": "C001",
            "reason": "EMOTION_ESCALATION",
            "userQuery": "商品破损了，我要求马上处理。",
            "transcript": "买家：商品破损了，我要求马上处理。\n系统：情绪升级，已转人工。",
            "priority": "high",
        },
    ]
    for item in ticket_seeds:
        response = session.post(TICKET + "/api/tickets", headers=ticket_headers, json=item, timeout=30)
        print("ticket", item["reason"], response.status_code)
        response.raise_for_status()

    summary = {
        "pending_refunds": len(pending_refunds()),
        "pending_feedback": pending_feedback.get("feedbackId"),
        "draft_revision": draft.get("id"),
        "effective_revision": effective.get("id"),
    }
    print(json.dumps(summary, ensure_ascii=False))


if __name__ == "__main__":
    main()
