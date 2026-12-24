-- V0.7-A 补充 平台密钥（spec 第 10 节）：平台管理员创建、只能调平台接口的密钥与调用记录，只含表结构。没有租户，列入 TENANT_FREE_TABLES。
create table platform_api_key (
    id              bigserial primary key,
    user_id         bigint      not null references app_user (id) on delete cascade,
    key_id          varchar(16) not null unique,        -- 公开标识，出现在密钥文本与界面
    secret_hash     char(64)    not null,               -- SHA-256(secret) 小写十六进制
    name            varchar(64) not null,
    access          varchar(16) not null,               -- FULL / READ_ONLY
    rate_limit      int         not null,               -- 每秒请求数 1～50
    status          varchar(16) not null default 'ACTIVE', -- ACTIVE / REVOKED
    expires_at      timestamptz not null,               -- 必填，距创建不超过 90 天
    created_at      timestamptz not null default now(),
    created_by_name varchar(64) not null,
    last_used_at    timestamptz,
    last_used_ip    varchar(64),
    revoked_at      timestamptz,
    revoked_by_name varchar(64),
    constraint ck_platform_api_key_access check (access in ('FULL', 'READ_ONLY')),
    constraint ck_platform_api_key_status check (status in ('ACTIVE', 'REVOKED')),
    constraint ck_platform_api_key_rate check (rate_limit between 1 and 50),
    constraint ck_platform_api_key_expires check (expires_at > created_at and expires_at <= created_at + interval '2160 hours'),
    constraint ck_platform_api_key_revoked check ((status = 'REVOKED') = (revoked_at is not null))
);
create index idx_platform_api_key_created on platform_api_key (created_at desc);
create index idx_platform_api_key_user on platform_api_key (user_id);

create table platform_api_call_log (
    id          bigserial primary key,
    api_key_id  bigint       not null references platform_api_key (id) on delete cascade,
    method      varchar(8)   not null,
    path        varchar(256) not null,
    status      int          not null,
    duration_ms int          not null,
    client_ip   varchar(64),
    called_at   timestamptz  not null
);
create index idx_platform_api_call_log_key on platform_api_call_log (api_key_id, called_at desc);
create index idx_platform_api_call_log_called on platform_api_call_log (called_at);
