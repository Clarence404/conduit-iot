-- V0.4-C OTA 固件升级：只含表结构（演示数据在 V19）。
-- 设计见 docs/superpowers/specs/2026-12-04-conduit-v0.4c-ota-design.md 第 3、4.1、12 节。

-- 1. 设备固件版本：设备每次连上后 inform 上报；firmware_changed_at 只在版本变化时写
alter table device
    add column firmware_version    varchar(32),
    add column firmware_changed_at timestamptz;

-- 2. 固件包：按产品、版本唯一；文件内容按 1 MiB 分块存在 ota_package_chunk。产品删除时随之删除
create table ota_package (
    id              bigserial     primary key,
    tenant_id       bigint        not null references tenant (id),
    product_id      bigint        not null,
    version         varchar(32)   not null,
    file_name       varchar(128)  not null,
    size_bytes      bigint        not null,
    -- 小写十六进制 SHA-256（上传事务内先写占位值、写完块后回填，事务外看不到占位值）
    sha256          varchar(64)   not null,
    -- 厂商签名：平台只保存、原样转发，不验证
    sign            varchar(1024),
    sign_alg        varchar(32),
    description     varchar(256),
    created_by_name varchar(64),
    created_at      timestamptz   not null default now(),
    constraint uk_ota_package_product_version unique (product_id, version),
    -- 供 ota_package_chunk / device_ota_upgrade 的组合外键
    constraint uk_ota_package_tenant_id unique (tenant_id, id),
    constraint ck_ota_package_sign_alg check (sign is null or sign_alg is not null),
    constraint fk_ota_package_product
        foreign key (tenant_id, product_id) references product (tenant_id, id) on delete cascade
);
create index idx_ota_package_product on ota_package (product_id, created_at desc);

-- 3. 固件包内容：seq 从 0 起，除最后一块外恰好 1 MiB；块的租户必须与包一致，包删除级联
create table ota_package_chunk (
    tenant_id  bigint not null,
    package_id bigint not null,
    seq        int    not null,
    data       bytea  not null,
    primary key (package_id, seq),
    constraint fk_ota_package_chunk_package
        foreign key (tenant_id, package_id) references ota_package (tenant_id, id) on delete cascade
);

-- 4. 单台升级记录：id 为 u- + ULID；令牌只存 SHA-256；batch_job_id 不加外键（同 device_command）
create table device_ota_upgrade (
    id              varchar(32)  primary key,
    tenant_id       bigint       not null references tenant (id),
    device_id       bigint       not null,
    -- 包删除后置空（只在升级已结束时允许删除包），升级记录保留目标版本字符串
    package_id      bigint,
    from_version    varchar(32),
    target_version  varchar(32)  not null,
    state           varchar(16)  not null,
    step            varchar(16),
    percent         smallint,
    batch_job_id    bigint,
    token_hash      char(64)     not null,
    created_by_name varchar(64),
    created_at      timestamptz  not null default now(),
    notified_at     timestamptz,
    progress_at     timestamptz,
    finished_at     timestamptz,
    expires_at      timestamptz  not null,
    reason          varchar(32),
    device_code     int,
    device_message  varchar(256),
    -- TIMED_OUT 被之后上报的目标版本改写为 SUCCEEDED 时置 true
    late_result     boolean      not null default false,
    constraint ck_device_ota_upgrade_state check (
        state in ('NOTIFIED', 'IN_PROGRESS', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'CANCELLED')),
    constraint ck_device_ota_upgrade_percent check (percent is null or percent between 0 and 100),
    constraint fk_device_ota_upgrade_device
        foreign key (tenant_id, device_id) references device (tenant_id, id) on delete cascade,
    -- 组合外键防跨租户引用；包删除时只把 package_id 置空，tenant_id 保留
    constraint fk_device_ota_upgrade_package
        foreign key (tenant_id, package_id) references ota_package (tenant_id, id) on delete set null (package_id)
);
-- 每台设备同时最多一个进行中的升级
create unique index uk_device_ota_upgrade_active
    on device_ota_upgrade (device_id) where state in ('NOTIFIED', 'IN_PROGRESS');
-- 设备的升级记录列表，并供删除设备时的级联查找
create index idx_device_ota_upgrade_device
    on device_ota_upgrade (tenant_id, device_id, created_at desc);
create index idx_device_ota_upgrade_batch_job
    on device_ota_upgrade (batch_job_id, device_id) where batch_job_id is not null;
-- 清扫：确认超时（NOTIFIED 按通知时刻）与结果超时（进行中按有效期）
create index idx_device_ota_upgrade_notified
    on device_ota_upgrade (state, notified_at) where state = 'NOTIFIED';
create index idx_device_ota_upgrade_expires
    on device_ota_upgrade (state, expires_at) where state in ('NOTIFIED', 'IN_PROGRESS');
-- 删除包时检查是否被进行中的升级引用；包删除置空引用时的查找
create index idx_device_ota_upgrade_package_active
    on device_ota_upgrade (package_id) where state in ('NOTIFIED', 'IN_PROGRESS');
create index idx_device_ota_upgrade_package
    on device_ota_upgrade (package_id) where package_id is not null;
-- 保留期清理
create index idx_device_ota_upgrade_created on device_ota_upgrade (created_at);

-- 5. 批量任务第四种类型：批量升级固件；新暂停原因：固件包已删除
alter table batch_job drop constraint ck_batch_job_type;
alter table batch_job
    add constraint ck_batch_job_type check (
        type in ('SET_DESIRED', 'INVOKE_SERVICE', 'ROTATE_SECRET', 'UPGRADE_FIRMWARE'));
alter table batch_job drop constraint ck_batch_job_pause_reason;
alter table batch_job
    add constraint ck_batch_job_pause_reason check (
        pause_reason is null or pause_reason in ('MANUAL', 'CANARY', 'THRESHOLD', 'PERMISSION', 'PACKAGE_DELETED'));
