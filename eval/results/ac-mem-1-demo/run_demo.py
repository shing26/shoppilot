#!/usr/bin/env python3
"""AC-MEM-1 演示证据：22 轮买家进线 → 坐席接管 → 工作台可见摘要与槽位。

只使用仓库合成演示数据（T001 / C001 / 订单 90001），不写入任何凭据或真实 PII。
默认从仓库根 `.env` 读取演示口令与 ops token；不会把它们写进报告。
"""
from __future__ import annotations

import argparse
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
OUT = Path(__file__).resolve().parent

TENANT = "T001"
CUSTOMER = "C001"
WIDGET_KEY = "demo-widget-key"

BUYER_TURNS = [
    "请查一下订单 90001 的详情",
    "这单现在是什么状态",
    "帮我看看物流到哪了",
    "这单的金额是多少",
    "收货地址是哪里",
    "刚才的信息我记下了，麻烦再帮我看一遍",
    "我之前问过的几个点，麻烦一起留意",
    "这里的信息可能和前面有一点出入，请以最新的为准",
    "你好，我先确认一下之前的咨询记录",
    "请继续，我这边还有其他问题想一起核对",
    "还是这个订单，物流有更新吗",
    "刚才那个订单号再说一次",
    "这单最新状态是什么",
    "请耐心一点，我把先后顺序说明白",
    "我先补充一点背景，方便你确认",
    "订单 90001 的收款金额是多少",
    "帮我再看一下订单 90001 的详情",
    "刚才的信息我记下了，麻烦你再核对一遍",
    "这个问题还需要和之前的情况一起看，谢谢",
    "请帮我转人工客服",
    "转人工",
    "我要人工坐席接管，请帮我转接",
]

PHONE_RE = re.compile(r"(?<!\d)(1[3-9]\d{9})(?!\d)")


def load_env() -> dict[str, str]:
    values: dict[str, str] = {}
    path = ROOT / ".env"
    if not path.exists():
        return values
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        text = line.strip()
        if not text or text.startswith("#") or "=" not in text:
            continue
        key, value = text.split("=", 1)
        values[key.strip()] = value.strip().strip('"').strip("'")
    return values


def request(method: str, path: str, payload=None, token: str | None = None,
            headers: dict | None = None, timeout: int = 240):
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
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, raw
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")


def parse_json(raw: str):
    try:
        return json.loads(raw)
    except json.JSONDecodeError:
        return None


def login(username: str, password: str) -> str:
    status, raw = request("POST", "/auth/login",
                          {"tenantId": TENANT, "username": username, "password": password})
    body = parse_json(raw)
    if status != 200 or not isinstance(body, dict) or not body.get("token"):
        raise SystemExit(f"staff login failed for {username}: status={status} body={raw[:200]}")
    return body["token"]


def widget_chat(visitor_id: str, message: str) -> dict:
    payload = {"visitorId": visitor_id, "message": message}
    for attempt in range(5):
        status, raw = request("POST", "/api/v1/widget/chat", payload,
                              headers={"X-Widget-Key": WIDGET_KEY})
        if status == 200:
            body = parse_json(raw)
            if isinstance(body, dict):
                return body
            raise RuntimeError(f"widget chat returned non-json: {raw[:200]}")
        if status == 429:
            time.sleep(2 + attempt * 2)
            continue
        raise RuntimeError(f"widget chat failed status={status} body={raw[:300]}")
    raise RuntimeError("widget chat rate-limited after retries")


def mask_pii(value: str) -> str:
    return PHONE_RE.sub(lambda m: m.group(1)[:3] + "****" + m.group(1)[-4:], value or "")


