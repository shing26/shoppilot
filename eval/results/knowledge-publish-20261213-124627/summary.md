# B14-SP 发布即生效演示 20261213-124627

- 耗时：101.1s
- 成功路径修订：KR1797137192282-0（target=31 / kbEpoch=31）
- 失败重试修订：KR1797137243691-1（失败时纪元 31 不变；重试 target=32）
- 发布前旧政策引用数：0；发布后旧政策引用数：5
- target 纪元快照块数：ES=112 / Qdrant=112
- 完整快照重建耗时：成功路径 43.7s / 失败重试 42.9s

| 检查 | 结果 | 细节 |
| --- | --- | --- |
| 0 栈与索引就绪（网关/biz-mock/ES/Qdrant） | PASS | docs=0 |
| 0b 坐席登录 + 买家身份就绪 | PASS | role=AGENT |
| 1 发布前买家问答可用且能检索到旧语料 | FAIL | status=200 citations=0 |
| 1b 点踩落行并进复核队列 | PASS | feedbackId=FB1797137191508-0 |
| 1c 复核完成（REVIEWED） | PASS | status=200 |
| 1d 附稿成功且为 DRAFT | PASS | revisionId=KR1797137192282-0 |
| 2 发布返回 EFFECTIVE，target 与 kbEpoch 相同且 = 发布前 + 1 | PASS | status=200 target=31 kbEpoch=31（发布前 30） |
| 2b 列表三态为 EFFECTIVE（前端数据源） | PASS | publishState=EFFECTIVE status=PUBLISHED |
| 2a target 纪元完整快照：两路块数相等且非空 | PASS | ES=112 Qdrant=112 target=31 |
| 2c 双写：两路 ruleId 集合相等且非空 | PASS | ES=1 Qdrant=1 |
| 2d 两路 kb_epoch 都等于 target | PASS | ES=31 Qdrant=31 target=31 |
| 2e 新块正文是修订原文（含精确子串） | PASS | 含「本店破损理赔按 48 小时受理：签收后 48 小时内拍照可申请全额理赔。」 |
| 3 发布后立刻提问引用新条款 | PASS | citations=6 命中新 ruleId=1 cacheLayer=NONE degraded=False |
| 3b 重复提问走缓存仍引用新条款 | PASS | cacheLayer=L1 命中新 ruleId=1 |
| 3c 发布后旧政策仍可检索 | PASS | citations=5（发布前 0） |
| 4 第二条修订附稿为 DRAFT | PASS | revisionId=KR1797137243691-1 |
| 4b ES 故障 seam 已起（policy_rules 写块） | PASS | index.blocks.write=true |
| 4c 发布失败返回 502（downstream_unreachable） | PASS | status=502 code=downstream_unreachable |
| 4d 捕获到 PENDING「发布中…」 | PASS | 轮询列表命中 |
| 4e 状态 FAILED、错误可读、纪元不变 | PASS | publishState=FAILED kbEpoch=31（失败前 31） error=ES PUT /policy_rules/_doc/8b077aa0f2eabb5914508af6ea72a33579fbdb61feb8b6e90f15536a1c559bd9?refresh=true -> 403 {"error":{"root_cause":[{"type":"cluster_block_exception","reason":"index [policy_rules] blocked by: [FORBIDDEN/8/index write (api)];"}],"type":"cluster_block_exception","reason":"index [policy_rules] blocked by: [FORBIDDEN/8/index write (api)];"},"status":403} |
| 4f 失败回滚：Qdrant 与 ES 都没有本次新块 | PASS | ES=0 Qdrant=0 |
| 4g 故障 seam 已解除 | PASS | index.blocks.write=false |
| 4h 原 id 重试成功，纪元 +1 | PASS | status=200 target=32 kbEpoch=32 |
| 4i 重试后两路块齐全且同集 | PASS | ES=1 Qdrant=1 target=32 |
| 5 已生效修订再次发布 → 409 | PASS | status=409 error=revision.effective |
| 5b PUBLISHED / EFFECTIVE / PUBLISH_FAILED 审计各一条 | PASS | published=1 effective=1 failed=1 |
| 5c EFFECTIVE 审计 detail 含 targetEpoch / kbEpoch / result | PASS | targetEpoch=31; kbEpoch=31; result=EFFECTIVE |
| 5d FAILED 审计 detail 的 kbEpoch 是失败时现值（不是 target） | PASS | targetEpoch=32; kbEpoch=31; result=FAILED; error=ES PUT /policy_rules/_doc/8b077aa0f2eabb5914508af6ea72a33579fbdb61feb8b6e90f15536a1c559bd9?refresh=true -> 403 {"error":{"root_cause":[{"type":"cluster_block_exception","reason":"index [policy_rules] blo... |
| 5e 计数器增量符合动作数（filed≥2 / published≥2 / retried≥1 / effective≥2） | PASS | filed=2 published=2 retried=1 effective=2 |
| 5f 前端产物含三态文案与 data-publish-state | PASS | pending=True effective=True failed=True attr=True |
| 6 三分钟内完成（AC10） | PASS | elapsed=101.1s |

## 残留风险
- 同步完整快照重建时延进入发布请求（历史全量 ingest ~32s），大语料/慢模型可能超时；本次实测见 publishDurationsSeconds。
- 多实例 KbEpoch 有最多 5 秒陈旧窗口（契约 §9.3），本脚本单实例演示未覆盖。
- DEMO 用 ES write block 模拟 ES 故障；真实 ES 宕机的 DNS/连接错误路径由 JVM 用例覆盖，未在本脚本实测。
