-- SP-2: 一次回答的运行轨迹留档（30 天）。
--
-- 只存服务端白名单字段：状态名、工具名、耗时、fallback、引用与 plan 执行事实。
-- 不存工具入参、检索片段、prompt 或模型原始输出；脱敏在网关构造快照时完成。
-- 列的读写全部经 Hibernate，本文件是 H2 侧模式真源；PG 侧见 migration-postgresql。
create table agent_runs (
    created_at timestamp(6) with time zone not null,
    degraded boolean not null,
    answer_id varchar(64) not null,
    tenant_id varchar(32) not null,
    customer_id varchar(32) not null,
    conversation_id varchar(64) not null,
    intent varchar(32),
    fallback_reason varchar(40),
    cache_layer varchar(16),
    prompt_version varchar(32),
    trace_json varchar(65535),
    plan_json varchar(65535),
    citations_json varchar(65535),
    primary key (answer_id)
);

create index idx_agent_runs_owner_time on agent_runs (tenant_id, customer_id, created_at);
create index idx_agent_runs_created on agent_runs (created_at);
