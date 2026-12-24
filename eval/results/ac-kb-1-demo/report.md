# AC-KB-1 演示证据：FAQ 上传 → 预览 → 发布新纪元 → 引用回溯 → 回滚

- 生成时间：2026-12-24T08:29:43.021177Z
- 结果：**PASS**（37/37 项检查通过）
- 环境：网关 `http://127.0.0.1:18082`；biz-mock `http://127.0.0.1:18091`；ES `http://127.0.0.1:19200`；Qdrant `http://127.0.0.1:16333`；`SHOPPILOT_LLM_MODE=demo`（本分支 fat jar，隔离端口；Redis/ES/Qdrant/Ollama 复用本机）
- 租户/买家：`T001` / `T002` / `C001`（仓库合成演示数据）
- 运行时代码：`159d04f5e7211e1bb5701541110f8ad9d5ad0f23`；工作区改动 0 项（证据与 HEAD 绑定；最终以 PR HEAD + 独立 Verifier 复跑为准）
- 绑定关系：本证据在代码提交 `159d04f5e7211e1bb5701541110f8ad9d5ad0f23` 的干净工作树上采集；随后用于落库本证据并同步文档的 commit 仅改动 `eval/results/ac-kb-1-demo/**` 与 `docs/**`，不改变功能源码、静态构建产物、迁移或依赖。

## 主链（Markdown + CSV）

- Markdown 批次：`umy1awezk9748dfe6-ac-kb-1-md.md`（`ac-kb-1-md.md`，1 条 / 1 块，scope=SHOP，storedTenant=T001；front matter 里的 `tenant_id: T002` 被忽略）
- 预览 `ruleId`/`doc`：`c16d84b8c0efa5204db1304bcb6eeecd8630acb34534eda246b7dcf47cb92b13` / `rev-KUab4eca3067624c4993c8afccb17b3f90`；发布 targetEpoch=57、kbEpoch=57，发布前 kbEpoch=56；发布后纪元推进 +1。
- T001 买家同问命中：citations 含该 ruleId=True；citationDetails 命中 doc=rev-KUab4eca3067624c4993c8afccb17b3f90、heading=`上门取件`；intent=POLICY_RETURN，cacheLayer=NONE。
- trace 回溯：批次=`umy1awezk9748dfe6-ac-kb-1-md.md`、条目=`KUab4eca3067624c4993c8afccb17b3f90`、source=`ac-kb-1-md.md`、publishTargetEpoch=57、currentKbEpoch=57；scope=SHOP。
- CSV 批次：`umy1axfared8a3127-ac-kb-1-csv.csv`（`ac-kb-1-csv.csv`，1 条 / 1 块）；targetEpoch=58、kbEpoch=58；T001 买家命中 CSV ruleId=True（doc=rev-KU4c7fb7682921448a9a2f769c208cde1e），同一时刻 Markdown 批次仍命中=True。
- 回滚 CSV 批次：targetEpoch=59、kbEpoch=59（回滚前 58）；批次状态 `ROLLED_BACK` / `ROLLED_BACK`。
- 回滚后：CSV ruleId trace 404=`True`；T001 买家再问 CSV 问题不再命中 CSV ruleId=`True`；上一有效状态（Markdown 批次）仍被引用=`True`，Markdown trace 仍可回溯（currentKbEpoch=59）。

## 异常文件矩阵（明确 4xx 且不落半成品）

| 文件 | HTTP | 返回码 | 期望 | 结果 |
| --- | --- | --- | --- | --- |
| `empty.md` | 400 | `kb.upload.empty` | `kb.upload.empty` | PASS |
| `oversize.md` | 413 | `kb.upload.too_large` | `kb.upload.too_large` | PASS |
| `bad-utf8.md` | 400 | `kb.upload.encoding` | `kb.upload.encoding` | PASS |
| `missing-col.csv` | 400 | `kb.upload.csv_header` | `kb.upload.csv_header` | PASS |
| `wrong-order.csv` | 400 | `kb.upload.csv_header` | `kb.upload.csv_header` | PASS |
| `header-only.csv` | 400 | `kb.upload.empty` | `kb.upload.empty` | PASS |
| `bad-quote.csv` | 400 | `kb.upload.csv_quote` | `kb.upload.csv_quote` | PASS |
| `row-mismatch.csv` | 400 | `kb.upload.csv_row` | `kb.upload.csv_row` | PASS |
| `bad-intent.csv` | 400 | `kb.upload.entry_invalid` | `kb.upload.entry_invalid` | PASS |
| `bad-format.txt` | 400 | `kb.upload.format` | `kb.upload.format` | PASS |
| `scope.md` | 400 | `kb.upload.scope_forbidden` | `kb.upload.scope_forbidden` | PASS |

