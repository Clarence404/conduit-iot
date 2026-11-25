-- V0.4-A1 单设备指令：产品服务定义、设备指令记录。
-- 设备表补 (tenant_id, id) 唯一约束，供指令记录的组合外键引用（数据库层拒绝跨租户关联）。
alter table device
    add constraint uk_device_tenant_id unique (tenant_id, id);

-- 产品服务定义：物模型中可被调用的命令，输入参数以 jsonb 数组保存。
create table product_service (
    id              bigserial primary key,
    tenant_id       bigint       not null references tenant (id),
    product_id      bigint       not null,
    identifier      varchar(64)  not null,
    name            varchar(64)  not null,
    description     varchar(256),
    input_params    jsonb        not null default '[]',
    timeout_seconds int          not null default 10,
    created_at      timestamptz  not null default now(),
    updated_at      timestamptz  not null default now(),
    constraint uk_product_service_identifier unique (product_id, identifier),
    constraint ck_product_service_identifier check (identifier ~ '^[A-Za-z][A-Za-z0-9_]{0,63}$'),
    constraint ck_product_service_timeout check (timeout_seconds between 5 and 60),
    constraint ck_product_service_params check (jsonb_typeof(input_params) = 'array'),
    constraint fk_product_service_product
        foreign key (tenant_id, product_id) references product (tenant_id, id) on delete cascade
);
create index idx_product_service_tenant_product on product_service (tenant_id, product_id);

-- 设备指令记录：状态机与证据字段见 V0.4-A1 spec 5.2 / 5.3。
create table device_command (
    id              varchar(29)  primary key,
    tenant_id       bigint       not null references tenant (id),
    device_id       bigint       not null,
    device_key      varchar(32)  not null,
    product_key     varchar(64)  not null,
    service         varchar(64)  not null,
    params          jsonb        not null default '{}',
    status          varchar(16)  not null,
    failure_reason  varchar(32),
    created_by      bigint,
    created_by_name varchar(32),
    impersonated    boolean      not null default false,
    created_at      timestamptz  not null default now(),
    sent_at         timestamptz,
    finished_at     timestamptz,
    expires_at      timestamptz  not null,
    reply_code      int,
    reply_message   varchar(256),
    reply_data      jsonb,
    late_reply      boolean      not null default false,
    constraint ck_device_command_status check (
        status in ('PENDING', 'SENT', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'NOT_SENT')),
    constraint fk_device_command_device
        foreign key (tenant_id, device_id) references device (tenant_id, id) on delete cascade
);
create index idx_device_command_device on device_command (tenant_id, device_id, created_at desc);
create index idx_device_command_status_expires on device_command (status, expires_at);
