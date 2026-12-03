-- V0.4-A3 批量任务：任务表、设备执行记录表，以及 A1 指令记录的批量字段。
-- 设计见 docs/superpowers/specs/2026-12-03-conduit-v0.4a3-batch-jobs-design.md 第 4、9 节。

-- 批量任务：一个产品、一种操作（设期望值 / 调用服务），对圈选时快照的一组设备按速率执行。
create table batch_job (
    id                         bigserial    primary key,
    tenant_id                  bigint       not null references tenant (id),
    name                       varchar(64)  not null,
    type                       varchar(16)  not null,
    product_id                 bigint       not null,
    -- 产品标识快照（仅展示）
    product_key                varchar(32)  not null,
    -- 圈选条件快照：项目 / 站点 / 资产 id 及名称、来源任务（对失败设备新建任务）等，仅用于展示
    target                     jsonb        not null default '{}',
    -- 任务的可见范围（spec 6.5）：资产取其所属站点；全租户时两者都为空。快照值，不设外键，组织删除不影响历史任务
    scope_project_id           bigint,
    scope_site_id              bigint,
    -- 载荷：SET_DESIRED 为 {"desired":{…}}，INVOKE_SERVICE 为 {"service":"…","params":{…}}
    payload                    jsonb        not null,
    -- 执行参数
    rate                       int          not null default 10,
    max_in_flight              int          not null default 100,
    canary_size                int          not null default 0,
    failure_threshold          int          not null default 20,
    min_samples_for_threshold  int          not null default 10,
    deadline                   timestamptz  not null,
    -- 结果跟踪期截止 = deadline + 10 分钟（spec 4.1）
    tracking_until             timestamptz  not null,
    state                      varchar(16)  not null,
    pause_reason               varchar(16),
    -- 计数：total 为创建时快照的设备数；各状态计数之和恒等于 total（由执行器维护）
    total                      int          not null,
    pending_count              int          not null default 0,
    running_count              int          not null default 0,
    succeeded_count            int          not null default 0,
    failed_count               int          not null default 0,
    skipped_count              int          not null default 0,
    unknown_count              int          not null default 0,
    -- 最近一次「继续」时的计数基线：失败率只统计此后结束的设备（spec 5.2 第 6 步）
    threshold_base_succeeded   int          not null default 0,
    threshold_base_failed      int          not null default 0,
    threshold_base_unknown     int          not null default 0,
    -- 执行身份：创建人，或最后一次「继续」的人（spec 7）。用户可能被删除，不设外键
    run_as_user_id             bigint       not null,
    impersonated               boolean      not null default false,
    created_by                 bigint,
    created_by_name            varchar(64),
    resumed_by                 bigint,
    resumed_by_name            varchar(64),
    resumed_at                 timestamptz,
    created_at                 timestamptz  not null default now(),
    started_at                 timestamptz,
    finished_at                timestamptz,
    updated_at                 timestamptz  not null default now(),
    -- 执行者租约（同 telemetry_replay_job）
    lease_owner                varchar(128),
    lease_until                timestamptz,
    constraint uk_batch_job_tenant_id unique (tenant_id, id),
    constraint ck_batch_job_name check (char_length(name) between 1 and 64),
    constraint ck_batch_job_type check (type in ('SET_DESIRED', 'INVOKE_SERVICE')),
    constraint ck_batch_job_state check (
        state in ('CREATED', 'RUNNING', 'PAUSED', 'COMPLETED', 'CANCELLED', 'EXPIRED')),
    constraint ck_batch_job_pause_reason check (
        pause_reason is null or pause_reason in ('MANUAL', 'CANARY', 'THRESHOLD', 'PERMISSION')),
    constraint ck_batch_job_paused_has_reason check (state <> 'PAUSED' or pause_reason is not null),
    constraint ck_batch_job_payload check (jsonb_typeof(payload) = 'object'),
    constraint ck_batch_job_target check (jsonb_typeof(target) = 'object'),
    constraint ck_batch_job_rate check (rate between 1 and 100),
    constraint ck_batch_job_max_in_flight check (max_in_flight between 1 and 1000),
    constraint ck_batch_job_canary check (canary_size >= 0),
    constraint ck_batch_job_threshold check (failure_threshold between 0 and 100),
    constraint ck_batch_job_min_samples check (min_samples_for_threshold >= 1),
    constraint ck_batch_job_tracking check (tracking_until >= deadline),
    constraint ck_batch_job_counts check (
        total >= 0 and pending_count >= 0 and running_count >= 0 and succeeded_count >= 0
        and failed_count >= 0 and skipped_count >= 0 and unknown_count >= 0
        and threshold_base_succeeded >= 0 and threshold_base_failed >= 0 and threshold_base_unknown >= 0),
    -- 产品删除前必须先删光设备，此时任务只剩历史意义，随产品删除（否则删除产品会被外键拒绝）
    constraint fk_batch_job_product
        foreign key (tenant_id, product_id) references product (tenant_id, id) on delete cascade
);
create index idx_batch_job_tenant_state on batch_job (tenant_id, state);
-- 执行器认领扫描：活跃任务与仍在结果跟踪期内的终态任务
create index idx_batch_job_tracking on batch_job (tracking_until);
-- 保留期清理（终态任务保留 90 天）
create index idx_batch_job_finished on batch_job (finished_at) where finished_at is not null;

