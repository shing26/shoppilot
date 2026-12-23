"""Real main-flow walkthrough + edge checks for item 262.

Runs against the local stack with isolated demo data seeded by
seed_aftercare_demo.py. Records PASS/FAIL per check, console/page errors, and
screenshots under docs/visual-align-262/walkthrough/.
"""

from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import requests
from playwright.sync_api import sync_playwright

sys.stdout.reconfigure(encoding="utf-8", errors="replace")
sys.stderr.reconfigure(encoding="utf-8", errors="replace")

OUT = Path(__file__).resolve().parent
WALK = OUT / "walkthrough"
WALK.mkdir(exist_ok=True)
BASE = "http://127.0.0.1:8082"
ROOT = Path(__file__).resolve().parents[2]
SEED = json.loads((OUT / "seed-summary.json").read_text(encoding="utf-8"))

results: list[dict[str, object]] = []
errors: list[str] = []


def check(name: str, ok: bool, detail: str = "") -> None:
    results.append({"name": name, "ok": bool(ok), "detail": detail})
    print(("PASS" if ok else "FAIL"), name, detail[:140])


def attach(page, label: str) -> None:
    page.on(
        "console",
        lambda msg: errors.append(f"[{label}] console: {msg.text}") if msg.type == "error" else None,
    )
    page.on("pageerror", lambda err: errors.append(f"[{label}] pageerror: {err}"))


def api_session() -> requests.Session:
    session = requests.Session()
    session.trust_env = False
    return session


def demo_agent_token(session: requests.Session) -> str:
    response = session.post(
        BASE + "/auth/demo-login",
        json={"tenantId": "T001", "role": "agent"},
        timeout=30,
    )
    response.raise_for_status()
    return response.json()["token"]


def buyer_token(session: requests.Session) -> str:
    response = session.post(
        BASE + "/auth/mock-token",
        json={"tenantId": "T001", "customerId": "C001"},
        timeout=30,
    )
    response.raise_for_status()
    return response.json()["token"]


