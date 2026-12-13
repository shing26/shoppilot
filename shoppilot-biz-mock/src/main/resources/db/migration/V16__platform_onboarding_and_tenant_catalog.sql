-- B15-SP / ADR 0093：平台开通链 + 租户目录单写源
--
-- 一个版本同时建平台账号/平台审计表、扩展 tenants/users（契约 §3.2）。
-- H2 与 PostgreSQL 两侧同版本、同语义；PostgresMigrationParityTest 钉住版本集一致。
-- 平台账号与平台审计都**没有 tenant_id**：平台不是租户（ADR 0004）。

-- 租户 = 店铺（D4）：状态与行业域收敛到 biz-mock 唯一写源。
-- 既有 T001-T004 回填 ACTIVE；T004 是酒店域，回填 HOTEL。
alter table tenants add column status varchar(16) not null default 'ACTIVE';
alter table tenants add column domain varchar(16) not null default 'ECOMMERCE';
alter table tenants add column business varchar(255);
alter table tenants add column guarantees varchar(512);
alter table tenants add column updated_at timestamp(6) with time zone;
update tenants set domain = 'HOTEL' where id = 'T004';

-- 首管理员/员工的一次性邀请激活（D3）：明文不落库，只存 SHA-256。
alter table users add column pending_activation boolean not null default false;
alter table users add column activation_token_hash varchar(64);
alter table users add column activation_expires_at timestamp(6) with time zone;
alter table users add column activation_issued_at timestamp(6) with time zone;
alter table users add column activation_used_at timestamp(6) with time zone;

-- 平台运营者：具名账号，独立命名空间，无 tenant_id。
create table platform_operators (
    id varchar(32) not null,
    username varchar(64) not null,
    display_name varchar(64),
    password_hash varchar(100) not null,
    password_version integer not null default 0,
    status varchar(16) not null default 'ACTIVE',
    failed_attempts integer not null default 0,
    locked_until timestamp(6) with time zone,
    last_failed_at timestamp(6) with time zone,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone,
    primary key (id),
    constraint uk_platform_operators_username unique (username)
);

-- 平台审计账本：无 tenant_id；actor 具名且 actor_authenticated=true。
create table platform_audit_event (
    event_id varchar(64) not null,
    schema_version integer not null,
    action varchar(40) not null,
    object_type varchar(24) not null,
    object_id varchar(64) not null,
    actor varchar(64) not null,
    actor_authenticated boolean not null,
    detail varchar(255),
    occurred_at timestamp(6) with time zone not null,
    primary key (event_id)
);
create index idx_platform_audit_time on platform_audit_event (occurred_at);
