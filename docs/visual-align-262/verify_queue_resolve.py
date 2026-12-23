"""Targeted re-check for the queue resolve label (已处理完成)."""

import json
from pathlib import Path

from playwright.sync_api import sync_playwright

OUT = Path(__file__).resolve().parent
BASE = "http://127.0.0.1:8082"

with sync_playwright() as p:
    browser = p.chromium.launch(headless=True)
    page = browser.new_page(viewport={"width": 1280, "height": 800})
    page.goto(BASE + "/workspace/", wait_until="domcontentloaded")
    page.wait_for_timeout(700)
    page.get_by_role("button", name="一键体验坐席").click()
    page.wait_for_selector(".side-nav", timeout=15000)
    page.wait_for_timeout(1000)
    page.locator(".side-nav .nav-item").filter(has_text="工单队列").click()
    page.wait_for_selector(".queue-pane", timeout=15000)
    page.wait_for_timeout(800)
    page.locator(".ticket-card").first.click()
    page.wait_for_timeout(500)
    body = page.locator(".detail-pane").inner_text()
    ok = "已处理完成" in body and "已核实问题" in body
    print("PASS" if ok else "FAIL", "queue.resolve", body[:200].replace("\n", " | "))
    page.screenshot(path=str(OUT / "walkthrough" / "walk-queue-resolved.png"))
    browser.close()

log_path = OUT / "walkthrough-log.json"
log = json.loads(log_path.read_text(encoding="utf-8"))
for item in log["results"]:
    if item["name"] == "queue.resolve":
        item["ok"] = ok
        item["detail"] = "已处理完成 + 结单结论可见（targeted re-check）"
log_path.write_text(json.dumps(log, ensure_ascii=False, indent=2), encoding="utf-8")
