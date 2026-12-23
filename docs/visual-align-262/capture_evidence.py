"""Capture real 1280x800 first-screen evidence for item 262.

Runs against the local stack (gateway :8082) with the isolated demo data seeded
by seed_aftercare_demo.py. Writes implementation screenshots, state-board
halves, and a JSON log of console/page errors.
"""

from __future__ import annotations

import json
from pathlib import Path

from playwright.sync_api import sync_playwright

OUT = Path(__file__).resolve().parent
BASE = "http://127.0.0.1:8082"
SHOTS = OUT / "shots"
SHOTS.mkdir(exist_ok=True)


def attach_errors(page, errors: list[str], label: str) -> None:
    page.on(
        "console",
        lambda msg: errors.append(f"[{label}] console: {msg.text}") if msg.type == "error" else None,
    )
    page.on("pageerror", lambda err: errors.append(f"[{label}] pageerror: {err}"))


def main() -> None:
    errors: list[str] = []
    notes: dict[str, str] = {}
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)

        # 1. Home
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach_errors(page, errors, "home")
        page.goto(BASE + "/", wait_until="domcontentloaded")
        page.wait_for_timeout(600)
        page.screenshot(path=str(SHOTS / "impl-home.png"))
        notes["home"] = page.locator("body").inner_text()[:300].replace("\n", " | ")
        page.close()

        # 2. Buyer login gate (state board left half) + buyer chat
        page = browser.new_page(viewport={"width": 640, "height": 800})
        attach_errors(page, errors, "buyer-login")
        page.goto(BASE + "/buyer/?store=T001&guest=0", wait_until="domcontentloaded")
        page.wait_for_timeout(800)
        reveal = page.get_by_role("button", name="用买家账号登录")
        if reveal.count():
            reveal.click()
            page.wait_for_timeout(400)
        page.screenshot(path=str(SHOTS / "state-buyer-login.png"))
        notes["buyer-login"] = page.locator("body").inner_text()[:300].replace("\n", " | ")
        page.close()

        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach_errors(page, errors, "buyer")
        page.goto(BASE + "/buyer/?store=T001", wait_until="domcontentloaded")
        page.wait_for_timeout(1500)
        if page.get_by_role("button", name="一键体验买家").count():
            page.get_by_role("button", name="一键体验买家").click()
            page.wait_for_timeout(1200)
        page.locator('input[aria-label="输入问题"]').fill("七天无理由怎么退")
        page.get_by_role("button", name="发送").click()
        page.wait_for_timeout(7000)
        page.screenshot(path=str(SHOTS / "impl-buyer.png"))
        notes["buyer"] = page.locator("body").inner_text()[:500].replace("\n", " | ")
        page.close()

        # 3-7. Workspace pages
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach_errors(page, errors, "workspace")
        page.goto(BASE + "/workspace/", wait_until="domcontentloaded")
        page.wait_for_timeout(600)
        page.get_by_role("button", name="一键体验坐席").click()
        page.wait_for_selector(".side-nav", timeout=15000)
        page.wait_for_timeout(1200)

        pages = [
            ("queue", "工单队列", ".queue-pane", "impl-queue.png"),
            ("refunds", "退款审核", ".refund-page", "impl-refunds.png"),
            ("conversations", "渠道会话", ".conversation-page", "impl-conversations.png"),
            ("knowledge", "知识飞轮", ".kb", "impl-knowledge.png"),
            ("quality", "编排质量", ".quality-panel", "impl-quality.png"),
        ]
        for key, label, selector, filename in pages:
            page.locator(".side-nav .nav-item").filter(has_text=label).click()
            page.wait_for_selector(selector, timeout=15000)
            page.wait_for_timeout(1500)
            if key == "knowledge":
                attach = page.get_by_role("button", name="给这条附稿")
                if attach.count():
                    attach.first.click()
                    page.wait_for_timeout(600)
            page.screenshot(path=str(SHOTS / filename))
            notes[key] = page.locator("body").inner_text()[:500].replace("\n", " | ")
        page.close()

        # 8. Agent 403 state (right half of state board)
        page = browser.new_page(viewport={"width": 640, "height": 800})
        attach_errors(page, errors, "agent-403")
        page.goto(BASE + "/workspace/", wait_until="domcontentloaded")
        page.wait_for_timeout(600)
        if page.get_by_role("button", name="一键体验坐席").count():
            page.get_by_role("button", name="一键体验坐席").click()
            page.wait_for_selector(".side-nav", timeout=15000)
        page.goto(BASE + "/workspace/?view=operations", wait_until="domcontentloaded")
        page.wait_for_timeout(1200)
        page.screenshot(path=str(SHOTS / "state-agent-403.png"))
        notes["agent-403"] = page.locator("body").inner_text()[:400].replace("\n", " | ")
        page.close()

        browser.close()

    (OUT / "capture-log.json").write_text(
        json.dumps({"errors": errors, "notes": notes}, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print("errors:", len(errors))
    for e in errors:
        print(" ", e)
    for k, v in notes.items():
        print(k, "=>", v[:160])


if __name__ == "__main__":
    main()

