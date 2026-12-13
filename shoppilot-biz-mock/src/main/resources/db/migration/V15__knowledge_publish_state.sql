-- B14-SP / ADR 0092：知识修订发布即生效的发布子状态。
--
-- publishState 与既有 status（DRAFT/PUBLISHED/REJECTED）正交，不推翻单向流转：
--   PUBLISHED + PENDING   = 发布已受理，网关编排中
--   PUBLISHED + EFFECTIVE = 两路已写、纪元已推进（终态）
--   PUBLISHED + FAILED    = 写失败或纪元校验失败，原 id 可重试
-- publishTargetEpoch 记下首次发布锁内算出的目标纪元；FAILED 重试若发现该纪元已陈旧，
-- 网关会在新纪元下重写两路，但同一修订仍只推一次纪元。
-- publishError 存失败原因（含 rollback_pending 标记），前端显示「失败，可重试」。
--
-- 只 ALTER 既有 knowledge_revisions 表，不新建表（契约 §4.4 / Forbidden 3）。

alter table knowledge_revisions add column publish_state varchar(16);
alter table knowledge_revisions add column publish_target_epoch bigint;
alter table knowledge_revisions add column publish_error varchar(500);
