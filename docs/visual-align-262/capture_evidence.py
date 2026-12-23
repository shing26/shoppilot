"""Capture real 1280x800 first-screen evidence for item 262.

Runs against the local stack (gateway :8082) with the isolated demo data seeded
by seed_aftercare_demo.py. Writes implementation screenshots plus a JSON log of
console/page errors, first-screen geometry, and P1 contract checks.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

from PIL import Image
from playwright.sync_api import sync_playwright

OUT = Path(__file__).resolve().parent
BASE = "http://127.0.0.1:8082"
SHOTS = OUT / "shots"
SHOTS.mkdir(exist_ok=True)
SEED = json.loads((OUT / "seed-summary.json").read_text(encoding="utf-8"))

checks: list[dict[str, object]] = []
rects: dict[str, dict[str, float] | None] = {}
notes: dict[str, str] = {}
errors: list[str] = []


def check(name: str, ok: bool, detail: str = "") -> None:
    checks.append({"name": name, "ok": bool(ok), "detail": detail})
    print(("PASS" if ok else "FAIL"), name, detail[:160])


def attach_errors(page, label: str) -> None:
    page.on(
        "console",
        lambda msg: errors.append(f"[{label}] console: {msg.text}") if msg.type == "error" else None,
    )
    page.on("pageerror", lambda err: errors.append(f"[{label}] pageerror: {err}"))


def box(page, selector: str):
    locator = page.locator(selector).first
    if not locator.count():
        return None
    return locator.bounding_box()


def record_rect(key: str, page, selector: str):
    rect = box(page, selector)
    rects[key] = (
        None
        if rect is None
        else {k: round(float(v), 2) for k, v in rect.items()}
    )
    return rect


def within_first_screen(rect, height: float = 800) -> bool:
    return bool(rect) and rect["y"] >= 0 and rect["y"] + rect["height"] <= height + 0.5


def main() -> None:
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)

        # ── 1. Home ───────────────────────────────────────────────────────────
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach_errors(page, "home")
        page.goto(BASE + "/", wait_until="domcontentloaded")
        page.wait_for_selector("#maintainer-tools", timeout=15000)
        page.wait_for_timeout(900)
        page.screenshot(path=str(SHOTS / "impl-home.png"))
        tools_rect = record_rect("home.maintainerTools", page, "#maintainer-tools")
        check("home.maintainer-tools-first-screen", within_first_screen(tools_rect), str(rects["home.maintainerTools"]))
        check("home.maintainer-tools-collapsed", page.locator("#maintainer-tools").get_attribute("open") is None)
        store_count = page.locator(".stores .store").count()
        check("home.four-store-chips", store_count >= 4, f"stores={store_count}")
        check(
            "home.dual-entry",
            page.get_by_role("link", name="进入买家服务").count() == 1
            and page.get_by_role("link", name="进入坐席工作台 →").count() == 1,
        )
        notes["home"] = page.locator("body").inner_text()[:300].replace("\n", " | ")
        page.close()

        # ── 2. Buyer service ──────────────────────────────────────────────────
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach_errors(page, "buyer")
        page.goto(BASE + "/buyer/?store=T001", wait_until="domcontentloaded")
        page.wait_for_timeout(1300)
        if page.get_by_role("button", name="一键体验买家").count():
            page.get_by_role("button", name="一键体验买家").click()
            page.wait_for_timeout(1300)
        page.wait_for_selector('input[aria-label="输入问题"]', timeout=15000)
        page.locator('input[aria-label="输入问题"]').fill("七天无理由怎么退")
        page.get_by_role("button", name="发送").click()
        page.wait_for_selector(".cite-chip", timeout=30000)
        page.wait_for_timeout(1200)
        page.evaluate("() => window.scrollTo(0, 0)")
        page.screenshot(path=str(SHOTS / "impl-buyer.png"))
        service_rect = record_rect("buyer.serviceCard", page, ".service-card")
        record_rect("buyer.aftercareProgress", page, ".aftercare-progress")
        record_rect("buyer.orderCard", page, ".order-card")
        check("buyer.service-card-first-screen", within_first_screen(service_rect), str(rects["buyer.serviceCard"]))
        check("buyer.citations", page.locator(".cite-chip").count() > 0, f"chips={page.locator('.cite-chip').count()}")
        buyer_text = page.locator("body").inner_text()
        check("buyer.execution-steps", "识别意图" in buyer_text or page.locator(".server-steps li").count() > 0)
        check("buyer.rate-row", "有用" in buyer_text and "没用" in buyer_text and "转人工" in buyer_text)
        notes["buyer"] = buyer_text[:500].replace("\n", " | ")
        page.close()

        # ── 3–7. Workspace pages ──────────────────────────────────────────────
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach_errors(page, "workspace")
        page.goto(BASE + "/workspace/", wait_until="domcontentloaded")
        page.wait_for_timeout(700)
        page.get_by_role("button", name="一键体验坐席").click()
        page.wait_for_selector(".side-nav", timeout=15000)
        page.wait_for_selector(".ticket-card", timeout=15000)
        page.wait_for_timeout(1200)

        # Queue
        page.locator(".side-nav .nav-item").filter(has_text="工单队列").click()
        page.wait_for_selector(".queue-pane", timeout=15000)
        page.wait_for_timeout(1000)
        page.evaluate("() => { const w = document.querySelector('.work-area'); if (w) w.scrollTop = 0 }")
        page.screenshot(path=str(SHOTS / "impl-queue.png"))
        notes["queue"] = page.locator("body").inner_text()[:500].replace("\n", " | ")

        # Refunds
        page.locator(".side-nav .nav-item").filter(has_text="退款审核").click()
        page.wait_for_selector(".refund-page", timeout=15000)
        page.wait_for_selector(".refund-row", timeout=15000)
        page.wait_for_timeout(800)
        page.evaluate("() => { const w = document.querySelector('.work-area'); if (w) w.scrollTop = 0 }")
        page.screenshot(path=str(SHOTS / "impl-refunds.png"))
        record_rect("refunds.queueNote", page, ".queue-note")
        record_rect("refunds.reviewRecord", page, ".review-record")
        record_rect("refunds.reviewActions", page, ".review-actions")
        check("refunds.queue-note-first-screen", within_first_screen(box(page, ".queue-note")), str(rects["refunds.queueNote"]))
        check("refunds.review-record-first-screen", within_first_screen(box(page, ".review-record")), str(rects["refunds.reviewRecord"]))
        refund_text = page.locator("body").inner_text()
        check("refunds.note-required-label", "审核意见" in refund_text and "必填" in refund_text)
        check("refunds.receipt-note", "本次会话回执" in refund_text)
        notes["refunds"] = refund_text[:500].replace("\n", " | ")

        # Conversations
        page.locator(".side-nav .nav-item").filter(has_text="渠道会话").click()
        page.wait_for_selector(".conversation-page", timeout=15000)
        page.wait_for_selector(".conversation-card", timeout=15000)
        page.wait_for_timeout(900)
        # Select the seeded conversation with a linked ticket (first card is newest, but be explicit).
        linked_card = page.locator(".conversation-card").filter(has_text="已落工单").first
        if linked_card.count():
            linked_card.evaluate("el => el.click()")
        page.wait_for_selector(".linked-ticket", timeout=15000)
        page.wait_for_selector(".memory-slot", timeout=15000)
        page.wait_for_timeout(900)
        page.evaluate("() => { const w = document.querySelector('.work-area'); if (w) w.scrollTop = 0 }")
        page.screenshot(path=str(SHOTS / "impl-conversations.png"))
        record_rect("conversations.transcript", page, ".transcript-box")
        record_rect("conversations.linkedTicket", page, ".linked-ticket")
        record_rect("conversations.facts", page, ".conv-facts")
        record_rect("conversations.memoryCard", page, ".memory-card")
        check("conversations.linked-ticket-first-screen", within_first_screen(box(page, ".linked-ticket")), str(rects["conversations.linkedTicket"]))
        check("conversations.facts-first-screen", within_first_screen(box(page, ".conv-facts")), str(rects["conversations.facts"]))
        detail_title = page.locator(".detail-title").inner_text()
        check("conversations.order-in-headline", "订单 90002" in detail_title, detail_title)
        check("conversations.destination-derived", "转人工队列" in detail_title, detail_title)
        facts = page.locator(".conv-facts").inner_text()
        check("conversations.facts-order-not-customer", "90002" in facts and "C001" not in facts, facts.replace("\n", " "))
        linked_text = page.locator(".linked-ticket").inner_text()
        check(
            "conversations.linked-ticket-real",
            SEED["linkedTicketId"][-6:] in linked_text or "已转人工" in page.locator(".conversation-card.active").inner_text(),
            linked_text.replace("\n", " "),
        )
        check(
            "conversations.status-chip-landed",
            "已落工单" in page.locator(".detail-head .status-pill").inner_text(),
            page.locator(".detail-head .status-pill").inner_text(),
        )
        slots = page.locator(".memory-slot").count()
        memory_text = page.locator(".memory-card").inner_text()
        check("conversations.memory-card-preserved", "较早对话" in memory_text and slots >= 4, f"slots={slots}")
        check("conversations.memory-slot-source", page.locator(".slot-source").count() > 0)
        notes["conversations"] = page.locator(".conversation-detail").inner_text()[:500].replace("\n", " | ")

        # Knowledge
        page.locator(".side-nav .nav-item").filter(has_text="知识飞轮").click()
        page.wait_for_selector(".kb", timeout=15000)
        page.wait_for_selector(f"#feedback-row-{SEED['draftFeedbackId']}", timeout=15000)
        page.wait_for_selector(".detail-card", timeout=15000)
        page.wait_for_timeout(700)
        draft_row = page.locator(f"#feedback-row-{SEED['draftFeedbackId']}").first
        if draft_row.count():
            draft_row.evaluate("el => el.click()")
        page.wait_for_selector(".detail-card .draft-title", timeout=10000)
        page.wait_for_timeout(700)
        page.evaluate("() => { const w = document.querySelector('.work-area'); if (w) w.scrollTop = 0 }")
        page.screenshot(path=str(SHOTS / "impl-knowledge.png"))
        record_rect("knowledge.detailCard", page, ".detail-card")
        record_rect("knowledge.answerBox", page, ".detail-card .answer-box")
        record_rect("knowledge.draftBox", page, ".detail-card .draft-box")
        record_rect("knowledge.clauseBox", page, ".detail-card .clause-box")
        record_rect("knowledge.detailActions", page, ".detail-card .detail-actions")
        record_rect("knowledge.closeLoop", page, ".detail-card .close-loop")
        detail_text = page.locator(".detail-card").inner_text()
        check("knowledge.original-answer-box", "原回答" in detail_text and page.locator(".detail-card .answer-box").count() == 1)
        check("knowledge.gap-red-line", page.locator(".detail-card .gap-line").count() == 1
              and "缺口" in page.locator(".detail-card .gap-line").inner_text())
        clause_count = page.locator(".detail-card .clause-chip").count()
        check("knowledge.clause-chips", clause_count > 0, f"chips={clause_count}")
        check("knowledge.draft-in-detail", "七天无理由退货运费口径" in page.locator(".detail-card .draft-box").inner_text())
        check("knowledge.publish-in-first-screen",
              within_first_screen(box(page, ".detail-card .detail-actions")),
              str(rects["knowledge.detailActions"]))
        check("knowledge.closed-loop-visible",
              within_first_screen(box(page, ".detail-card .close-loop")),
              str(rects["knowledge.closeLoop"]))
        notes["knowledge"] = detail_text[:500].replace("\n", " | ")

        # Quality
        page.locator(".side-nav .nav-item").filter(has_text="编排质量").click()
        page.wait_for_selector(".quality-panel", timeout=15000)
        page.wait_for_timeout(1300)
        page.evaluate("() => { const w = document.querySelector('.work-area'); if (w) w.scrollTop = 0 }")
        page.screenshot(path=str(SHOTS / "impl-quality.png"))
        risk_chips = page.locator(".risk-table-wrap .risk-chip").all_inner_texts()
        risk_texts = {text.strip() for text in risk_chips}
        quality_text = page.locator(".quality-panel").inner_text()
        check("quality.risk-chips-human", bool(risk_chips) and risk_texts <= {"低", "中", "高", "—"}, str(sorted(risk_texts)))
        internal = [token for token in ("MONEY_WRITE", "READ_ONLY", "LOW_RISK_WRITE", "IRREVERSIBLE_WRITE", "AFTER_SALES", "PRE_SALES") if token in quality_text]
        check("quality.no-internal-enums", not internal, str(internal))
        notes["quality"] = quality_text[:500].replace("\n", " | ")
        page.close()

        # ── 8. State board (one board, both states) ───────────────────────────
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach_errors(page, "state")
        page.goto(BASE + "/workspace/?board=state", wait_until="domcontentloaded")
        page.wait_for_selector(".state-board", timeout=15000)
        page.wait_for_selector('.denied-proof[data-status="403"]', timeout=15000)
        page.wait_for_timeout(500)
        page.screenshot(path=str(SHOTS / "impl-state.png"))
        record_rect("state.boardHead", page, ".board-head")
        record_rect("state.boardShell", page, ".board-shell")
        record_rect("state.sideNav", page, ".board-shell .side-nav")
        record_rect("state.navFoot", page, ".board-shell .nav-foot")
        record_rect("state.deniedCard", page, ".denied-card")
        board_text = page.locator(".state-board").inner_text()
        check("state.board-title-line", "状态板" in board_text and "买家登录门 · 坐席无权拒绝态" in board_text and "演示数据" in board_text)
        check("state.buyer-gate-left", page.locator(".gate-card").count() == 1 and "订单、政策与售后" in page.locator(".gate-card").inner_text())
        active_nav = page.locator(".board-shell .nav-item.active").all_inner_texts()
        check("state.operations-highlighted", any("运营" in text for text in active_nav), str(active_nav))
        foot_text = page.locator(".board-shell .nav-foot").inner_text()
        check("state.capabilities-note", "capabilities" in foot_text, foot_text.replace("\n", " "))
        side_nav_rect = box(page, ".board-shell .side-nav")
        check("state.shell-side-nav-visible", bool(side_nav_rect) and side_nav_rect["width"] >= 150, str(rects["state.sideNav"]))
        proof = page.locator('.denied-proof[data-status="403"]').inner_text()
        check("state.real-403-proof", "403" in proof, proof)
        check("state.denied-title", "这个账号不能访问「运营」" in board_text)
        check("state.denied-note", "买家的 403 与坐席的 403 不是同一句话" in board_text)
        notes["state"] = page.locator(".state-board").inner_text()[:500].replace("\n", " | ")
        page.close()

        browser.close()

    # Keep the two half-board files current as crops of the real 1280x800 capture.
    board = Image.open(SHOTS / "impl-state.png").convert("RGB")
    board.crop((0, 0, 640, 800)).save(SHOTS / "state-buyer-login.png")
    board.crop((640, 0, 1280, 800)).save(SHOTS / "state-agent-403.png")

    failed = [item for item in checks if not item["ok"]]
    payload = {
        "runId": SEED.get("runId"),
        "errors": errors,
        "consoleErrorCount": len(errors),
        "pageErrorCount": 0,
        "checks": checks,
        "failed": len(failed),
        "rects": rects,
        "notes": notes,
    }
    (OUT / "capture-log.json").write_text(
        json.dumps(payload, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print(f"checks={len(checks)} passed={len(checks) - len(failed)} failed={len(failed)} errors={len(errors)}")
    for item in failed:
        print("FAILED:", item["name"], item["detail"])
    for err in errors:
        print("ERROR:", err)
    if failed or errors:
        sys.exit(1)


if __name__ == "__main__":
    main()
