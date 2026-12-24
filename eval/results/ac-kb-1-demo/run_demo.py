#!/usr/bin/env python3
"""AC-KB-1 演示证据：批量 FAQ 上传 → 切块预览 → 发布新纪元 → 买家引用回溯 → 回滚。

只使用仓库合成演示数据（T001 / T002 / C001）。口令、内部令牌与运维令牌从环境变量
或仓库根 `.env` 读取，不写入报告与 JSON。

覆盖：
  1. Markdown FAQ 上传 → 预览（ruleId/doc）→ 发布新纪元 → 买家命中 citationDetails →
     trace 回溯到批次/条目/来源/纪元。
  2. CSV FAQ 上传 → 发布 → 买家命中 → 回滚 → 第二批次不再命中、第一批次仍命中、
     回滚后 trace 404。
  3. 异常文件矩阵：明确 4xx + DB 行数 / ES / Qdrant 不变化。
  4. 跨租户：T002 访问 T001 批次 404、trace 404、买家不串命中；买家 token 403。
  5. 工作台页面截图（Playwright 可用时）：预览与回溯、上传、发布、回滚、错误提示。

用法：
  python eval/results/ac-kb-1-demo/run_demo.py --base http://127.0.0.1:18082
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
OUT = Path(__file__).resolve().parent

GATEWAY = ""
BIZMOCK = ""
ES = ""
QDRANT = ""

TENANT = "T001"
OTHER_TENANT = "T002"
CUSTOMER = "C001"
INTERNAL = ""
OPS_TOKEN = ""

CHECKS: list[dict] = []

MD_FILE = "ac-kb-1-md.md"
CSV_FILE = "ac-kb-1-csv.csv"

MD_CONTENT = """---
title: 退货上门取件规则（AC-KB-1 演示）
intent: POLICY_RETURN
domain: ECOMMERCE
tenant_id: T002
---
## 上门取件
AC-KB-1-MD 签收后七天内可预约退货上门取件，本店承担取件费用。
"""

CSV_CONTENT = (
    "\ufeff"
    "title,body,intent,domain\n"
    '价保补差规则（AC-KB-1 演示）,"## 优惠券价保\n'
    'AC-KB-1-CSV 使用优惠券下单后七天内同款降价可申请价保补差。",POLICY_PROMO,ECOMMERCE\n'
)

MD_QUERY = "AC-KB-1-MD 签收后七天内退货上门取件费用由谁承担？"
CSV_QUERY = "AC-KB-1-CSV 使用优惠券下单后降价价保补差怎么申请？"

UI_MD_CONTENT = """---
title: 工作台 UI 上传演示（AC-KB-1）
intent: POLICY_RETURN
domain: ECOMMERCE
---
## 上门取件
AC-KB-1-UI 工作台上传演示：签收后七天内可预约退货上门取件，取件费用由本店承担。
"""


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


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
    for key in (
        "SHOPPILOT_IDENTITY_DEMO_PASSWORD",
        "SHOPPILOT_INTERNAL_TOKEN",
        "SHOPPILOT_OPS_TOKEN",
        "SHOPPILOT_LLM_MODE",
    ):
        if os.environ.get(key):
            values[key] = os.environ[key]
    return values


def http(method: str, url: str, *, body=None, raw: bytes | None = None, token: str | None = None,
         headers: dict[str, str] | None = None, content_type: str | None = None,
         timeout: int = 300) -> tuple[int, str]:
    if raw is not None:
        data = raw
    elif body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        content_type = content_type or "application/json; charset=utf-8"
    else:
        data = None
    req = urllib.request.Request(url, data=data, method=method)
    if content_type and data is not None:
        req.add_header("Content-Type", content_type)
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
    except (urllib.error.URLError, ConnectionError, TimeoutError) as error:
        return 0, str(error)


def parse(raw: str):
    try:
        return json.loads(raw)
    except (json.JSONDecodeError, TypeError):
        return None


def gw(method: str, path: str, **kwargs) -> tuple[int, object, str]:
    status, raw = http(method, GATEWAY + path, **kwargs)
    return status, parse(raw), raw


def check(name: str, ok: bool, detail: str = "") -> None:
    CHECKS.append({"name": name, "ok": bool(ok), "detail": detail[:600]})
    mark = "PASS" if ok else "FAIL"
    line = f"[{mark}] {name}" + (f" — {detail}" if detail else "")
    print(line)
    if not ok:
        raise AssertionError(line)


def error_code(body) -> str:
    if isinstance(body, dict):
        for key in ("code", "error"):
            if isinstance(body.get(key), str):
                return body[key]
    return ""


def gateway_epoch() -> int:
    status, raw = http("GET", GATEWAY + "/actuator/health", timeout=30)
    assert status == 200, f"gateway health HTTP {status}"
    health = parse(raw)
    assert isinstance(health, dict), "gateway health not JSON"
    epoch = health["components"]["knowledgeBase"]["details"]["kbEpoch"]
    return int(epoch)


def login_agent(tenant: str, password: str) -> str:
    status, body, raw = gw("POST", "/auth/login", body={
        "tenantId": tenant, "username": "agent", "password": password,
    }, timeout=60)
    assert status == 200 and isinstance(body, dict) and body.get("role") in ("AGENT", "ADMIN"), \
        f"agent login failed tenant={tenant} status={status} body={raw[:200]}"
    return body["token"]


def buyer_token(tenant: str, customer: str) -> str:
    status, body, raw = gw("POST", "/auth/mock-token", body={
        "tenantId": tenant, "customerId": customer,
    }, timeout=60)
    assert status == 200 and isinstance(body, dict) and body.get("token"), \
        f"mock-token failed tenant={tenant} status={status} body={raw[:200]}"
    return body["token"]


def upload(token: str, file_name: str, content: bytes, content_type: str,
           title: str | None = None, intent: str | None = None,
           domain: str | None = None) -> tuple[int, object, str]:
    query = {"fileName": file_name}
    if title:
        query["title"] = title
    if intent:
        query["intent"] = intent
    if domain:
        query["domain"] = domain
    path = "/api/v1/support/ops/knowledge/uploads?" + urllib.parse.urlencode(query)
    return gw("POST", path, raw=content, token=token, content_type=content_type)


def get_detail(token: str, batch_id: str) -> tuple[int, object, str]:
    encoded = urllib.parse.quote(batch_id, safe="")
    return gw("GET", f"/api/v1/support/ops/knowledge/uploads/{encoded}", token=token)


def publish_batch(token: str, batch_id: str) -> tuple[int, object, str]:
    encoded = urllib.parse.quote(batch_id, safe="")
    return gw("POST", f"/api/v1/support/ops/knowledge/uploads/{encoded}/publish", token=token)


def rollback_batch(token: str, batch_id: str) -> tuple[int, object, str]:
    encoded = urllib.parse.quote(batch_id, safe="")
    return gw("POST", f"/api/v1/support/ops/knowledge/uploads/{encoded}/rollback", token=token)


def trace_rule(token: str, rule_id: str) -> tuple[int, object, str]:
    query = urllib.parse.urlencode({"ruleId": rule_id})
    return gw("GET", f"/api/v1/support/ops/knowledge/uploads/trace?{query}", token=token)


def list_uploads_gateway(token: str) -> tuple[int, object, str]:
    return gw("GET", "/api/v1/support/ops/knowledge/uploads", token=token)


def buyer_chat(token: str, query: str, label: str) -> dict:
    status, body, raw = gw("POST", "/api/v1/support/chat", token=token, body={
        "query": query,
        "idempotencyToken": f"ac-kb-1-{label}-{int(time.time() * 1000)}",
    }, timeout=240)
    if status == 429:
        time.sleep(2.5)
        status, body, raw = gw("POST", "/api/v1/support/chat", token=token, body={
            "query": query,
            "idempotencyToken": f"ac-kb-1-{label}-retry-{int(time.time() * 1000)}",
        }, timeout=240)
    assert status == 200 and isinstance(body, dict), \
        f"buyer chat {label} failed status={status} body={raw[:200]}"
    return {
        "status": status,
        "intent": body.get("intent"),
        "cacheLayer": body.get("cacheLayer"),
        "degraded": body.get("degraded"),
        "fallbackReason": body.get("fallbackReason"),
        "answer": body.get("answer") or "",
        "citations": body.get("citations") or [],
        "citationDetails": body.get("citationDetails") or [],
    }


def internal_headers(tenant: str) -> dict[str, str]:
    return {
        "X-Internal-Token": INTERNAL,
        "X-Tenant-Id": tenant,
        "X-Customer-Id": CUSTOMER,
        "X-Actor": "demo-verify",
        "X-Actor-Authenticated": "true",
    }


def internal(method: str, path: str, tenant: str | None = None, body=None) -> tuple[int, object, str]:
    headers = {"X-Internal-Token": INTERNAL}
    if tenant:
        headers.update(internal_headers(tenant))
    status, raw = http(method, BIZMOCK + path, body=body, headers=headers, timeout=60)
    return status, parse(raw), raw


def internal_uploads(tenant: str) -> list[dict]:
    status, body, raw = internal("GET", "/api/knowledge/uploads", tenant)
    assert status == 200 and isinstance(body, list), f"internal uploads failed {status} {raw[:200]}"
    return body


def admin_revisions() -> list[dict]:
    status, body, raw = internal("GET", "/api/admin/knowledge/revisions")
    assert status == 200 and isinstance(body, list), f"admin revisions failed {status} {raw[:200]}"
    return body


def es_count() -> int:
    status, raw = http("GET", ES + "/policy_rules/_count", timeout=30)
    body = parse(raw)
    if status != 200 or not isinstance(body, dict):
        raise AssertionError(f"ES count failed {status} {raw[:200]}")
    return int(body["count"])


def es_doc(rule_id: str) -> dict | None:
    status, raw = http("GET", ES + "/policy_rules/_doc/" + urllib.parse.quote(rule_id, safe=""), timeout=30)
    body = parse(raw)
    if status == 404:
        return None
    if status != 200 or not isinstance(body, dict):
        raise AssertionError(f"ES doc failed {status} {raw[:200]}")
    return body.get("_source") or {}


def qdrant_count(rule_id: str, epoch: int) -> int:
    payload = {
        "exact": True,
        "filter": {"must": [
            {"key": "rule_id", "match": {"value": rule_id}},
            {"key": "kb_epoch", "match": {"value": epoch}},
        ]},
    }
    status, raw = http("POST", QDRANT + "/collections/policy_rules/points/count", body=payload, timeout=30)
    body = parse(raw)
    if status != 200 or not isinstance(body, dict):
        raise AssertionError(f"Qdrant count failed {status} {raw[:200]}")
    return int(body["result"]["count"])


def qdrant_total() -> int:
    status, raw = http("POST", QDRANT + "/collections/policy_rules/points/count",
                       body={"exact": True}, timeout=30)
    body = parse(raw)
    if status != 200 or not isinstance(body, dict):
        raise AssertionError(f"Qdrant total failed {status} {raw[:200]}")
    return int(body["result"]["count"])


def cited(citations: list[str], details: list[dict], rule_id: str) -> tuple[bool, dict | None]:
    match = next((detail for detail in details if detail.get("ruleId") == rule_id), None)
    return rule_id in citations and match is not None, match


def git_state() -> dict:
    try:
        head = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
        status = subprocess.check_output(["git", "status", "--short"], cwd=ROOT, text=True).strip()
        return {"head": head, "statusShort": status.splitlines() if status else []}
    except Exception as failure:
        return {"head": "", "statusShort": [], "error": str(failure)}


def write_evidence(payload: dict) -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "demo-evidence.json").write_text(
        json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
    (OUT / "report.md").write_text(render_report(payload), encoding="utf-8", newline="\n")


def render_report(payload: dict) -> str:
    epochs = payload.get("epochs", {})
    md = payload.get("markdown", {})
    csv = payload.get("csv", {})
    rb = payload.get("rollback", {})
    iso = payload.get("tenantIsolation", {})
    index = payload.get("index", {})
    browser = payload.get("browser", {})
    git = payload.get("git", {})
    matrix = payload.get("invalidUploads", [])
    checks = payload.get("checks", [])
    lines: list[str] = []
    lines.append("# AC-KB-1 演示证据：FAQ 上传 → 预览 → 发布新纪元 → 引用回溯 → 回滚")
    lines.append("")
    lines.append(f"- 生成时间：{payload.get('generatedAt', '')}")
    lines.append(f"- 结果：**{payload.get('outcome', 'UNKNOWN')}**（{sum(1 for c in checks if c.get('ok'))}/{len(checks)} 项检查通过）")
    lines.append(f"- 环境：网关 `{payload.get('environment', {}).get('gateway', '')}`；biz-mock "
                 f"`{payload.get('environment', {}).get('bizmock', '')}`；ES `{payload.get('environment', {}).get('es', '')}`；"
                 f"Qdrant `{payload.get('environment', {}).get('qdrant', '')}`；`SHOPPILOT_LLM_MODE={payload.get('environment', {}).get('llmMode', '')}`"
                 "（本分支 fat jar，隔离端口；Redis/ES/Qdrant/Ollama 复用本机）")
    lines.append(f"- 租户/买家：`{TENANT}` / `{OTHER_TENANT}` / `{CUSTOMER}`（仓库合成演示数据）")
    lines.append(f"- 运行时代码：`{git.get('head', '')}`；工作区改动 {len(git.get('statusShort', []))} 项"
                 "（证据与 HEAD 绑定；最终以 PR HEAD + 独立 Verifier 复跑为准）")
    lines.append("")
    lines.append("## 主链（Markdown + CSV）")
    lines.append("")
    lines.append(f"- Markdown 批次：`{md.get('batchId', '')}`（`{MD_FILE}`，{md.get('entryCount', 0)} 条 / {md.get('chunkCount', 0)} 块，"
                 f"scope={md.get('scope', '')}，storedTenant={md.get('storedTenant', '')}；front matter 里的 `tenant_id: {OTHER_TENANT}` 被忽略）")
    lines.append(f"- 预览 `ruleId`/`doc`：`{md.get('ruleId', '')}` / `{md.get('doc', '')}`；发布 targetEpoch={md.get('targetEpoch', '')}、"
                 f"kbEpoch={md.get('kbEpoch', '')}，发布前 kbEpoch={epochs.get('beforeMdPublish', '')}；发布后纪元推进 +1。")
    lines.append(f"- T001 买家同问命中：citations 含该 ruleId={md.get('buyerCited', False)}；"
                 f"citationDetails 命中 doc={md.get('buyerDetailDoc', '')}、heading=`{md.get('buyerDetailHeading', '')}`；"
                 f"intent={md.get('buyerIntent', '')}，cacheLayer={md.get('buyerCacheLayer', '')}。")
    lines.append(f"- trace 回溯：批次=`{md.get('traceBatchId', '')}`、条目=`{md.get('traceEntryId', '')}`、"
                 f"source=`{md.get('traceSourceName', '')}`、publishTargetEpoch={md.get('tracePublishTargetEpoch', '')}、"
                 f"currentKbEpoch={md.get('traceCurrentKbEpoch', '')}；scope={md.get('traceScope', '')}。")
    lines.append(f"- CSV 批次：`{csv.get('batchId', '')}`（`{CSV_FILE}`，{csv.get('entryCount', 0)} 条 / {csv.get('chunkCount', 0)} 块）；"
                 f"targetEpoch={csv.get('targetEpoch', '')}、kbEpoch={csv.get('kbEpoch', '')}；"
                 f"T001 买家命中 CSV ruleId={csv.get('buyerCited', False)}（doc={csv.get('buyerDetailDoc', '')}），"
                 f"同一时刻 Markdown 批次仍命中={csv.get('priorStillCited', False)}。")
    lines.append(f"- 回滚 CSV 批次：targetEpoch={rb.get('targetEpoch', '')}、kbEpoch={rb.get('kbEpoch', '')}"
                 f"（回滚前 {epochs.get('beforeRollback', '')}）；批次状态 `{rb.get('state', '')}` / `{rb.get('publishState', '')}`。")
    lines.append(f"- 回滚后：CSV ruleId trace 404=`{rb.get('csvTrace404', False)}`；"
                 f"T001 买家再问 CSV 问题不再命中 CSV ruleId=`{rb.get('csvNoLongerCited', False)}`；"
                 f"上一有效状态（Markdown 批次）仍被引用=`{rb.get('mdStillCited', False)}`，"
                 f"Markdown trace 仍可回溯（currentKbEpoch={rb.get('mdTraceCurrentEpoch', '')}）。")
    lines.append("")
    lines.append("## 异常文件矩阵（明确 4xx 且不落半成品）")
    lines.append("")
    lines.append("| 文件 | HTTP | 返回码 | 期望 | 结果 |")
    lines.append("| --- | --- | --- | --- | --- |")
    for row in matrix:
        lines.append(f"| `{row.get('fileName')}` | {row.get('status')} | `{row.get('code')}` | "
                     f"`{row.get('expectedCode')}` | {'PASS' if row.get('ok') else 'FAIL'} |")
    lines.append("")
    lines.append(f"- 不做任何写入：异常矩阵前后，biz-mock PUBLISHED 修订行 {payload.get('invalidAtomicity', {}).get('adminRevisionsBefore')} → "
                 f"{payload.get('invalidAtomicity', {}).get('adminRevisionsAfter')}；T001 上传批次 {payload.get('invalidAtomicity', {}).get('uploadBatchesBefore')} → "
                 f"{payload.get('invalidAtomicity', {}).get('uploadBatchesAfter')}（上传行数 {payload.get('invalidAtomicity', {}).get('uploadRowsBefore')} → "
                 f"{payload.get('invalidAtomicity', {}).get('uploadRowsAfter')}）；ES 文档 {payload.get('invalidAtomicity', {}).get('esBefore')} → "
                 f"{payload.get('invalidAtomicity', {}).get('esAfter')}；Qdrant 点 {payload.get('invalidAtomicity', {}).get('qdrantBefore')} → "
                 f"{payload.get('invalidAtomicity', {}).get('qdrantAfter')}；kbEpoch {payload.get('invalidAtomicity', {}).get('epochBefore')} → "
                 f"{payload.get('invalidAtomicity', {}).get('epochAfter')}。")
    lines.append("")
    lines.append("## 跨租户隔离")
    lines.append("")
    lines.append(f"- T002 坐席访问 T001 批次：preview/get={iso.get('detailStatus')}、publish={iso.get('publishStatus')}、rollback={iso.get('rollbackStatus')}；"
                 f"返回码均 `upload.not_found`={iso.get('allNotFound')}，且 T001 批次状态保持 `{iso.get('t001StateUnchanged')}`。")
    lines.append(f"- T002 trace T001 ruleId={iso.get('traceStatus')}（`{iso.get('traceCode')}`）；"
                 f"T002 上传列表含 T001 批次={iso.get('t2ListContainsT1')}；内部 tenant API 跨租户读取={iso.get('internalGetStatus')}。")
    lines.append(f"- T002 买家与 T001 同问：T001 命中 T001 ruleId={iso.get('t1BuyerCited')}；"
                 f"T002 不命中 T001 ruleId={iso.get('t2BuyerNotCited')}（T002 citations={iso.get('t2CitationCount')} 条）。")
    lines.append(f"- 买家 token 访问上传/发布端点：HTTP {iso.get('buyerListStatus')} / {iso.get('buyerPublishStatus')}（`{iso.get('buyerCode')}`），"
                 f"响应不含批次内容={iso.get('buyerBodyNoBatch')}。")
    lines.append("")
    lines.append("## 索引状态（两路 + 纪元过滤）")
    lines.append("")
    lines.append(f"- Markdown 发布后：ES `_doc/{md.get('ruleId', '')}` kbEpoch={index.get('mdEsEpochAfterPublish', '')}，"
                 f"Qdrant 当前纪元命中数={index.get('mdQdrantAfterPublish', '')}（期望 1）。")
    lines.append(f"- CSV 发布后：ES kbEpoch={index.get('csvEsEpochAfterPublish', '')}，Qdrant 当前纪元命中数={index.get('csvQdrantAfterPublish', '')}。")
    lines.append(f"- 回滚后：ES 中 CSV 旧文档仍保留但 kbEpoch={index.get('csvEsEpochAfterRollback', '')} ≠ 当前 {index.get('rollbackEpoch', '')}；"
                 f"Qdrant 当前纪元 CSV 命中数={index.get('csvQdrantAfterRollback', '')}（期望 0）；"
                 f"Markdown 当前纪元 ES kbEpoch={index.get('mdEsEpochAfterRollback', '')}、Qdrant 命中数={index.get('mdQdrantAfterRollback', '')}。")
    lines.append("")
    lines.append("## 浏览器证据（工作台知识页）")
    lines.append("")
    if browser.get("status") == "SKIP":
        lines.append(f"- SKIP：{browser.get('reason', '环境不可用')}。未编造截图。")
    else:
        bchecks = browser.get("checks", {})
        lines.append(f"- 结果：{browser.get('status')}；截图目录：`eval/results/ac-kb-1-demo/`。")
        for shot in browser.get("shots", []):
            lines.append(f"- 截图：[`{shot}`]({shot})")
        lines.append(f"- UI 批次：`{browser.get('uiBatchId', '')}`；发布 label 显示已生效={bchecks.get('uiPublishedLabel', False)}；"
                     f"回滚 label 显示已回滚={bchecks.get('uiRolledBackLabel', False)}；"
                     f"回溯卡含批次={bchecks.get('traceCardHasBatch', False)}；空文件错误提示={bchecks.get('uiErrorMessage', False)}；"
                     f"pageerror 数量={len(browser.get('pageErrors', []))}。")
        lines.append(f"- UI 批次回滚后 API 复核：trace 404={browser.get('uiTrace404', False)}。")
    lines.append("")
    lines.append("## 边界与未决")
    lines.append("")
    lines.append("- 本证据跑在本机隔离端口的分支栈上，复用本机 Redis/ES/Qdrant/Ollama 与共享 `kbEpoch`；不是生产/容器验收。")
    lines.append("- 买家问答在 `SHOPPILOT_LLM_MODE=demo`（确定性意图感知模板，非真实模型质量证据），检索/引用/双写/状态/审计为确定性读数。")
    lines.append("- 截图为 Playwright 对当前渲染结果的捕获；它只证「这一刻页面长这样」，不代表审美确认。")
    lines.append("- 实现方不自宣验收通过；待独立 Verifier 重跑与 Shing 批准。未合并、未部署。")
    lines.append("")
    lines.append("## 复跑方式")
    lines.append("")
    lines.append("```powershell")
    lines.append("# 以独立端口启动本分支 gateway/biz-mock（共用本机 Redis/ES/Qdrant/Ollama 与 .env 凭证）：")
    lines.append("python eval/results/ac-kb-1-demo/run_demo.py --base http://127.0.0.1:18082 "
                 "--bizmock http://127.0.0.1:18091 --es http://127.0.0.1:19200 --qdrant http://127.0.0.1:16333")
    lines.append("```")
    lines.append("")
    lines.append("脚本只使用仓库合成演示数据；口令/令牌不写入证据。完整机器可读结果见 `demo-evidence.json`。")
    lines.append("")
    return "\n".join(lines)


def run_invalid_matrix(agent_token: str) -> tuple[list[dict], dict]:
    es_before = es_count()
    qdrant_before = qdrant_total()
    admin_before = len(admin_revisions())
    uploads_before = internal_uploads(TENANT)
    rows_before = sum(int(batch.get("entryCount") or 0) for batch in uploads_before)
    epoch_before = gateway_epoch()
    gateway_batches_before = list_uploads_gateway(agent_token)[1]
    gateway_count_before = len(gateway_batches_before) if isinstance(gateway_batches_before, list) else -1

    cases: list[tuple[str, bytes, str, int, str]] = [
        ("empty.md", b"", "text/markdown; charset=utf-8", 400, "kb.upload.empty"),
        ("oversize.md", b"x" * (1_048_576 + 1), "text/markdown; charset=utf-8", 413, "kb.upload.too_large"),
        ("bad-utf8.md", b"\xff\xfe\xfd---\n## bad\n", "text/markdown; charset=utf-8", 400, "kb.upload.encoding"),
        ("missing-col.csv", b"title,body,intent\nA,Body,POLICY_RETURN\n", "text/csv; charset=utf-8", 400, "kb.upload.csv_header"),
        ("wrong-order.csv", b"body,title,intent,domain\nB,A,POLICY_RETURN,ECOMMERCE\n", "text/csv; charset=utf-8", 400, "kb.upload.csv_header"),
        ("header-only.csv", b"title,body,intent,domain\n", "text/csv; charset=utf-8", 400, "kb.upload.empty"),
        ("bad-quote.csv", b'title,body,intent,domain\n"unclosed,body,POLICY_RETURN,ECOMMERCE\n', "text/csv; charset=utf-8", 400, "kb.upload.csv_quote"),
        ("row-mismatch.csv", b"title,body,intent,domain\nA,Body,POLICY_RETURN\n", "text/csv; charset=utf-8", 400, "kb.upload.csv_row"),
        ("bad-intent.csv", b"title,body,intent,domain\nA,B,POLICY_UNKNOWN,ECOMMERCE\n", "text/csv; charset=utf-8", 400, "kb.upload.entry_invalid"),
        ("bad-format.txt", b"## heading\nbody\n", "text/plain; charset=utf-8", 400, "kb.upload.format"),
        ("scope.md", b"---\ntitle: scope\nintent: POLICY_RETURN\ndomain: ECOMMERCE\nscope: PLATFORM\n---\n## section\nbody\n",
         "text/markdown; charset=utf-8", 400, "kb.upload.scope_forbidden"),
    ]
    results: list[dict] = []
    for file_name, content, content_type, expected_status, expected_code in cases:
        status, body, raw = upload(agent_token, file_name, content, content_type)
        code = error_code(body)
        ok = status == expected_status and code == expected_code
        results.append({
            "fileName": file_name,
            "bytes": len(content),
            "status": status,
            "code": code,
            "expectedStatus": expected_status,
            "expectedCode": expected_code,
            "ok": ok,
            "raw": raw[:240],
        })
        print(f"  invalid {file_name}: status={status} code={code} expected={expected_status}/{expected_code} ok={ok}")

    es_after = es_count()
    qdrant_after = qdrant_total()
    admin_after = len(admin_revisions())
    uploads_after = internal_uploads(TENANT)
    rows_after = sum(int(batch.get("entryCount") or 0) for batch in uploads_after)
    epoch_after = gateway_epoch()
    gateway_batches_after = list_uploads_gateway(agent_token)[1]
    gateway_count_after = len(gateway_batches_after) if isinstance(gateway_batches_after, list) else -1

    atomicity = {
        "adminRevisionsBefore": admin_before, "adminRevisionsAfter": admin_after,
        "uploadBatchesBefore": len(uploads_before), "uploadBatchesAfter": len(uploads_after),
        "uploadRowsBefore": rows_before, "uploadRowsAfter": rows_after,
        "esBefore": es_before, "esAfter": es_after,
        "qdrantBefore": qdrant_before, "qdrantAfter": qdrant_after,
        "epochBefore": epoch_before, "epochAfter": epoch_after,
        "gatewayBatchListBefore": gateway_count_before, "gatewayBatchListAfter": gateway_count_after,
    }
    return results, atomicity


def run_browser_demo(agent_token: str, md_batch_id: str, epochs: dict) -> dict:
    result: dict = {"status": "SKIP", "reason": "", "shots": [], "checks": {},
                    "pageErrors": [], "uiBatchId": ""}
    try:
        from playwright.sync_api import sync_playwright
    except Exception as failure:  # pragma: no cover - environment dependent
        result["reason"] = f"Python Playwright 不可用：{failure}"
        return result

    before_ids = {b.get("batchId") for b in (list_uploads_gateway(agent_token)[1] or [])}
    tmpdir = Path(tempfile.mkdtemp(prefix="ac-kb-1-ui-"))
    ui_md = tmpdir / "ac-kb-1-ui.md"
    ui_md.write_text(UI_MD_CONTENT, encoding="utf-8")
    empty_md = tmpdir / "ac-kb-1-empty.md"
    empty_md.write_bytes(b"")
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch()
            context = browser.new_context(viewport={"width": 1440, "height": 1100}, locale="zh-CN")
            page = context.new_page()
            page.set_default_timeout(30000)
            page.on("pageerror", lambda error: result["pageErrors"].append(str(error)))
            page.goto(GATEWAY + "/workspace/", wait_until="load", timeout=60000)
            page.locator('.login-card button:has-text("一键体验坐席")').click()
            page.wait_for_selector(".console", timeout=30000)
            page.locator('.side-nav button:has-text("知识飞轮")').click()
            page.wait_for_selector(".kb", timeout=30000)
            page.wait_for_selector(".kb-upload", timeout=30000)
            page.wait_for_selector(f'li.batch-row[data-upload-batch="{md_batch_id}"]', timeout=30000)

            md_row = page.locator(f'li.batch-row[data-upload-batch="{md_batch_id}"]')
            md_row.locator('button:has-text("预览切块")').click()
            page.wait_for_selector(".kb-upload .chunk-card", timeout=30000)
            page.wait_for_timeout(500)
            page.screenshot(path=str(OUT / "workspace-kb-preview.png"), full_page=True)
            result["shots"].append("workspace-kb-preview.png")

            page.locator('.kb-upload .chunk-card button:has-text("回溯引用")').first.click()
            page.wait_for_selector(".kb-upload .trace-card", timeout=30000)
            trace_text = page.locator(".kb-upload .trace-card").inner_text()
            result["checks"]["traceCardHasBatch"] = md_batch_id in trace_text
            result["checks"]["traceCardHasEpoch"] = "纪元" in trace_text
            page.wait_for_timeout(400)
            page.screenshot(path=str(OUT / "workspace-kb-trace.png"), full_page=True)
            result["shots"].append("workspace-kb-trace.png")

            page.set_input_files(".kb-upload input[type=file]", str(ui_md))
            page.locator(".kb-upload button.upload-submit").click()
            page.wait_for_function(
                "() => (document.querySelector('.kb-upload .upload-note')?.textContent || '').includes('已校验并生成预览')",
                timeout=60000)
            ui_batch_id = ""
            deadline = time.time() + 20
            while time.time() < deadline and not ui_batch_id:
                current = list_uploads_gateway(agent_token)[1] or []
                new_ids = [b.get("batchId") for b in current if b.get("batchId") not in before_ids]
                if new_ids:
                    ui_batch_id = new_ids[0]
                    break
                time.sleep(0.5)
            if not ui_batch_id:
                raise AssertionError("UI 上传后批次列表没有出现新批次")
            result["uiBatchId"] = ui_batch_id
            ui_row = page.locator(f'li.batch-row[data-upload-batch="{ui_batch_id}"]')
            ui_row.wait_for(state="visible", timeout=30000)

            ui_row.locator('button:has-text("预览切块")').click()
            page.wait_for_selector(".kb-upload .chunk-card", timeout=30000)
            page.wait_for_timeout(400)
            page.screenshot(path=str(OUT / "workspace-kb-upload-preview.png"), full_page=True)
            result["shots"].append("workspace-kb-upload-preview.png")

            ui_epoch_before = gateway_epoch()
            ui_row.locator('button:has-text("发布并生效")').click()
            page.wait_for_function(
                "() => (document.querySelector('.kb-upload .upload-note')?.textContent || '').includes('发布成功')",
                timeout=180000)
            page.wait_for_timeout(900)
            result["checks"]["uiPublishedLabel"] = "已生效" in ui_row.inner_text()
            page.screenshot(path=str(OUT / "workspace-kb-published.png"), full_page=True)
            result["shots"].append("workspace-kb-published.png")

            detail_body = get_detail(agent_token, ui_batch_id)[1] or {}
            ui_rule_ids = [chunk.get("ruleId") for chunk in (detail_body.get("chunks") or [])]
            ui_rule_id = ui_rule_ids[0] if ui_rule_ids else ""
            result["uiRuleId"] = ui_rule_id
            result["uiTargetEpoch"] = detail_body.get("publishState")
            result["uiEpochBefore"] = ui_epoch_before
            result["uiEpochAfterPublish"] = gateway_epoch()

            page.locator('.kb-upload .chunk-card button:has-text("回溯引用")').first.click()
            page.wait_for_selector(".kb-upload .trace-card", timeout=30000)
            page.wait_for_timeout(400)
            page.screenshot(path=str(OUT / "workspace-kb-trace-after-publish.png"), full_page=True)
            result["shots"].append("workspace-kb-trace-after-publish.png")

            ui_row.locator("button.rollback-trigger").click()
            ui_row.locator('button:has-text("确认回滚")').wait_for(state="visible", timeout=30000)
            page.wait_for_timeout(300)
            page.screenshot(path=str(OUT / "workspace-kb-rollback-confirm.png"), full_page=True)
            result["shots"].append("workspace-kb-rollback-confirm.png")

            ui_row.locator('button:has-text("确认回滚")').click()
            page.wait_for_function(
                "() => (document.querySelector('.kb-upload .upload-note')?.textContent || '').includes('回滚成功')",
                timeout=180000)
            page.wait_for_timeout(900)
            result["checks"]["uiRolledBackLabel"] = "已回滚" in ui_row.inner_text()
            result["uiEpochAfterRollback"] = gateway_epoch()
            page.screenshot(path=str(OUT / "workspace-kb-rolled-back.png"), full_page=True)
            result["shots"].append("workspace-kb-rolled-back.png")

            status, body, _ = trace_rule(agent_token, ui_rule_id)
            result["uiTrace404"] = status == 404 and error_code(body) == "kb.upload.trace_not_found"

            page.set_input_files(".kb-upload input[type=file]", str(empty_md))
            page.locator(".kb-upload button.upload-submit").click()
            page.wait_for_selector(".kb-upload .upload-message", timeout=30000)
            error_text = page.locator(".kb-upload .upload-message").inner_text()
            result["checks"]["uiErrorMessage"] = "文件为空" in error_text
            page.wait_for_timeout(300)
            page.screenshot(path=str(OUT / "workspace-kb-upload-error.png"), full_page=True)
            result["shots"].append("workspace-kb-upload-error.png")

            result["checks"]["browserNoPageErrors"] = len(result["pageErrors"]) == 0
            browser.close()
        all_ok = all(result["checks"].values()) and result.get("uiTrace404", False)
        result["status"] = "PASS" if all_ok else "FAIL"
        result["reason"] = "" if all_ok else "browser checks failed"
    except Exception as failure:
        result["status"] = "FAIL"
        result["reason"] = f"{type(failure).__name__}: {failure}"
        result["pageErrors"].append(result["reason"])
    finally:
        for path in (ui_md, empty_md):
            try:
                path.unlink()
            except OSError:
                pass
        try:
            tmpdir.rmdir()
        except OSError:
            pass
    return result


def main() -> int:
    global GATEWAY, BIZMOCK, ES, QDRANT, INTERNAL, OPS_TOKEN
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:18082")
    parser.add_argument("--bizmock", default="http://127.0.0.1:18091")
    parser.add_argument("--es", default="http://127.0.0.1:19200")
    parser.add_argument("--qdrant", default="http://127.0.0.1:16333")
    parser.add_argument("--no-browser", action="store_true")
    args = parser.parse_args()
    GATEWAY = args.base.rstrip("/")
    BIZMOCK = args.bizmock.rstrip("/")
    ES = args.es.rstrip("/")
    QDRANT = args.qdrant.rstrip("/")

    env = load_env()
    password = env.get("SHOPPILOT_IDENTITY_DEMO_PASSWORD", "")
    INTERNAL = env.get("SHOPPILOT_INTERNAL_TOKEN", "")
    OPS_TOKEN = env.get("SHOPPILOT_OPS_TOKEN", "")
    if not password or not INTERNAL:
        raise SystemExit("缺少 SHOPPILOT_IDENTITY_DEMO_PASSWORD / SHOPPILOT_INTERNAL_TOKEN（.env 或环境变量）")

    payload: dict = {
        "generatedAt": now_iso(),
        "outcome": "RUNNING",
        "git": git_state(),
        "environment": {
            "gateway": GATEWAY, "bizmock": BIZMOCK, "es": ES, "qdrant": QDRANT,
            "llmMode": env.get("SHOPPILOT_LLM_MODE", ""),
        },
        "epochs": {},
        "markdown": {},
        "csv": {},
        "rollback": {},
        "tenantIsolation": {},
        "invalidUploads": [],
        "invalidAtomicity": {},
        "index": {},
        "browser": {},
        "checks": CHECKS,
    }
    try:
        # 0. 就绪与身份
        gw_status = http("GET", GATEWAY + "/actuator/health/readiness", timeout=30)[0]
        bm_status = http("GET", BIZMOCK + "/actuator/health/readiness", timeout=30)[0]
        es_status = http("GET", ES + "/", timeout=30)[0]
        qd_status = http("GET", QDRANT + "/readyz", timeout=30)[0]
        check("0a 网关/biz-mock/ES/Qdrant 就绪", gw_status == 200 and bm_status == 200 and es_status == 200 and qd_status == 200,
              f"gateway={gw_status} bizmock={bm_status} es={es_status} qdrant={qd_status}")

        agent_t1 = login_agent(TENANT, password)
        agent_t2 = login_agent(OTHER_TENANT, password)
        buyer_t1 = buyer_token(TENANT, CUSTOMER)
        buyer_t2 = buyer_token(OTHER_TENANT, CUSTOMER)
        check("0b T001/T002 坐席与买家身份就绪", True, "agent=T001/T002; buyer=T001/T002")

        epoch0 = gateway_epoch()
        payload["epochs"]["initial"] = epoch0
        print(f"initial kbEpoch={epoch0}")

        # 1. Markdown 上传与预览
        status, md_upload, md_raw = upload(
            agent_t1, MD_FILE, MD_CONTENT.encode("utf-8"), "text/markdown; charset=utf-8")
        check("1a Markdown 上传成功并生成 DRAFT 预览", status == 200 and isinstance(md_upload, dict)
              and md_upload.get("state") == "DRAFT" and md_upload.get("format") == "MD"
              and md_upload.get("entryCount") == 1 and bool(md_upload.get("chunks")),
              f"status={status} body={md_raw[:200]}")
        md_batch_id = md_upload["batchId"]
        md_entry = md_upload["entries"][0]
        md_chunk = md_upload["chunks"][0]
        md_entry_id = md_entry["id"]
        md_doc = md_chunk["doc"]
        md_rule_id = md_chunk["ruleId"]
        check("1b 预览 doc 为 rev-<条目id> 且 ruleId 非空", md_doc == f"rev-{md_entry_id}" and bool(md_rule_id)
              and md_entry.get("scope") == "SHOP", f"doc={md_doc} ruleId={md_rule_id}")

        d_status, md_detail, _ = get_detail(agent_t1, md_batch_id)
        d_chunks = (md_detail or {}).get("chunks") or []
        check("1c 刷新后 GET 详情仍按发布口径算出同一 ruleId",
              d_status == 200 and len(d_chunks) == len(md_upload["chunks"])
              and d_chunks[0]["ruleId"] == md_rule_id and d_chunks[0]["doc"] == md_doc,
              f"status={d_status} chunks={len(d_chunks)}")
        payload["markdown"].update({
            "batchId": md_batch_id, "sourceName": md_upload.get("sourceName"),
            "entryCount": md_upload.get("entryCount"), "chunkCount": md_upload.get("chunkCount"),
            "entryId": md_entry_id, "doc": md_doc, "ruleId": md_rule_id,
            "headingPath": md_chunk.get("headingPath"), "scope": md_entry.get("scope"),
        })

        # 2. 发布 Markdown → 新纪元
        epoch_before_md = gateway_epoch()
        payload["epochs"]["beforeMdPublish"] = epoch_before_md
        p_status, md_pub, md_pub_raw = publish_batch(agent_t1, md_batch_id)
        check("2a Markdown 批次发布成功并推进新纪元",
              p_status == 200 and isinstance(md_pub, dict) and md_pub.get("state") == "EFFECTIVE"
              and md_pub.get("publishState") == "EFFECTIVE" and md_pub.get("status") == "PUBLISHED"
              and md_pub.get("targetEpoch") == epoch_before_md + 1 and md_pub.get("kbEpoch") == md_pub.get("targetEpoch"),
              f"status={p_status} body={md_pub_raw[:200]}")
        md_epoch = int(md_pub["kbEpoch"])
        payload["epochs"]["mdEpoch"] = md_epoch
        check("2b 发布后网关 kbEpoch 等于 targetEpoch", gateway_epoch() == md_epoch, f"kbEpoch={gateway_epoch()}")
        md_detail2 = get_detail(agent_t1, md_batch_id)[1] or {}
        check("2c 发布后批次/条目为 PUBLISHED+EFFECTIVE 且 scope=SHOP",
              md_detail2.get("state") == "EFFECTIVE"
              and md_detail2["entries"][0].get("status") == "PUBLISHED"
              and md_detail2["entries"][0].get("publishState") == "EFFECTIVE"
              and int(md_detail2["entries"][0].get("publishTargetEpoch")) == md_epoch
              and md_detail2["entries"][0].get("scope") == "SHOP",
              f"state={md_detail2.get('state')}")

        rows = [r for r in admin_revisions() if r.get("feedbackId") == "kbup:" + md_batch_id]
        stored_tenants = sorted({r.get("tenantId") for r in rows})
        check("2d DB 行归属令牌租户 T001（front matter tenant_id=T002 被忽略）",
              len(rows) == 1 and stored_tenants == [TENANT] and rows[0].get("scope") == "SHOP"
              and rows[0].get("publishState") == "EFFECTIVE"
              and int(rows[0].get("publishTargetEpoch")) == md_epoch,
              f"rows={len(rows)} tenants={stored_tenants}")
        payload["markdown"].update({
            "targetEpoch": md_pub.get("targetEpoch"), "kbEpoch": md_epoch,
            "storedTenant": stored_tenants[0] if stored_tenants else "",
        })

        # 索引双写
        md_es_doc = es_doc(md_rule_id) or {}
        md_qdrant = qdrant_count(md_rule_id, md_epoch)
        payload["index"].update({
            "mdEsEpochAfterPublish": md_es_doc.get("kbEpoch"),
            "mdQdrantAfterPublish": md_qdrant,
        })
        check("2e 发布后 ES/Qdrant 均指向新纪元（当前纪元可命中）",
              int(md_es_doc.get("kbEpoch", -1)) == md_epoch
              and md_es_doc.get("tenantId") == TENANT and md_es_doc.get("scope") == "SHOP"
              and md_qdrant >= 1,
              f"esEpoch={md_es_doc.get('kbEpoch')} esTenant={md_es_doc.get('tenantId')} qdrant={md_qdrant}")

        # 3. trace 回溯 + 买家命中引用
        t_status, md_trace, md_trace_raw = trace_rule(agent_t1, md_rule_id)
        check("3a trace 按 ruleId 回溯到批次/条目/来源/纪元",
              t_status == 200 and isinstance(md_trace, dict)
              and md_trace.get("ruleId") == md_rule_id and md_trace.get("batchId") == md_batch_id
              and md_trace.get("entryId") == md_entry_id and md_trace.get("doc") == md_doc
              and md_trace.get("sourceName") == MD_FILE
              and int(md_trace.get("publishTargetEpoch")) == md_epoch
              and int(md_trace.get("currentKbEpoch")) == md_epoch
              and md_trace.get("scope") == "SHOP",
              f"status={t_status} body={md_trace_raw[:240]}")
        payload["markdown"].update({
            "traceBatchId": md_trace.get("batchId"), "traceEntryId": md_trace.get("entryId"),
            "traceSourceName": md_trace.get("sourceName"),
            "tracePublishTargetEpoch": md_trace.get("publishTargetEpoch"),
            "traceCurrentKbEpoch": md_trace.get("currentKbEpoch"),
            "traceScope": md_trace.get("scope"),
        })

        md_chat = buyer_chat(buyer_t1, MD_QUERY, "md-hit")
        md_cited, md_detail_hit = cited(md_chat["citations"], md_chat["citationDetails"], md_rule_id)
        check("3b T001 买家同问命中 Markdown FAQ，citationDetails 含 ruleId/doc",
              md_cited and (md_detail_hit or {}).get("doc") == md_doc,
              f"intent={md_chat.get('intent')} cache={md_chat.get('cacheLayer')} "
              f"citations={len(md_chat['citations'])} detail={md_detail_hit}")
        payload["markdown"].update({
            "buyerCited": md_cited, "buyerIntent": md_chat.get("intent"),
            "buyerCacheLayer": md_chat.get("cacheLayer"),
            "buyerDetailDoc": (md_detail_hit or {}).get("doc", ""),
            "buyerDetailHeading": (md_detail_hit or {}).get("heading", ""),
        })
        print(f"  buyer md chat: intent={md_chat.get('intent')} citations={len(md_chat['citations'])}")

        # 4. CSV 上传 → 发布 → 命中
        epoch_before_csv = gateway_epoch()
        payload["epochs"]["beforeCsvPublish"] = epoch_before_csv
        c_status, csv_upload, csv_raw = upload(
            agent_t1, CSV_FILE, CSV_CONTENT.encode("utf-8"), "text/csv; charset=utf-8")
        check("4a CSV 上传成功（带 BOM、带换行引号字段）并生成预览",
              c_status == 200 and isinstance(csv_upload, dict) and csv_upload.get("format") == "CSV"
              and csv_upload.get("state") == "DRAFT" and csv_upload.get("entryCount") == 1
              and bool(csv_upload.get("chunks")),
              f"status={c_status} body={csv_raw[:200]}")
        csv_batch_id = csv_upload["batchId"]
        csv_entry_id = csv_upload["entries"][0]["id"]
        csv_rule_id = csv_upload["chunks"][0]["ruleId"]
        csv_doc = csv_upload["chunks"][0]["doc"]
        payload["csv"].update({
            "batchId": csv_batch_id, "entryCount": csv_upload.get("entryCount"),
            "chunkCount": csv_upload.get("chunkCount"), "entryId": csv_entry_id,
            "doc": csv_doc, "ruleId": csv_rule_id,
        })

        cp_status, csv_pub, csv_pub_raw = publish_batch(agent_t1, csv_batch_id)
        check("4b CSV 批次发布成功并推进新纪元",
              cp_status == 200 and isinstance(csv_pub, dict) and csv_pub.get("state") == "EFFECTIVE"
              and csv_pub.get("targetEpoch") == epoch_before_csv + 1
              and csv_pub.get("kbEpoch") == csv_pub.get("targetEpoch"),
              f"status={cp_status} body={csv_pub_raw[:200]}")
        csv_epoch = int(csv_pub["kbEpoch"])
        payload["csv"].update({"targetEpoch": csv_pub.get("targetEpoch"), "kbEpoch": csv_epoch})

        csv_chat = buyer_chat(buyer_t1, CSV_QUERY, "csv-hit")
        csv_cited, csv_detail_hit = cited(csv_chat["citations"], csv_chat["citationDetails"], csv_rule_id)
        check("4c T001 买家命中 CSV FAQ（citationDetails 含 ruleId/doc）",
              csv_cited and (csv_detail_hit or {}).get("doc") == csv_doc,
              f"intent={csv_chat.get('intent')} citations={len(csv_chat['citations'])}")
        payload["csv"].update({
            "buyerCited": csv_cited, "buyerDetailDoc": (csv_detail_hit or {}).get("doc", ""),
            "buyerIntent": csv_chat.get("intent"),
        })

        md_chat2 = buyer_chat(buyer_t1, MD_QUERY, "md-after-csv")
        prior_still, _ = cited(md_chat2["citations"], md_chat2["citationDetails"], md_rule_id)
        check("4d CSV 发布后上一 Markdown 批次仍被引用", prior_still,
              f"intent={md_chat2.get('intent')} citations={len(md_chat2['citations'])}")
        payload["csv"]["priorStillCited"] = prior_still

        csv_es_doc = es_doc(csv_rule_id) or {}
        csv_qdrant = qdrant_count(csv_rule_id, csv_epoch)
        payload["index"].update({
            "csvEsEpochAfterPublish": csv_es_doc.get("kbEpoch"),
            "csvQdrantAfterPublish": csv_qdrant,
        })
        check("4e CSV 发布后 ES/Qdrant 双写当前纪元",
              int(csv_es_doc.get("kbEpoch", -1)) == csv_epoch and csv_qdrant >= 1,
              f"esEpoch={csv_es_doc.get('kbEpoch')} qdrant={csv_qdrant}")

        # 5. 回滚 CSV → 旧内容不再命中、上一有效状态恢复
        epoch_before_rollback = gateway_epoch()
        payload["epochs"]["beforeRollback"] = epoch_before_rollback
        r_status, rollback, rb_raw = rollback_batch(agent_t1, csv_batch_id)
        check("5a CSV 批次回滚成功并推进新纪元",
              r_status == 200 and isinstance(rollback, dict)
              and rollback.get("state") == "ROLLED_BACK" and rollback.get("publishState") == "ROLLED_BACK"
              and rollback.get("status") == "REJECTED"
              and rollback.get("targetEpoch") == epoch_before_rollback + 1
              and rollback.get("kbEpoch") == rollback.get("targetEpoch"),
              f"status={r_status} body={rb_raw[:200]}")
        rollback_epoch = int(rollback["kbEpoch"])
        payload["rollback"].update({
            "targetEpoch": rollback.get("targetEpoch"), "kbEpoch": rollback_epoch,
            "state": rollback.get("state"), "publishState": rollback.get("publishState"),
        })
        check("5b 回滚后网关 kbEpoch 等于 targetEpoch", gateway_epoch() == rollback_epoch, f"kbEpoch={gateway_epoch()}")
        rb_status, rb_detail, rb_detail_raw = internal("GET", f"/api/knowledge/uploads/{csv_batch_id}", TENANT)
        rb_entries = rb_detail.get("entries", []) if isinstance(rb_detail, dict) else []
        check("5c DB 行整批为 REJECTED+ROLLED_BACK",
              rb_status == 200 and rb_detail.get("state") == "ROLLED_BACK"
              and len(rb_entries) == 1 and rb_entries[0].get("status") == "REJECTED"
              and rb_entries[0].get("publishState") == "ROLLED_BACK",
              f"status={rb_status} rows={len(rb_entries)} body={rb_detail_raw[:160]}")

        rt_status, rt_body, _ = trace_rule(agent_t1, csv_rule_id)
        check("5d 回滚后 CSV ruleId trace 404 kb.upload.trace_not_found",
              rt_status == 404 and error_code(rt_body) == "kb.upload.trace_not_found",
              f"status={rt_status} code={error_code(rt_body)}")
        payload["rollback"]["csvTrace404"] = rt_status == 404 and error_code(rt_body) == "kb.upload.trace_not_found"

        csv_chat_after = buyer_chat(buyer_t1, CSV_QUERY, "csv-after-rollback")
        csv_still, csv_stale_detail = cited(csv_chat_after["citations"], csv_chat_after["citationDetails"], csv_rule_id)
        check("5e 回滚后 T001 买家再问 CSV 问题不再命中旧 ruleId",
              not csv_still and csv_stale_detail is None,
              f"intent={csv_chat_after.get('intent')} cache={csv_chat_after.get('cacheLayer')} "
              f"citations={len(csv_chat_after['citations'])}")
        payload["rollback"]["csvNoLongerCited"] = not csv_still
        payload["rollback"]["csvIntentAfter"] = csv_chat_after.get("intent")
        payload["rollback"]["csvCacheLayerAfter"] = csv_chat_after.get("cacheLayer")

        md_chat_after = buyer_chat(buyer_t1, MD_QUERY, "md-after-rollback")
        md_still, md_hit_after = cited(md_chat_after["citations"], md_chat_after["citationDetails"], md_rule_id)
        check("5f 回滚后上一有效状态（Markdown 批次）仍被买家引用",
              md_still and (md_hit_after or {}).get("doc") == md_doc,
              f"intent={md_chat_after.get('intent')} citations={len(md_chat_after['citations'])}")
        payload["rollback"]["mdStillCited"] = md_still

        mt_status, md_trace_after, _ = trace_rule(agent_t1, md_rule_id)
        check("5g 回滚后 Markdown ruleId 仍可回溯，当前纪元为回滚后纪元",
              mt_status == 200 and int(md_trace_after.get("currentKbEpoch")) == rollback_epoch
              and int(md_trace_after.get("publishTargetEpoch")) == md_epoch,
              f"status={mt_status} current={md_trace_after.get('currentKbEpoch')} publish={md_trace_after.get('publishTargetEpoch')}")
        payload["rollback"]["mdTraceCurrentEpoch"] = md_trace_after.get("currentKbEpoch")

        # 索引侧：旧块按纪元过滤失效，MD 仍在新纪元
        csv_es_after = es_doc(csv_rule_id) or {}
        md_es_after = es_doc(md_rule_id) or {}
        csv_qdrant_after = qdrant_count(csv_rule_id, rollback_epoch)
        md_qdrant_after = qdrant_count(md_rule_id, rollback_epoch)
        payload["index"].update({
            "rollbackEpoch": rollback_epoch,
            "csvEsEpochAfterRollback": csv_es_after.get("kbEpoch"),
            "csvQdrantAfterRollback": csv_qdrant_after,
            "mdEsEpochAfterRollback": md_es_after.get("kbEpoch"),
            "mdQdrantAfterRollback": md_qdrant_after,
        })
        check("5h 回滚不物理删旧块但当前纪元过滤掉 CSV，Markdown 已在新纪元",
              int(csv_es_after.get("kbEpoch", -1)) == csv_epoch
              and int(md_es_after.get("kbEpoch", -1)) == rollback_epoch
              and csv_qdrant_after == 0 and md_qdrant_after >= 1,
              f"csvEs={csv_es_after.get('kbEpoch')} mdEs={md_es_after.get('kbEpoch')} "
              f"csvQ={csv_qdrant_after} mdQ={md_qdrant_after}")

        # 6. 异常文件矩阵：全部明确 4xx，DB/索引零变化
        matrix, atomicity = run_invalid_matrix(agent_t1)
        payload["invalidUploads"] = matrix
        payload["invalidAtomicity"] = atomicity
        check("6a 异常文件矩阵全部返回预期 4xx 与错误码",
              all(row["ok"] for row in matrix),
              f"{sum(1 for r in matrix if r['ok'])}/{len(matrix)}")
        check("6b 异常上传不落任何半成品（DB 行/批次/ES/Qdrant/纪元均不变）",
              atomicity["adminRevisionsBefore"] == atomicity["adminRevisionsAfter"]
              and atomicity["uploadBatchesBefore"] == atomicity["uploadBatchesAfter"]
              and atomicity["uploadRowsBefore"] == atomicity["uploadRowsAfter"]
              and atomicity["esBefore"] == atomicity["esAfter"]
              and atomicity["qdrantBefore"] == atomicity["qdrantAfter"]
              and atomicity["epochBefore"] == atomicity["epochAfter"]
              and atomicity["gatewayBatchListBefore"] == atomicity["gatewayBatchListAfter"],
              json.dumps(atomicity, ensure_ascii=False))

        # 7. 跨租户隔离
        iso: dict = {}
        ep_before_cross = gateway_epoch()
        d2_status, d2_body, _ = get_detail(agent_t2, md_batch_id)
        p2_status, p2_body, _ = publish_batch(agent_t2, md_batch_id)
        r2_status, r2_body, _ = rollback_batch(agent_t2, md_batch_id)
        iso["detailStatus"] = d2_status
        iso["publishStatus"] = p2_status
        iso["rollbackStatus"] = r2_status
        iso["allNotFound"] = all(
            status == 404 and error_code(body) == "upload.not_found"
            for status, body in ((d2_status, d2_body), (p2_status, p2_body), (r2_status, r2_body)))
        check("7a T002 跨租户 preview/publish/rollback 一律 404 upload.not_found",
              iso["allNotFound"], f"get={d2_status} publish={p2_status} rollback={r2_status}")
        t1_state = (get_detail(agent_t1, md_batch_id)[1] or {}).get("state")
        iso["t001StateUnchanged"] = t1_state == "EFFECTIVE" and gateway_epoch() == ep_before_cross
        check("7b 跨租户尝试不改 T001 批次状态和 kbEpoch",
              iso["t001StateUnchanged"], f"state={t1_state} epoch={gateway_epoch()}")

        tr2_status, tr2_body, _ = trace_rule(agent_t2, md_rule_id)
        iso["traceStatus"] = tr2_status
        iso["traceCode"] = error_code(tr2_body)
        check("7c T002 对 T001 ruleId trace 404 kb.upload.trace_not_found",
              tr2_status == 404 and iso["traceCode"] == "kb.upload.trace_not_found",
              f"status={tr2_status} code={iso['traceCode']}")

        list_t2_status, list_t2_body, _ = list_uploads_gateway(agent_t2)
        t2_ids = [b.get("batchId") for b in (list_t2_body or [])] if isinstance(list_t2_body, list) else []
        iso["t2ListContainsT1"] = md_batch_id in t2_ids or csv_batch_id in t2_ids
        check("7d T002 上传列表不含 T001 批次", list_t2_status == 200 and not iso["t2ListContainsT1"],
              f"status={list_t2_status} batches={len(t2_ids)}")

        int2_status, int2_body, _ = internal("GET", f"/api/knowledge/uploads/{md_batch_id}", OTHER_TENANT)
        iso["internalGetStatus"] = int2_status
        check("7e 内部租户 API 跨租户读批次 404",
              int2_status == 404 and error_code(int2_body) == "upload.not_found",
              f"status={int2_status} code={error_code(int2_body)}")
        t2_internal_ids = [b.get("batchId") for b in internal_uploads(OTHER_TENANT)]
        check("7f 内部租户列表不含 T001 批次",
              md_batch_id not in t2_internal_ids and csv_batch_id not in t2_internal_ids,
              f"batches={len(t2_internal_ids)}")

        t2_chat = buyer_chat(buyer_t2, MD_QUERY, "t2-same-question")
        t2_cited, _ = cited(t2_chat["citations"], t2_chat["citationDetails"], md_rule_id)
        iso["t1BuyerCited"] = md_cited
        iso["t2BuyerNotCited"] = not t2_cited
        iso["t2CitationCount"] = len(t2_chat["citations"])
        check("7g T001/T002 买家同问：T002 不命中 T001 的 SHOP 上传块",
              md_cited and not t2_cited,
              f"t1Cited={md_cited} t2Cited={t2_cited} t2Citations={len(t2_chat['citations'])}")

        b_list_status, b_list_body, b_list_raw = list_uploads_gateway(buyer_t1)
        b_pub_status, b_pub_body, b_pub_raw = publish_batch(buyer_t1, md_batch_id)
        iso["buyerListStatus"] = b_list_status
        iso["buyerPublishStatus"] = b_pub_status
        iso["buyerCode"] = error_code(b_list_body) or error_code(b_pub_body)
        iso["buyerBodyNoBatch"] = md_batch_id not in b_list_raw and md_batch_id not in b_pub_raw
        check("7h 买家 token 访问上传/发布端点 403 role.denied 且不泄露批次内容",
              b_list_status == 403 and b_pub_status == 403
              and error_code(b_list_body) == "role.denied" and error_code(b_pub_body) == "role.denied"
              and iso["buyerBodyNoBatch"],
              f"list={b_list_status} publish={b_pub_status} code={iso['buyerCode']}")
        payload["tenantIsolation"] = iso

        # 8. 浏览器证据（工作台）
        if args.no_browser:
            payload["browser"] = {"status": "SKIP", "reason": "--no-browser 指定跳过", "shots": []}
        else:
            browser = run_browser_demo(agent_t1, md_batch_id, payload["epochs"])
            payload["browser"] = browser
            if browser.get("status") == "SKIP":
                print(f"[SKIP] 浏览器证据：{browser.get('reason')}")
            else:
                check("8a 工作台截图链路（预览/回溯/上传/发布/回滚/错误提示）",
                      browser.get("status") == "PASS",
                      f"status={browser.get('status')} reason={browser.get('reason')}")
                check("8b UI 发布/回滚确实推进纪元",
                      browser.get("uiEpochAfterPublish") == browser.get("uiEpochBefore", -99) + 1
                      and browser.get("uiEpochAfterRollback") == browser.get("uiEpochAfterPublish", -99) + 1,
                      f"before={browser.get('uiEpochBefore')} publish={browser.get('uiEpochAfterPublish')} "
                      f"rollback={browser.get('uiEpochAfterRollback')}")

        payload["outcome"] = "PASS"
        payload["checks"] = CHECKS
        write_evidence(payload)
        print(f"wrote demo evidence to {OUT}")
        return 0 if payload["outcome"] == "PASS" else 1
    except Exception as failure:
        payload["outcome"] = "FAIL"
        payload["error"] = f"{type(failure).__name__}: {failure}"
        payload["checks"] = CHECKS
        write_evidence(payload)
        print(f"DEMO FAILED: {payload['error']}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
