# B14-SP 发布即生效演示 20261213-045553

- 耗时：17.5s
- 成功路径修订：KR1797108959887-0（target=26 / kbEpoch=26）
- 失败重试修订：KR1797108968631-1（失败时纪元 26 不变；重试 target=27）
- 发布前旧政策引用数：5；发布后旧政策引用数：0

| 检查 | 结果 | 细节 |
| --- | --- | --- |
| 0 栈与索引就绪（网关/biz-mock/ES/Qdrant） | PASS | docs=0 |
| 0b 坐席登录 + 买家身份就绪 | PASS | role=AGENT |
| 1 发布前买家问答可用且能检索到旧语料 | PASS | status=200 citations=5 |
| 1b 点踩落行并进复核队列 | PASS | feedbackId=FB1797108957969-0 |
| 1c 复核完成（REVIEWED） | PASS | status=200 |
| 1d 附稿成功且为 DRAFT | PASS | revisionId=KR1797108959887-0 |
| 2 发布返回 EFFECTIVE，target 与 kbEpoch 相同且 = 发布前 + 1 | PASS | status=200 target=26 kbEpoch=26（发布前 25） |
| 2b 列表三态为 EFFECTIVE（前端数据源） | PASS | publishState=EFFECTIVE status=PUBLISHED |
| 2c 双写：两路 ruleId 集合相等且非空 | PASS | ES=1 Qdrant=1 |
| 2d 两路 kb_epoch 都等于 target | PASS | ES=26 Qdrant=26 target=26 |
| 2e 新块正文是修订原文（含精确子串） | PASS | 含「本店破损理赔按 48 小时受理：签收后 48 小时内拍照可申请全额理赔。」 |
| 3 发布后立刻提问引用新条款 | PASS | citations=1 命中新 ruleId=1 cacheLayer=NONE degraded=False |
| 3b 重复提问走缓存仍引用新条款 | PASS | cacheLayer=L1 命中新 ruleId=1 |
| 4 第二条修订附稿为 DRAFT | PASS | revisionId=KR1797108968631-1 |
| 4b ES 故障 seam 已起（policy_rules 写块） | PASS | index.blocks.write=true |
| 4c 发布失败返回 502（downstream_unreachable） | PASS | status=502 code=downstream_unreachable |
| 4d 捕获到 PENDING「发布中…」 | PASS | 轮询列表命中 |
| 4e 状态 FAILED、错误可读、纪元不变 | PASS | publishState=FAILED kbEpoch=26（失败前 26） error=ES PUT /policy_rules/_doc/5401760b4dc688cbb4906f7020a0fd4680e7cff7b9655dcedf11309b16ae28a4?refresh=true -> 403 {"error":{"root_cause":[{"type":"cluster_block_exception","reason":"index [policy_rules] blocked by: [FORBIDDEN/8/index write (api)];"}],"type":"cluster_block_exception","reason":"index [policy_rules] blocked by: [FORBIDDEN/8/index write (api)];"},"status":403} |
| 4f 失败回滚：Qdrant 与 ES 都没有本次新块 | PASS | ES=0 Qdrant=0 |
| 4g 故障 seam 已解除 | PASS | index.blocks.write=false |
| 4h 原 id 重试成功，纪元 +1 | PASS | status=200 target=27 kbEpoch=27 |
| 4i 重试后两路块齐全且同集 | PASS | ES=1 Qdrant=1 target=27 |
| 5 已生效修订再次发布 → 409 | PASS | status=409 error=revision.effective |
| 5b PUBLISHED / EFFECTIVE / PUBLISH_FAILED 审计各一条 | PASS | published=1 effective=1 failed=1 |
| 5c EFFECTIVE 审计 detail 含 targetEpoch / kbEpoch / result | PASS | targetEpoch=26; kbEpoch=26; result=EFFECTIVE |
| 5d FAILED 审计 detail 的 kbEpoch 是失败时现值（不是 target） | PASS | targetEpoch=27; kbEpoch=26; result=FAILED; error=ES PUT /policy_rules/_doc/5401760b4dc688cbb4906f7020a0fd4680e7cff7b9655dcedf11309b16ae28a4?refresh=true -> 403 {"error":{"root_cause":[{"type":"cluster_block_exception","reason":"index [policy_rules] blo... |
| 5e 计数器增量符合动作数（filed≥2 / published≥2 / retried≥1 / effective≥2） | PASS | filed=2 published=2 retried=1 effective=2 |
| 5f 前端产物含三态文案与 data-publish-state | PASS | pending=True effective=True failed=True attr=True |
| 6 三分钟内完成（AC10） | PASS | elapsed=17.5s |

## 残留风险
- 精确 kb_epoch 过滤 + 单条发布只写本条 → 发布后旧语料在下次全量 ingest 前不可检索；本次实测 oldPolicyAfterPublish 引用数见 chats。
- 多实例 KbEpoch 有最多 5 秒陈旧窗口（契约 §9.3），本脚本单实例演示未覆盖。
- DEMO 用 ES write block 模拟 ES 故障；真实 ES 宕机的 DNS/连接错误路径由 JVM 用例覆盖，未在本脚本实测。
