-- V0.5-A 设备分区与规则运行时（spec 4.1、5.1、6.3、9）：
-- 1) 遥测重放任务按流记录断点：cursors 为「流键 -> 已处理到的条目 id」，cursor_id 保留给旧任务（视为旧单流的断点）。
alter table telemetry_replay_job add column cursors jsonb not null default '{}'::jsonb;

-- 2) 规则运行时的平台级表（无 tenant_id：状态含多个租户的设备，只由运行时访问）。
-- 运行时实例心跳；超过 member-ttl 未续即视为下线。
create table rule_runtime_member (
    instance_id  varchar(64) primary key,
    heartbeat_at timestamptz not null,
    started_at   timestamptz not null
);

-- 流租约：每次认领 lease_token + 1，作为存档写入的栅栏号。
create table rule_stream_lease (
    epoch        bigint      not null,
    stream_index int         not null,
    owner        varchar(64),
    lease_token  bigint      not null default 0,
    lease_until  timestamptz,
    primary key (epoch, stream_index)
);

-- 流存档点：resume_id 为本流所有槽 applied_id 的最小值，handed_over 表示旧流已完成向新 epoch 的交接。
create table rule_stream_checkpoint (
    epoch        bigint      not null,
    stream_index int         not null,
    resume_id    varchar(32) not null,
    handed_over  boolean     not null default false,
    lag_ms       bigint,
    window_ms    bigint,
    state_bytes  bigint,
    updated_at   timestamptz not null,
    primary key (epoch, stream_index)
);

-- 槽状态：1024 个固定槽，每槽一行压缩状态；写入条件 epoch 不得倒退。
create table rule_slot_state (
    slot       int         primary key check (slot between 0 and 1023),
    epoch      bigint      not null,
    applied_id varchar(32) not null,
    state      bytea       not null,
    updated_at timestamptz not null
);

-- 仅供 probe-effects 自检处理器使用的副作用表（确定性键唯一，验证换主重放后效果恰好一次）。
create table rule_runtime_probe_effect (
    effect_key varchar(128) primary key,
    device_key varchar(64)  not null,
    created_at timestamptz  not null default now()
);