- 不做任何写入：异常矩阵前后，biz-mock PUBLISHED 修订行 1 → 1；T001 上传批次 2 → 2（上传行数 2 → 2）；ES 文档 162 → 162；Qdrant 点 162 → 162；kbEpoch 59 → 59。

## 跨租户隔离

- T002 坐席访问 T001 批次：preview/get=404、publish=404、rollback=404；返回码均 `upload.not_found`=True，且 T001 批次状态保持 `True`。
- T002 trace T001 ruleId=404（`kb.upload.trace_not_found`）；T002 上传列表含 T001 批次=False；内部 tenant API 跨租户读取=404。
- T002 买家与 T001 同问：T001 命中 T001 ruleId=True；T002 不命中 T001 ruleId=True（T002 citations=5 条）。
- 买家 token 访问上传/发布端点：HTTP 403 / 403（`role.denied`），响应不含批次内容=True。

## 索引状态（两路 + 纪元过滤）

- Markdown 发布后：ES `_doc/c16d84b8c0efa5204db1304bcb6eeecd8630acb34534eda246b7dcf47cb92b13` kbEpoch=57，Qdrant 当前纪元命中数=1（期望 1）。
- CSV 发布后：ES kbEpoch=58，Qdrant 当前纪元命中数=1。
- 回滚后：ES 中 CSV 旧文档仍保留但 kbEpoch=58 ≠ 当前 59；Qdrant 当前纪元 CSV 命中数=0（期望 0）；Markdown 当前纪元 ES kbEpoch=59、Qdrant 命中数=1。

## 浏览器证据（工作台知识页）

- 结果：PASS；截图目录：`eval/results/ac-kb-1-demo/`。
- 截图：[`workspace-kb-preview.png`](workspace-kb-preview.png)
- 截图：[`workspace-kb-trace.png`](workspace-kb-trace.png)
- 截图：[`workspace-kb-upload-preview.png`](workspace-kb-upload-preview.png)
- 截图：[`workspace-kb-published.png`](workspace-kb-published.png)
- 截图：[`workspace-kb-trace-after-publish.png`](workspace-kb-trace-after-publish.png)
- 截图：[`workspace-kb-rollback-confirm.png`](workspace-kb-rollback-confirm.png)
- 截图：[`workspace-kb-rolled-back.png`](workspace-kb-rolled-back.png)
- 截图：[`workspace-kb-upload-error.png`](workspace-kb-upload-error.png)
- UI 批次：`umy1azbj041918d01-ac-kb-1-ui.md`；发布 label 显示已生效=True；回滚 label 显示已回滚=True；回溯卡含批次=True；空文件错误提示=True；pageerror 数量=0。
- UI 批次回滚后 API 复核：trace 404=True。

## 边界与未决

- 本证据跑在本机隔离端口的分支栈上，复用本机 Redis/ES/Qdrant/Ollama 与共享 `kbEpoch`；不是生产/容器验收。
- 买家问答在 `SHOPPILOT_LLM_MODE=demo`（确定性意图感知模板，非真实模型质量证据），检索/引用/双写/状态/审计为确定性读数。
- 截图为 Playwright 对当前渲染结果的捕获；它只证「这一刻页面长这样」，不代表审美确认。
- 实现方不自宣验收通过；待独立 Verifier 重跑与 Shing 批准。未合并、未部署。

## 复跑方式

```powershell
# 以独立端口启动本分支 gateway/biz-mock（共用本机 Redis/ES/Qdrant/Ollama 与 .env 凭证）：
python eval/results/ac-kb-1-demo/run_demo.py --base http://127.0.0.1:18082 --bizmock http://127.0.0.1:18091 --es http://127.0.0.1:19200 --qdrant http://127.0.0.1:16333
```

脚本只使用仓库合成演示数据；口令/令牌不写入证据。完整机器可读结果见 `demo-evidence.json`。