-- 设备执行记录：每台目标设备一行。设备被删除时记录保留：只置空 device_id，device_key 留作展示。
create table batch_job_item (
    id              bigserial    primary key,
    job_id          bigint       not null,
    tenant_id       bigint       not null references tenant (id),
    device_id       bigint,
    device_key      varchar(32)  not null,
    -- 执行顺序（按 device_key 排序后的序号）
    seq             int          not null,
    state           varchar(16)  not null default 'PENDING',
    reason          varchar(32),
    -- 原因的补充说明，如设备拒绝时的 code / message
    detail          varchar(256),
    -- 指令 id（INVOKE_SERVICE）或影子版本（SET_DESIRED）
    ref_id          varchar(32),
    attempts        int          not null default 0,
    next_attempt_at timestamptz,
    -- SET_DESIRED 写入时设备离线：等上线确认，不占在途名额（spec 4.3）
    waiting_online  boolean      not null default false,
    started_at      timestamptz,
    finished_at     timestamptz,
    constraint ck_batch_job_item_state check (
        state in ('PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'SKIPPED', 'UNKNOWN')),
    constraint ck_batch_job_item_attempts check (attempts >= 0),
    constraint uk_batch_job_item_device unique (job_id, device_key),
    constraint fk_batch_job_item_job
        foreign key (tenant_id, job_id) references batch_job (tenant_id, id) on delete cascade,
    -- PostgreSQL 15+ 列清单语法：设备删除时只置空 device_id，保留 tenant_id（项目与部署均为 16.8）
    constraint fk_batch_job_item_device
        foreign key (tenant_id, device_id) references device (tenant_id, id) on delete set null (device_id)
);
-- (job_id, seq) 唯一：执行顺序不重复，同时作为按序号翻页的索引
create unique index idx_batch_job_item_job_seq on batch_job_item (job_id, seq);
create index idx_batch_job_item_job_state_seq on batch_job_item (job_id, state, seq);
-- 设备删除时外键置空需要按设备查找
create index idx_batch_job_item_device on batch_job_item (tenant_id, device_id) where device_id is not null;

-- A1 指令记录：发起的批量任务（执行器宕机恢复时按任务 + 设备查回指令，spec 5.3）。
-- 指令与任务各自按保留期清理，不设外键。
alter table device_command
    add column batch_job_id bigint;
create index idx_device_command_batch_job on device_command (batch_job_id, device_id) where batch_job_id is not null;

-- 操作人快照加长以容纳「用户名（批量 #id）」。
alter table device_command
    alter column created_by_name type varchar(64);

-- ==== Task 2 追加：batch.read / batch.manage 权限授予与演示任务种子（spec 6.5、10）写在此标记之后 ====

-- 权限：batch.read / batch.manage 已加入应用内的权限目录 PermissionCatalog。内置角色的权限只以该目录为准
-- （role_permission 只存自定义角色的权限行，见 V8），所以这里不需要插入授予数据：
-- TENANT_OWNER、TENANT_ADMIN、PROJECT_ADMIN 两者都有，OPERATOR、VIEWER 只有 batch.read。

-- 演示数据（spec 10）：为演示租户「西北新能源」预置一个已完成的示例任务「光伏逆变器限值 80 %」，SET_DESIRED，
-- 取光伏逆变器按设备 Key 排序的前 10 台（V4 预置 16 台；不足 10 台时取全部），最后一台结果未知（NOT_ACKED），其余成功。
-- 同租户已有同名任务即跳过（含人工改过的）；产品或设备不存在时什么也不做。任务已过结果跟踪期，执行器不会认领。
-- 任务与设备记录用一条语句插入：任务已存在时 CTE 不返回行，设备记录也不会插入。演示设备没有影子历史，ref_id 留空。
with source as (
    select t.id as tenant_id, p.id as product_id, p.product_key,
           (select count(*) from (select 1 from device d
              where d.tenant_id = t.id and d.product_id = p.id limit 10) c) as n,
           (select min(u.id) from app_user u where u.tenant_id = t.id) as run_as
    from tenant t
    join product p on p.tenant_id = t.id and p.name = '光伏逆变器'
    where t.code = 'xibei-energy'
      and not exists (select 1 from batch_job j where j.tenant_id = t.id and j.name = '光伏逆变器限值 80 %')
), job as (
    insert into batch_job (tenant_id, name, type, product_id, product_key, target, scope_project_id, scope_site_id,
                           payload, rate, max_in_flight, canary_size, failure_threshold, min_samples_for_threshold,
                           deadline, tracking_until, state, total, succeeded_count, unknown_count,
                           run_as_user_id, impersonated, created_by, created_by_name,
                           created_at, started_at, finished_at, updated_at)
    select s.tenant_id, '光伏逆变器限值 80 %', 'SET_DESIRED', s.product_id, s.product_key,
           '{"type":"TENANT"}'::jsonb, null, null,
           '{"desired":{"powerLimit":80}}'::jsonb, 10, 100, 0, 20, 10,
           now() - interval '1 day', now() - interval '1 day' + interval '10 minutes', 'COMPLETED',
           s.n, s.n - 1, 1,
           coalesce(s.run_as, 0), false, null, '演示数据',
           now() - interval '2 days', now() - interval '2 days',
           now() - interval '2 days' + interval '3 minutes', now() - interval '2 days' + interval '3 minutes'
    from source s
    where s.n > 0
    returning id, tenant_id, product_id, total, started_at
)
insert into batch_job_item (job_id, tenant_id, device_id, device_key, seq, state, reason, ref_id, attempts,
                            started_at, finished_at)
select j.id, j.tenant_id, d.id, d.device_key, d.seq,
       case when d.seq = j.total then 'UNKNOWN' else 'SUCCEEDED' end,
       case when d.seq = j.total then 'NOT_ACKED' end,
       null, 1,
       j.started_at + d.seq * interval '1 second',
       case when d.seq = j.total then j.started_at + interval '1 day' + interval '10 minutes'
            else j.started_at + d.seq * interval '1 second' + interval '2 seconds' end
from job j
join lateral (
    select dv.id, dv.device_key, row_number() over (order by dv.device_key)::int as seq
    from device dv
    where dv.tenant_id = j.tenant_id and dv.product_id = j.product_id
    order by dv.device_key
    limit 10
) d on true;
