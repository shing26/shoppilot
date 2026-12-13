-- B14-SP / ADR 0092：知识修订发布即生效的发布子状态（PostgreSQL 侧）。
-- 与 H2 侧 V15 逐字同义；PostgresMigrationParityTest 钉住两侧版本集一致。

alter table knowledge_revisions add column publish_state varchar(16);
alter table knowledge_revisions add column publish_target_epoch bigint;
alter table knowledge_revisions add column publish_error varchar(500);