def main() -> int:
    global BASE
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8082")
    parser.add_argument("--visitor", default="")
    parser.add_argument("--no-browser", action="store_true")
    args = parser.parse_args()
    BASE = args.base.rstrip("/")

    env = load_env()
    password = env.get("SHOPPILOT_IDENTITY_DEMO_PASSWORD", "")
    ops_token = env.get("SHOPPILOT_OPS_TOKEN", "")
    if not password:
        raise SystemExit("SHOPPILOT_IDENTITY_DEMO_PASSWORD missing from .env")
    if not ops_token:
        raise SystemExit("SHOPPILOT_OPS_TOKEN missing from .env")

    visitor_id = args.visitor or f"acmem-demo-{datetime.now().strftime('%Y%m%d%H%M%S')}"
    conversation_id = f"web:{visitor_id}"

    admin_token = login("admin", password)
    agent_token = login("agent", password)
    ops_headers = {"X-Ops-Token": ops_token}

    status, raw = request("POST", "/api/v1/support/ops/demo/reset", {},
                          token=admin_token, headers=ops_headers)
    if status != 200:
        raise SystemExit(f"demo reset failed: {status} {raw[:200]}")
    status, raw = request("POST", "/api/v1/support/ops/eval/reset", {},
                          token=agent_token, headers=ops_headers)
    if status != 200:
        raise SystemExit(f"eval reset failed: {status} {raw[:200]}")

    transcript = []
    for index, message in enumerate(BUYER_TURNS, 1):
        reply = widget_chat(visitor_id, message)
        transcript.append({
            "turn": index,
            "buyer": message,
            "bot": mask_pii(str(reply.get("answer") or "")),
            "status": reply.get("status"),
        })
        print(f"[{index}/{len(BUYER_TURNS)}] {message[:24]} -> {str(reply.get('status'))}")
        time.sleep(0.6)

    encoded_conversation = urllib.parse.quote(conversation_id, safe="")
    status, raw = request(
        "GET",
        f"/api/v1/support/ops/memory/{encoded_conversation}?customerId={CUSTOMER}",
        token=agent_token, headers=ops_headers,
    )
    memory = parse_json(raw)
    if status != 200 or not isinstance(memory, dict):
        raise SystemExit(f"memory snapshot failed: {status} {raw[:300]}")

    def find_conversation():
        status, raw = request("GET", "/api/v1/support/ops/channel-conversations",
                              token=agent_token, headers=ops_headers)
        conversations = parse_json(raw) if status == 200 else None
        if isinstance(conversations, dict):
            for item in conversations.get("conversations") or []:
                if isinstance(item, dict) and item.get("conversationId") == conversation_id:
                    return item
        return None

    conversation_before_takeover = find_conversation()

    browser_ok = False
    screenshots: list[str] = []
    panel_text = ""
    takeover_text = ""
    if not args.no_browser:
        from playwright.sync_api import sync_playwright

        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(headless=True)
            page = browser.new_page(viewport={"width": 1440, "height": 1000})
            page.goto(BASE + "/workspace/", wait_until="networkidle")
            page.get_by_role("button", name="用账号口令登录").click()
            page.fill('input[name="tenant"]', TENANT)
            page.fill('input[name="username"]', "agent")
            page.fill('input[name="password"]', password)
            page.get_by_role("button", name="登录", exact=True).click()
            page.get_by_role("button", name="渠道会话").wait_for(timeout=30000)
            page.get_by_role("button", name="渠道会话").click()
            page.locator("button.conversation-card").first.wait_for(timeout=30000)

            cards = page.locator("button.conversation-card")
            found = False
            for index in range(cards.count()):
                cards.nth(index).click()
                page.wait_for_timeout(400)
                title = page.locator(".conversation-detail-head h2.mono").inner_text().strip()
                if title == conversation_id:
                    found = True
                    break
            if not found:
                browser.close()
                raise SystemExit(f"conversation {conversation_id} not found in workspace list")

            page.locator("section.memory-card").wait_for(timeout=30000)
            page.wait_for_function(
                "() => { const el = document.querySelector('.memory-summary');"
                " return el && el.textContent && el.textContent.trim().length > 0; }",
                timeout=30000,
            )
            page.wait_for_timeout(500)
            before_shot = OUT / "workspace-memory-before-takeover.png"
            page.screenshot(path=str(before_shot), full_page=True)
            screenshots.append(before_shot.name)

            takeover_button = page.get_by_role("button", name="接管会话")
            if takeover_button.count() > 0:
                takeover_button.click()
                page.wait_for_timeout(800)
            takeover_text = page.locator(".conversation-detail-head .status-pill").inner_text().strip()

            full_shot = OUT / "workspace-memory-takeover.png"
            page.screenshot(path=str(full_shot), full_page=True)
            screenshots.append(full_shot.name)
            panel = page.locator("section.memory-card")
            panel_shot = OUT / "workspace-memory-panel.png"
            panel.screenshot(path=str(panel_shot))
            screenshots.append(panel_shot.name)
            panel_text = panel.inner_text()
            browser.close()
            browser_ok = True

    conversation_after_takeover = find_conversation() if browser_ok else conversation_before_takeover
    before_status = (conversation_before_takeover or {}).get("status")
    before_assignee = (conversation_before_takeover or {}).get("assignee")
    after_status = (conversation_after_takeover or {}).get("status")
    after_assignee = (conversation_after_takeover or {}).get("assignee")

    report = {
        "generatedAt": datetime.now().isoformat(timespec="seconds"),
        "base": BASE,
        "tenant": TENANT,
        "customer": CUSTOMER,
        "visitorId": visitor_id,
        "conversationId": conversation_id,
        "buyerTurns": len(BUYER_TURNS),
        "memoryStatus": memory.get("status"),
        "memoryDeleted": memory.get("deleted"),
        "memorySummary": mask_pii(str(memory.get("summary") or "")),
        "memorySlots": memory.get("slots") or {},
        "conversationBeforeTakeover": conversation_before_takeover,
        "conversationAfterTakeover": conversation_after_takeover,
        "screenshots": screenshots,
        "browserOk": browser_ok,
        "takeoverStatusText": takeover_text,
        "panelText": mask_pii(panel_text),
        "transcript": transcript,
    }
    (OUT / "demo-evidence.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    lines = [
        "# AC-MEM-1 演示证据：22 轮买家进线 → 坐席接管 → 会话记忆可见",
        "",
        f"- 生成时间：{report['generatedAt']}",
        f"- 会话：`{conversation_id}`（租户 `{TENANT}` / 买家 `{CUSTOMER}`）",
        f"- 买家轮次：{len(BUYER_TURNS)}（含末段转人工请求）",
        f"- 记忆状态：`{memory.get('status')}`；删除标记：`{memory.get('deleted')}`",
        f"- 坐席接管后状态：`{takeover_text or 'API-only'}`",
        f"- 接管前后会话状态：`{before_status}/{before_assignee}` → `{after_status}/{after_assignee}`",
        "",
        "## 关键证据",
        "",
    ]
    if screenshots:
        for name in screenshots:
            lines.append(f"- 截图：[`{name}`]({name})")
    else:
        lines.append("- 截图：本轮以 `--no-browser` 运行，未生成截图。")
    lines += [
        "",
        "## 会话记忆快照（摘要 + 结构化槽位）",
        "",
        f"- 摘要：{mask_pii(str(memory.get('summary') or ''))}",
        "- 槽位：",
    ]
    for key, slot in (memory.get("slots") or {}).items():
        if isinstance(slot, dict):
            lines.append(
                f"  - `{key}` = `{slot.get('value')}`（source={slot.get('source')}, trusted={slot.get('trusted')}）")
    lines += [
        "",
        "## 复跑方式",
        "",
        "```powershell",
        "python logs/_acmem_launch.py launch",
        f"python eval/results/ac-mem-1-demo/run_demo.py --base {BASE}",
        "```",
        "",
        "脚本只使用仓库合成演示数据与 `.env` 中的本机演示口令，不把口令写入证据；",
        "完整逐轮记录见 `demo-evidence.json`。",
        "",
    ]
    (OUT / "report.md").write_text("\n".join(lines), encoding="utf-8")
    print(f"wrote demo evidence to {OUT}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
