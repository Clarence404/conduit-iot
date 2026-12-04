-- V0.4-B 设备开通与凭据：只含表结构（演示数据在 V17）。
-- 设备待生效密钥（在线轮换）、当前密钥生效时刻、退役；轮换记录；退役设备删除后的 Key 保留表；批量任务第三种类型。

-- 1. 设备：待生效密钥三列同空同不空；secret_updated_at 对已有设备回填为 created_at，新设备缺省取插入时刻
alter table device
    add column pending_secret_hash varchar(64),
    add column pending_secret_salt varchar(32),
    add column pending_rotation_id varchar(32),
    add column secret_updated_at   timestamptz default now(),
    add column retired_at          timestamptz,
    add column retired_by_name     varchar(64);

update device set secret_updated_at = created_at;

alter table device
    alter column secret_updated_at set not null,
    add constraint ck_device_pending_secret check (
        (pending_secret_hash is null and pending_secret_salt is null and pending_rotation_id is null)
        or (pending_secret_hash is not null and pending_secret_salt is not null and pending_rotation_id is not null));

-- 2. 轮换记录：id 为 r- + ULID；batch_job_id 不加外键（同 device_command），任务删除后记录照常保留到保留期
create table device_credential_rotation (
    id              varchar(32)  primary key,
    tenant_id       bigint       not null references tenant (id),
    device_id       bigint       not null,
    state           varchar(16)  not null,
    batch_job_id    bigint,
    created_by_name varchar(64),
    created_at      timestamptz  not null default now(),
    acked_at        timestamptz,
    completed_at    timestamptz,
    expires_at      timestamptz  not null,
    reason          varchar(32),
    device_code     int,
    device_message  varchar(256),
    constraint ck_device_credential_rotation_state check (
        state in ('PENDING', 'ACKED', 'COMPLETED', 'REJECTED', 'EXPIRED', 'CANCELLED', 'SUPERSEDED')),
    constraint fk_device_credential_rotation_device
        foreign key (tenant_id, device_id) references device (tenant_id, id) on delete cascade
);
-- 每台设备同时最多一个进行中的轮换
create unique index uk_device_credential_rotation_active
    on device_credential_rotation (device_id) where state in ('PENDING', 'ACKED');
-- 设备的轮换记录列表，并供删除设备时的级联查找
create index idx_device_credential_rotation_device
    on device_credential_rotation (tenant_id, device_id, created_at desc);
create index idx_device_credential_rotation_batch_job
    on device_credential_rotation (batch_job_id, device_id) where batch_job_id is not null;
-- 清扫：确认超时（PENDING 按创建时间）与过期（ACKED 按有效期）
create index idx_device_credential_rotation_pending
    on device_credential_rotation (state, created_at) where state = 'PENDING';
create index idx_device_credential_rotation_acked
    on device_credential_rotation (state, expires_at) where state = 'ACKED';
-- 保留期清理
create index idx_device_credential_rotation_created on device_credential_rotation (created_at);

-- 3. 退役设备删除后保留其 Key，平台级、无外键：新建与导入都拒绝表中的 Key，保证永不复用
create table device_key_tombstone (
    device_key varchar(32) primary key,
    tenant_id  bigint      not null,
    retired_at timestamptz,
    deleted_at timestamptz not null default now()
);

-- 4. 批量任务第三种类型：批量轮换密钥
alter table batch_job drop constraint ck_batch_job_type;
alter table batch_job
    add constraint ck_batch_job_type check (type in ('SET_DESIRED', 'INVOKE_SERVICE', 'ROTATE_SECRET'));