def main() -> None:
    linked_order = SEED["pendingRefundOrders"][-1] if SEED.get("pendingRefundOrders") else "90002"
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)

        # ── 1. Home: dual entry + maintainer tools collapse/expand ───────────
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach(page, "home")
        page.goto(BASE + "/", wait_until="domcontentloaded")
        page.wait_for_selector("#maintainer-tools", timeout=15000)
        page.wait_for_timeout(800)
        tools_rect = page.locator("#maintainer-tools").bounding_box()
        check(
            "home.maintainer-tools-first-screen",
            bool(tools_rect) and tools_rect["y"] + tools_rect["height"] <= 800.5,
            str(tools_rect),
        )
        check(
            "home.dual-entry",
            page.get_by_role("link", name="进入买家服务").count() == 1
            and page.get_by_role("link", name="进入坐席工作台 →").count() == 1,
        )
        check("home.maintainer-collapsed", page.locator("#maintainer-tools").get_attribute("open") is None)
        page.locator("#maintainer-tools summary").click()
        page.wait_for_timeout(300)
        check(
            "home.maintainer-expanded",
            page.locator("#maintainer-tools").get_attribute("open") is not None
            and page.get_by_role("link", name="运行时观测台").count() == 1,
        )
        page.screenshot(path=str(WALK / "walk-home-tools.png"))
        page.close()

        # ── 2. Buyer: login gate, ask, citations, feedback, handoff, weak net ──
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach(page, "buyer")
        page.goto(BASE + "/buyer/?store=T001&guest=0", wait_until="domcontentloaded")
        page.wait_for_timeout(700)
        page.get_by_role("button", name="用买家账号登录").click()
        page.wait_for_timeout(300)
        check("buyer.login-gate", page.get_by_role("button", name="登录").count() == 1)
        page.goto(BASE + "/buyer/?store=T001", wait_until="domcontentloaded")
        page.wait_for_timeout(1400)
        if page.get_by_role("button", name="一键体验买家").count():
            page.get_by_role("button", name="一键体验买家").click()
            page.wait_for_timeout(1200)
        check("buyer.empty-welcome", "有什么可以帮你" in page.locator("body").inner_text())
        page.locator('input[aria-label="输入问题"]').fill("七天无理由怎么退")
        page.get_by_role("button", name="发送").click()
        page.wait_for_selector(".cite-chip", timeout=30000)
        page.wait_for_timeout(1000)
        service_rect = page.locator(".service-card").first.bounding_box()
        check(
            "buyer.service-card-first-screen",
            bool(service_rect) and service_rect["y"] + service_rect["height"] <= 800.5,
            str(service_rect),
        )
        check("buyer.answer-citations", page.locator(".cite-chip").count() > 0,
              f"chips={page.locator('.cite-chip').count()}")
        check(
            "buyer.rate-row",
            page.get_by_role("button", name="有用").count() == 1
            and page.get_by_role("button", name="没用").count() == 1
            and page.get_by_role("button", name="转人工", exact=True).count() == 1,
        )
        page.get_by_role("button", name="有用").click()
        page.wait_for_timeout(600)
        check("buyer.rate-up", "已记下：这条回答有用" in page.locator("body").inner_text())
        page.get_by_role("button", name="转人工", exact=True).click()
        page.wait_for_timeout(6500)
        body = page.locator("body").inner_text()
        check("buyer.handoff-ticket", "工单" in body, body[-200:].replace("\n", " | "))
        page.screenshot(path=str(WALK / "walk-buyer-handoff.png"))

        # weak network: 700ms latency, verify loading state and no crash
        cdp = page.context.new_cdp_session(page)
        cdp.send("Network.enable")
        cdp.send("Network.emulateNetworkConditions", {
            "offline": False, "latency": 700, "downloadThroughput": 200000, "uploadThroughput": 100000,
        })
        page.locator('input[aria-label="输入问题"]').fill("查一下订单 90001 的物流")
        page.get_by_role("button", name="发送").click()
        page.wait_for_timeout(300)
        check(
            "buyer.weak-network-loading",
            page.locator(".typing").count() > 0 or "正在回答" in page.locator("body").inner_text(),
        )
        page.wait_for_timeout(6000)
        page.screenshot(path=str(WALK / "walk-buyer-weak-network.png"))
        cdp.send("Network.emulateNetworkConditions", {
            "offline": False, "latency": 0, "downloadThroughput": -1, "uploadThroughput": -1,
        })
        page.close()

        # ── 3. Workspace: queue, refunds, conversations, knowledge, quality ──
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach(page, "workspace")
        page.goto(BASE + "/workspace/", wait_until="domcontentloaded")
        page.wait_for_timeout(700)
        page.get_by_role("button", name="一键体验坐席").click()
        page.wait_for_selector(".side-nav", timeout=15000)
        page.wait_for_selector(".ticket-card", timeout=15000)
        page.wait_for_timeout(1000)

        # Queue: empty state, claim, resolve
        page.locator(".side-nav .nav-item").filter(has_text="工单队列").click()
        page.wait_for_selector(".queue-pane", timeout=15000)
        page.wait_for_timeout(800)
        page.locator('input[aria-label="搜索工单"]').fill("不存在的关键词zzz")
        page.wait_for_timeout(400)
        check("queue.empty-state", "当前筛选下没有工单" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-queue-empty.png"))
        page.locator('input[aria-label="搜索工单"]').fill("")
        page.wait_for_timeout(400)
        page.locator(".ticket-card").first.click()
        page.wait_for_timeout(300)
        page.get_by_role("button", name="领取", exact=True).click()
        page.wait_for_timeout(1200)
        check(
            "queue.claim",
            "处理中" in page.locator(".detail-pane").inner_text()
            or page.get_by_role("button", name="释放", exact=True).count() == 1,
        )
        page.get_by_role("button", name="处理完成").click()
        page.wait_for_selector(".dialog", timeout=5000)
        page.locator(".dialog textarea").fill("已核实问题，按店铺政策处理并回复买家。")
        page.get_by_role("button", name="确认结单").click()
        page.wait_for_timeout(1500)
        check(
            "queue.resolve",
            "已处理完成" in page.locator("body").inner_text()
            or "当前筛选下没有工单" in page.locator("body").inner_text(),
        )
        page.screenshot(path=str(WALK / "walk-queue-resolved.png"))

        # Refunds: required note gate + approve, then reject the other real row
        page.locator(".side-nav .nav-item").filter(has_text="退款审核").click()
        page.wait_for_selector(".refund-page", timeout=15000)
        page.wait_for_selector(".refund-row", timeout=15000)
        page.wait_for_timeout(800)
        page.get_by_role("button", name="放行退款").click()
        page.wait_for_timeout(400)
        check("refund.note-required", "审核意见必填" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-refund-gate.png"))
        page.locator(".review-card textarea").fill("已核验订单归属与商品问题，同意放行。")
        page.get_by_role("button", name="放行退款").click()
        page.wait_for_selector(".dialog", timeout=5000)
        page.get_by_role("button", name="确认放行").click()
        page.wait_for_timeout(1800)
        check("refund.approve", "已放行" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-refund-approved.png"))

        page.get_by_role("button", name="驳回", exact=True).click()
        page.wait_for_timeout(400)
        check("refund.reject-note-required", "审核意见必填" in page.locator("body").inner_text())
        page.locator(".review-card textarea").fill("凭证不足，驳回并告知买家补充材料。")
        page.get_by_role("button", name="驳回", exact=True).click()
        page.wait_for_selector(".dialog", timeout=5000)
        page.get_by_role("button", name="确认驳回").click()
        page.wait_for_timeout(1800)
        check("refund.reject", "已驳回" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-refund-rejected.png"))

        # Conversations: linked ticket, order/destination, memory, takeover, delete
        page.locator(".side-nav .nav-item").filter(has_text="渠道会话").click()
        page.wait_for_selector(".conversation-page", timeout=15000)
        page.wait_for_selector(".conversation-card", timeout=15000)
        page.wait_for_timeout(1000)
        linked_card = page.locator(".conversation-card").filter(has_text="已落工单").first
        check("conversation.linked-card-present", linked_card.count() == 1)
        linked_card.evaluate("el => el.click()")
        page.wait_for_selector(".linked-ticket", timeout=15000)
        page.wait_for_selector(".memory-slot", timeout=15000)
        page.wait_for_timeout(900)
        detail_body = page.locator(".conversation-detail").inner_text()
        linked_text = page.locator(".linked-ticket").inner_text()
        facts_text = page.locator(".conv-facts").inner_text()
        status_text = page.locator(".detail-head .status-pill").inner_text()
        check("conversation.linked-ticket-card", "关联工单" in linked_text and "查看工单" in linked_text,
              linked_text.replace("\n", " ")[:120])
        check("conversation.status-landed", "已落工单" in status_text, status_text)
        check(
            "conversation.facts-order-destination",
            "90002" in facts_text and "转人工队列" in facts_text and "C001" not in facts_text,
            facts_text.replace("\n", " "),
        )
        check("conversation.headline-real-order", "订单 90002" in page.locator(".detail-title").inner_text(),
              page.locator(".detail-title").inner_text())
        body = page.locator("body").inner_text()
        check("conversation.memory-card", "会话记忆" in body and "较早对话" in body,
              body[body.find("会话记忆"):][:160].replace("\n", " | "))
        check("conversation.memory-slot", page.locator(".memory-slot").count() >= 4,
              f"slots={page.locator('.memory-slot').count()}")
        check("conversation.memory-slot-source", "业务查询" in page.locator(".slot-source").first.inner_text())

        check("conversation.takeover-button", page.get_by_role("button", name="接管会话").count() == 1)
        page.get_by_role("button", name="接管会话").click()
        page.wait_for_selector(".conversation-reply textarea", timeout=10000)
        page.wait_for_timeout(800)
        check(
            "conversation.takeover-state",
            page.get_by_role("button", name="释放回助手").count() == 1
            and page.locator(".conversation-reply textarea").is_visible(),
        )
        page.locator(".conversation-reply textarea").fill("已核实订单 90002 的售后进度，稍后同步结论。")
        page.get_by_role("button", name="记入会话").click()
        page.wait_for_timeout(1200)
        check("conversation.reply-recorded", "已记入会话" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-conversation-takeover.png"))
        page.get_by_role("button", name="释放回助手").click()
        page.wait_for_timeout(1200)
        check("conversation.release", page.get_by_role("button", name="接管会话").count() == 1)

        page.get_by_role("button", name="删除摘要").click()
        page.wait_for_timeout(300)
        check(
            "conversation.delete-confirm",
            "删除后会话可继续" in page.locator("body").inner_text()
            and page.get_by_role("button", name="确认删除").count() == 1,
        )
        page.screenshot(path=str(WALK / "walk-conversation-memory.png"))
        page.get_by_role("button", name="取消").click()
        page.wait_for_timeout(300)
        check(
            "conversation.delete-cancel",
            page.locator(".memory-summary").count() == 1
            and page.get_by_role("button", name="确认删除").count() == 0,
        )
        page.get_by_role("button", name="删除摘要").click()
        page.wait_for_timeout(300)
        page.get_by_role("button", name="确认删除").click()
        page.wait_for_timeout(1200)
        check(
            "conversation.delete-confirmed",
            "摘要与槽位已删除" in page.locator(".memory-card").inner_text()
            and page.locator(".memory-slot").count() == 0,
        )
        page.locator('input[aria-label="搜索会话"]').fill("不存在的关键词zzz")
        page.wait_for_timeout(400)
        check("conversation.empty-state", "还没有渠道会话" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-conversations-empty.png"))
        page.locator('input[aria-label="搜索会话"]').fill("")
        page.wait_for_timeout(300)

        # Knowledge: detail card blocks, then review -> attach -> file -> publish
        page.locator(".side-nav .nav-item").filter(has_text="知识飞轮").click()
        page.wait_for_selector(".kb", timeout=15000)
        page.wait_for_selector(".detail-card", timeout=15000)
        page.wait_for_timeout(1000)
        detail = page.locator(".detail-card")
        check("knowledge.detail-original-answer", detail.locator(".answer-box").count() == 1
              and "原回答" in detail.locator(".answer-box").inner_text())
        check("knowledge.detail-gap-red", detail.locator(".gap-line").count() == 1)
        check("knowledge.detail-clause-chips", detail.locator(".clause-chip").count() > 0,
              f"chips={detail.locator('.clause-chip').count()}")
        check("knowledge.detail-publish-button",
              detail.get_by_role("button", name="发布并生效").count() == 1)
        before_reviewed = page.locator(".reviewed-panel .row").count()
        page.get_by_role("button", name="标为已复核").first.click()
        page.wait_for_timeout(1600)
        check("knowledge.review", page.locator(".reviewed-panel .row").count() > before_reviewed)
        page.get_by_role("button", name="给这条附稿").first.click()
        page.wait_for_timeout(500)
        draft_title = f"生鲜坏果理赔凭证清单 {SEED['runId']}"
        page.locator(".draft-form input[type=text]").fill(draft_title)
        page.locator(".draft-form textarea").fill(
            "生鲜坏果需在签收后 48 小时内拍照留档，并随工单提交凭证；金额按政策条款核定，涉资退款经人工审核后放行。"
        )
        page.get_by_role("button", name="提交草稿").click()
        page.wait_for_timeout(1800)
        check("knowledge.file", draft_title in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-knowledge-filed.png"))
        publish = page.locator(".revision-card").filter(has_text=draft_title).get_by_role(
            "button", name="发布并生效"
        )
        if publish.count():
            publish.first.click()
            page.wait_for_selector(".dialog", timeout=5000)
            page.get_by_role("button", name="确认发布").click()
            page.wait_for_selector(".dialog", state="detached", timeout=60000)
            for _ in range(90):
                card = page.locator(".revision-card").filter(has_text=draft_title)
                if card.count() and "已生效" in card.first.inner_text():
                    break
                page.wait_for_timeout(2000)
            card = page.locator(".revision-card").filter(has_text=draft_title)
            check("knowledge.publish", card.count() > 0 and "已生效" in card.first.inner_text())
        else:
            check("knowledge.publish", False, "publish button not found")
        page.screenshot(path=str(WALK / "walk-knowledge-published.png"))

        # Quality: refresh + read-only + human labels
        page.locator(".side-nav .nav-item").filter(has_text="编排质量").click()
        page.wait_for_selector(".quality-panel", timeout=15000)
        page.wait_for_timeout(800)
        page.get_by_role("button", name="刷新报表").click()
        page.wait_for_timeout(1200)
        body = page.locator("body").inner_text()
        check("quality.tool-risk", "工具风险面" in body and "退款申请" in body and "订单查询" in body)
        risk_chips = {text.strip() for text in page.locator(".risk-table-wrap .risk-chip").all_inner_texts()}
        check("quality.risk-human", bool(risk_chips) and risk_chips <= {"低", "中", "高", "—"}, str(sorted(risk_chips)))
        check(
            "quality.no-internal-enums",
            not any(token in body for token in (
                "MONEY_WRITE", "READ_ONLY", "LOW_RISK_WRITE", "IRREVERSIBLE_WRITE", "AFTER_SALES", "PRE_SALES",
                "APPLY_REFUND", "QUERY_ORDER_DETAIL", "QUERY_LOGISTICS", "MODIFY_DELIVERY_ADDRESS",
            )),
        )
        check("quality.audit", "最近坐席动作" in body and "次" in body)
        check(
            "quality.readonly",
            page.get_by_role("button", name="刷新报表").count() == 1
            and page.get_by_role("button", name="放行退款").count() == 0,
        )
        page.screenshot(path=str(WALK / "walk-quality.png"))

        # ── 4. State board (one board, both states) + agent denial ───────────
        page.goto(BASE + "/workspace/?board=state", wait_until="domcontentloaded")
        page.wait_for_selector(".state-board", timeout=15000)
        page.wait_for_selector('.denied-proof[data-status="403"]', timeout=15000)
        page.wait_for_timeout(400)
        board_text = page.locator(".state-board").inner_text()
        active_nav = page.locator(".board-shell .nav-item.active").all_inner_texts()
        check("state.board-title", "状态板" in board_text and "买家登录门 · 坐席无权拒绝态" in board_text
              and "演示数据" in board_text)
        check("state.operations-highlight", any("运营" in text for text in active_nav), str(active_nav))
        check("state.capabilities-note", "capabilities" in page.locator(".board-shell .nav-foot").inner_text())
        check("state.real-403", "403" in page.locator('.denied-proof[data-status="403"]').inner_text()
              and "role.denied" in page.locator('.denied-proof[data-status="403"]').inner_text())
        check("state.denied-note", "买家的 403 与坐席的 403 不是同一句话" in board_text)
        page.screenshot(path=str(WALK / "walk-state-board.png"))

        page.goto(BASE + "/workspace/?view=operations", wait_until="domcontentloaded")
        page.wait_for_timeout(1200)
        check("permission.agent-403", "这个账号不能访问「运营」" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-agent-403.png"))
        page.close()

        # ── 5. API boundaries: agent 403, buyer 403, memory deleted state ────
        session = api_session()
        agent_token = demo_agent_token(session)
        agent_headers = {"Authorization": f"Bearer {agent_token}"}
        tickets = session.get(BASE + "/api/v1/support/ops/tickets", headers=agent_headers, timeout=30)
        check("permission.agent-tickets-200", tickets.status_code == 200, f"status={tickets.status_code}")
        operations = session.get(BASE + "/api/v1/support/ops/operations/summary", headers=agent_headers, timeout=30)
        check(
            "permission.agent-operations-403",
            operations.status_code == 403 and "role.denied" in operations.text,
            f"status={operations.status_code} body={operations.text[:120]}",
        )

        buyer = {"Authorization": f"Bearer {buyer_token(session)}"}
        r = session.get(BASE + "/api/v1/support/ops/tickets", headers=buyer, timeout=30)
        check("permission.buyer-403", r.status_code == 403, f"status={r.status_code} body={r.text[:120]}")
        r2 = session.get(
            BASE + f"/api/v1/support/ops/memory/{SEED['linkedConversationId']}",
            headers=buyer,
            params={"customerId": "C001"},
            timeout=30,
        )
        check("permission.buyer-memory-403", r2.status_code == 403, f"status={r2.status_code}")
        memory = session.get(
            BASE + f"/api/v1/support/ops/memory/{SEED['linkedConversationId']}",
            headers=agent_headers,
            params={"customerId": "C001"},
            timeout=30,
        )
        check(
            "conversation.memory-deleted-api",
            memory.status_code == 200 and memory.json().get("deleted") is True,
            f"status={memory.status_code} deleted={memory.json().get('deleted') if memory.ok else None}",
        )

        browser.close()

    (OUT / "walkthrough-log.json").write_text(
        json.dumps({"runId": SEED.get("runId"), "results": results, "errors": errors}, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    failed = [r for r in results if not r["ok"]]
    print(f"checks: {len(results)} passed={len(results) - len(failed)} failed={len(failed)}")
    print("errors:", len(errors))
    for e in errors:
        print(" ", e)


if __name__ == "__main__":
    main()
