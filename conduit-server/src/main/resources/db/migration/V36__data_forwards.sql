-- V0.7-B 第二批 设备数据转发：表结构，没有演示数据（见 deploy/demo/forward-demo.py）。
-- 三张表都带 tenant_id、受租户拦截器过滤；范围至多一个（都空 = 全租户），组合外键拒绝跨租户、不级联。
create table data_forward (
    id                   bigserial     primary key,
    tenant_id            bigint        not null references tenant (id) on delete cascade,
    name                 varchar(64)   not null,
    type                 varchar(16)   not null,
    -- HTTP：完整地址
    url                  varchar(1024),
    -- KAFKA：逗号分隔的 主机:端口；MQTT：一个 主机:端口
    servers              varchar(1024),
    topic                varchar(256),
    tls                  boolean       not null default true,
    -- KAFKA 有账号时的认证方式
    mechanism            varchar(16),
    username             varchar(256),
    -- 以下以 CONDUIT_JWT_SECRET 派生的密钥加密；旧签名密钥在 prev_secret_until 之前与新的一起签
    password_enc         varchar(2048),
    authorization_enc    varchar(4096),
    secret_enc           varchar(256),
    prev_secret_enc      varchar(256),
    prev_secret_until    timestamptz,
    -- 空 = 全部产品；测点只能在选了产品时填，空 = 全部
    product_id           bigint,
    properties           varchar(64)[] not null default '{}',
    scope_project_id     bigint,
    scope_site_id        bigint,
    enabled              boolean       not null default true,
    -- 健康状态：probe_at 非空 = 异常，只在该时刻后试探一批
    consecutive_failures integer       not null default 0,
    probe_at             timestamptz,
    last_success_at      timestamptz,
    last_result_at       timestamptz,
    last_error           varchar(32),
    last_http_status     integer,
    last_test_at         timestamptz,
    version              integer       not null default 1,
    created_by_name      varchar(64)   not null,
    updated_by_name      varchar(64)   not null,
    created_at           timestamptz   not null default now(),
    updated_at           timestamptz   not null default now(),
    constraint uk_data_forward_tenant_id unique (tenant_id, id),
    constraint uk_data_forward_tenant_name unique (tenant_id, name),
    constraint fk_data_forward_product foreign key (tenant_id, product_id) references product (tenant_id, id),
    constraint fk_data_forward_project foreign key (tenant_id, scope_project_id) references project (tenant_id, id),
    constraint fk_data_forward_site foreign key (tenant_id, scope_site_id) references site (tenant_id, id),
    constraint ck_data_forward_scope check (scope_project_id is null or scope_site_id is null),
    constraint ck_data_forward_properties check (product_id is not null or cardinality(properties) = 0),
    constraint ck_data_forward_type check (
        type = 'HTTP' and url is not null and secret_enc is not null
        or type in ('KAFKA', 'MQTT') and servers is not null and topic is not null)
);

create table data_forward_batch (
    id              bigserial    primary key,
    uid             uuid         not null default gen_random_uuid(),
    -- 不直接引用 tenant：批次随规则运行时的存档写入，不能等租户行锁（创建批量任务等会持有它）；归属由组合外键保证
    tenant_id       bigint       not null,
    forward_id      bigint       not null,
    -- gzip 压缩，每行一条数据的 JSON；送达、放弃或腾出空间后清空
    body            bytea,
    bytes           integer      not null,
    records         integer      not null,
    first_ts        timestamptz  not null,
    last_ts         timestamptz  not null,
    status          varchar(16)  not null default 'PENDING',
    attempts        integer      not null default 0,
    -- 兼作认领租约与令牌
    next_attempt_at timestamptz  not null default now(),
    last_attempt_at timestamptz,
    expires_at      timestamptz  not null,
    error           varchar(32),
    http_status     integer,
    duration_ms     integer,
    created_at      timestamptz  not null default now(),
    finished_at     timestamptz,
    constraint uk_data_forward_batch_uid unique (uid),
    constraint fk_data_forward_batch_forward foreign key (tenant_id, forward_id)
        references data_forward (tenant_id, id) on delete cascade,
    constraint ck_data_forward_batch_status check (status in ('PENDING', 'SENT', 'FAILED', 'ABANDONED'))
);
-- 正文已压缩，不再让数据库压一遍
alter table data_forward_batch alter column body set storage external;
create index idx_data_forward_batch_due on data_forward_batch (forward_id, next_attempt_at) where status = 'PENDING';
-- 列表上的条数汇总只读索引（租户条件由拦截器加上，因此带 tenant_id）
create index idx_data_forward_batch_pending on data_forward_batch (tenant_id, forward_id, created_at) include (records)
    where status = 'PENDING';
create index idx_data_forward_batch_failed on data_forward_batch (tenant_id, forward_id, created_at) include (records)
    where status = 'FAILED';
-- 认领、合并小批与每分钟核对占用空间
create index idx_data_forward_batch_body on data_forward_batch (forward_id, id) include (status, bytes)
    where status in ('PENDING', 'FAILED') and body is not null;
create index idx_data_forward_batch_list on data_forward_batch (forward_id, id desc);
create index idx_data_forward_batch_finished on data_forward_batch (finished_at) where finished_at is not null;

-- 每小时送达条数；失败条数由批次记录算出，重新发送成功后自然减少
create table data_forward_stat (
    tenant_id  bigint      not null,
    forward_id bigint      not null,
    hour       timestamptz not null,
    sent       bigint      not null default 0,
    primary key (forward_id, hour),
    constraint fk_data_forward_stat_forward foreign key (tenant_id, forward_id)
        references data_forward (tenant_id, id) on delete cascade
);
