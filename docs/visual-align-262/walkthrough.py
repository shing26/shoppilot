"""Real main-flow walkthrough + edge checks for item 262.

Runs against the local stack with isolated demo data. Records PASS/FAIL per
check, console/page errors, and screenshots under docs/visual-align-262/walkthrough/.
"""

from __future__ import annotations

import json
import time
from pathlib import Path

import requests
from playwright.sync_api import sync_playwright

OUT = Path(__file__).resolve().parent
WALK = OUT / "walkthrough"
WALK.mkdir(exist_ok=True)
BASE = "http://127.0.0.1:8082"
BIZ = "http://127.0.0.1:8091"
ROOT = Path(__file__).resolve().parents[2]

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


def load_env() -> dict[str, str]:
    values: dict[str, str] = {}
    for raw in (ROOT / ".env").read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip().strip("'\"")
    return values


def api_session() -> tuple[requests.Session, dict[str, str]]:
    env = load_env()
    s = requests.Session()
    s.trust_env = False
    return s, env


def main() -> None:
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)

        # ── 1. Home: dual entry + maintainer tools collapse/expand ──────────
        page = browser.new_page(viewport={"width": 1280, "height": 800})
        attach(page, "home")
        page.goto(BASE + "/", wait_until="domcontentloaded")
        page.wait_for_timeout(900)
        check("home.dual-entry", page.get_by_role("link", name="进入买家服务").count() == 1
              and page.get_by_role("link", name="进入坐席工作台 →").count() == 1)
        check("home.maintainer-collapsed", page.locator("#maintainer-tools").get_attribute("open") is None)
        page.locator("#maintainer-tools summary").click()
        page.wait_for_timeout(300)
        check("home.maintainer-expanded", page.locator("#maintainer-tools").get_attribute("open") is not None
              and page.get_by_role("link", name="运行时观测台").count() == 1)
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
        page.wait_for_timeout(1500)
        if page.get_by_role("button", name="一键体验买家").count():
            page.get_by_role("button", name="一键体验买家").click()
            page.wait_for_timeout(1200)
        check("buyer.empty-welcome", "有什么可以帮你" in page.locator("body").inner_text())
        page.locator('input[aria-label="输入问题"]').fill("七天无理由怎么退")
        page.get_by_role("button", name="发送").click()
        page.wait_for_timeout(6500)
        body = page.locator("body").inner_text()
        check("buyer.answer-citations", page.locator(".cite-chip").count() > 0, f"chips={page.locator('.cite-chip').count()}")
        check("buyer.rate-row", page.get_by_role("button", name="有用").count() == 1
              and page.get_by_role("button", name="没用").count() == 1
              and page.get_by_role("button", name="转人工", exact=True).count() == 1)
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
        check("buyer.weak-network-loading", page.locator(".typing").count() > 0
              or "正在回答" in page.locator("body").inner_text())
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
        check("queue.claim", "处理中" in page.locator(".detail-pane").inner_text()
              or page.get_by_role("button", name="释放", exact=True).count() == 1)
        page.get_by_role("button", name="处理完成").click()
        page.wait_for_selector(".dialog", timeout=5000)
        page.locator(".dialog textarea").fill("已核实问题，按店铺政策处理并回复买家。")
        page.get_by_role("button", name="确认结单").click()
        page.wait_for_timeout(1500)
        check("queue.resolve", "已处理完成" in page.locator("body").inner_text()
              or "当前筛选下没有工单" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-queue-resolved.png"))

        # Refunds: required note gate + approve
        page.locator(".side-nav .nav-item").filter(has_text="退款审核").click()
        page.wait_for_selector(".refund-page", timeout=15000)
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

        # Reset demo fixtures, create a fresh refund, then reject via UI
        s, env = api_session()
        s.post(BIZ + "/api/admin/demo/reset", headers={"X-Internal-Token": env["SHOPPILOT_INTERNAL_TOKEN"]}, timeout=60)
        buyer_token = s.post(BASE + "/auth/mock-token", json={"tenantId": "T001", "customerId": "C001"}, timeout=30).json()["token"]
        s.post(BASE + "/api/v1/support/chat",
               headers={"Authorization": f"Bearer {buyer_token}", "X-Conversation-Id": "walk-refund-reject"},
               json={"query": "订单 90001 我要申请退款，商品有质量问题", "idempotencyToken": "walk-refund-reject-1"},
               timeout=180)
        time.sleep(2)
        page.reload(wait_until="domcontentloaded")
        page.wait_for_selector(".side-nav", timeout=15000)
        page.locator(".side-nav .nav-item").filter(has_text="退款审核").click()
        page.wait_for_selector(".refund-page", timeout=15000)
        page.wait_for_timeout(1200)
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

        # Conversations: memory card, slots, takeover state, delete confirm, empty state
        page.locator(".side-nav .nav-item").filter(has_text="渠道会话").click()
        page.wait_for_selector(".conversation-page", timeout=15000)
        page.wait_for_timeout(1200)
        page.locator(".conversation-card").first.click()
        page.wait_for_timeout(1200)
        body = page.locator("body").inner_text()
        check("conversation.memory-card", "会话记忆" in body and "较早对话" in body, body[body.find("会话记忆"):][:160].replace("\n", " | "))
        check("conversation.memory-slot", page.locator(".memory-slot").count() > 0,
              f"slots={page.locator('.memory-slot').count()}")
        check("conversation.takeover-state", page.get_by_role("button", name="释放回助手").count() == 1)
        page.get_by_role("button", name="删除摘要").click()
        page.wait_for_timeout(300)
        check("conversation.delete-confirm", "删除后会话可继续" in page.locator("body").inner_text()
              and page.get_by_role("button", name="确认删除").count() == 1)
        page.screenshot(path=str(WALK / "walk-conversation-memory.png"))
        page.get_by_role("button", name="取消").click()
        page.locator('input[aria-label="搜索会话"]').fill("不存在的关键词zzz")
        page.wait_for_timeout(400)
        check("conversation.empty-state", "还没有渠道会话" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-conversations-empty.png"))
        page.locator('input[aria-label="搜索会话"]').fill("")
        page.wait_for_timeout(300)

        # Knowledge: review -> attach -> file -> publish
        page.locator(".side-nav .nav-item").filter(has_text="知识飞轮").click()
        page.wait_for_selector(".kb", timeout=15000)
        page.wait_for_timeout(1000)
        before_reviewed = page.locator(".reviewed-panel .row").count()
        page.get_by_role("button", name="标为已复核").first.click()
        page.wait_for_timeout(1500)
        check("knowledge.review", page.locator(".reviewed-panel .row").count() > before_reviewed)
        page.get_by_role("button", name="给这条附稿").first.click()
        page.wait_for_timeout(500)
        page.locator(".draft-form input[type=text]").fill("生鲜坏果理赔凭证清单")
        page.locator(".draft-form textarea").fill("生鲜坏果需在签收后 48 小时内拍照留档，并随工单提交凭证；金额按政策条款核定，涉资退款经人工审核后放行。")
        page.get_by_role("button", name="提交草稿").click()
        page.wait_for_timeout(1800)
        check("knowledge.file", "生鲜坏果理赔凭证清单" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-knowledge-filed.png"))
        publish = page.locator(".revision-card").filter(has_text="生鲜坏果理赔凭证清单").get_by_role("button", name="发布并生效")
        if publish.count():
            publish.first.click()
            page.wait_for_selector(".dialog", timeout=5000)
            page.get_by_role("button", name="确认发布").click()
            page.wait_for_timeout(2000)
            # publish re-embeds the snapshot; wait for the card to show effective
            for _ in range(90):
                if "已生效" in page.locator(".revision-card").filter(has_text="生鲜坏果理赔凭证清单").inner_text():
                    break
                page.wait_for_timeout(2000)
            check("knowledge.publish", "已生效" in page.locator(".revision-card").filter(has_text="生鲜坏果理赔凭证清单").inner_text())
        else:
            check("knowledge.publish", False, "publish button not found")
        page.screenshot(path=str(WALK / "walk-knowledge-published.png"))

        # Quality: refresh + read-only
        page.locator(".side-nav .nav-item").filter(has_text="编排质量").click()
        page.wait_for_selector(".quality-panel", timeout=15000)
        page.wait_for_timeout(800)
        page.get_by_role("button", name="刷新报表").click()
        page.wait_for_timeout(1200)
        body = page.locator("body").inner_text()
        check("quality.tool-risk", "APPLY_REFUND" in body)
        check("quality.audit", "最近坐席动作" in body and "次" in body)
        check("quality.readonly", page.get_by_role("button", name="刷新报表").count() == 1
              and page.get_by_role("button", name="放行退款").count() == 0)
        page.screenshot(path=str(WALK / "walk-quality.png"))

        # Agent 403 on operations
        page.goto(BASE + "/workspace/?view=operations", wait_until="domcontentloaded")
        page.wait_for_timeout(1200)
        check("permission.agent-403", "这个账号不能访问「运营」" in page.locator("body").inner_text())
        page.screenshot(path=str(WALK / "walk-agent-403.png"))
        page.close()

        # Buyer 403 differs from agent 403 (API boundary)
        s, env = api_session()
        buyer_token = s.post(BASE + "/auth/mock-token", json={"tenantId": "T001", "customerId": "C001"}, timeout=30).json()["token"]
        r = s.get(BASE + "/api/v1/support/ops/tickets", headers={"Authorization": f"Bearer {buyer_token}"}, timeout=30)
        check("permission.buyer-403", r.status_code == 403, f"status={r.status_code} body={r.text[:120]}")
        r2 = s.get(BASE + "/api/v1/support/ops/memory/web:demo262-channel-agent?customerId=C001",
                   headers={"Authorization": f"Bearer {buyer_token}"}, timeout=30)
        check("permission.buyer-memory-403", r2.status_code == 403, f"status={r2.status_code}")

        browser.close()

    (OUT / "walkthrough-log.json").write_text(
        json.dumps({"results": results, "errors": errors}, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    failed = [r for r in results if not r["ok"]]
    print(f"checks: {len(results)} passed={len(results) - len(failed)} failed={len(failed)}")
    print("errors:", len(errors))
    for e in errors:
        print(" ", e)


if __name__ == "__main__":
    main()

