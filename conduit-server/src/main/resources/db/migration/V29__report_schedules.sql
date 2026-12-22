-- V0.6-C 报表计划（spec 5.1）：计划、收件人、运行记录与文件，只含表结构。三张表带 tenant_id，受租户拦截器过滤。
create table report_schedule (
    id                 bigserial    primary key,
    tenant_id          bigint       not null references tenant (id) on delete cascade,
    scope_project_id   bigint,
    scope_site_id      bigint,
    name               varchar(64)  not null,
    description        varchar(256),
    type               varchar(32)  not null,
    params             jsonb        not null default '{}',
    frequency          varchar(16)  not null,
    weekday            smallint,
    send_time          time         not null,
    timezone           varchar(64)  not null default 'Asia/Shanghai',
    extra_emails       text[]       not null default '{}',
    enabled            boolean      not null default true,
    disabled_reason    varchar(32),                  -- 自动停用的原因（6.2）；人工停用为空
    next_run_at        timestamptz,                  -- 启用时非空
    owner_user_id      bigint references app_user (id) on delete set null,
    owner_impersonated boolean      not null default false,
    owner_name         varchar(64),                  -- 显示用
    version            integer      not null default 1,
    created_by_name    varchar(64)  not null,
    updated_by_name    varchar(64)  not null,
    created_at         timestamptz  not null default now(),
    updated_at         timestamptz  not null default now(),
    constraint uk_report_schedule_tenant_id unique (tenant_id, id),
    constraint uk_report_schedule_tenant_name unique (tenant_id, name),
    constraint fk_report_schedule_project foreign key (tenant_id, scope_project_id) references project (tenant_id, id),
    constraint fk_report_schedule_site foreign key (tenant_id, scope_site_id) references site (tenant_id, id),
    constraint ck_report_schedule_scope check (scope_project_id is null or scope_site_id is null),
    constraint ck_report_schedule_type check (type in ('ALARM_SUMMARY', 'DEVICE_STATUS', 'TELEMETRY')),
    constraint ck_report_schedule_frequency check (
        (frequency = 'WEEKLY' and weekday is not null and weekday between 1 and 7) or (frequency in ('DAILY', 'MONTHLY') and weekday is null)),
    constraint ck_report_schedule_enabled check (not enabled or next_run_at is not null)
);
create index idx_report_schedule_due on report_schedule (next_run_at) where enabled;

create table report_schedule_recipient (
    tenant_id   bigint not null,
    schedule_id bigint not null,
    user_id     bigint not null references app_user (id) on delete cascade,
    primary key (schedule_id, user_id),
    constraint fk_report_recipient_schedule foreign key (tenant_id, schedule_id)
        references report_schedule (tenant_id, id) on delete cascade
);

create table report_run (
    id               bigserial    primary key,
    tenant_id        bigint       not null,
    schedule_id      bigint       not null,
    trigger          varchar(16)  not null,          -- SCHEDULED / MANUAL
    triggered_by_name varchar(64),                   -- 手动运行的操作人
    period_start     timestamptz  not null,
    period_end       timestamptz  not null,
    period_label     varchar(32)  not null,
    definition       jsonb        not null,          -- 入队时的快照：name、type、params、scope、timezone、frequency
    state            varchar(16)  not null default 'PENDING',
    reason           varchar(32),
    attempts         int          not null default 0,
    next_attempt_at  timestamptz  not null default now(),   -- 到期时刻，认领后兼作租约令牌
    last_error       varchar(256),
    row_count        int,
    size_bytes       int,                            -- 未压缩的 CSV 字节数
    content          bytea,                          -- gzip 压缩的 CSV（含 BOM）
    summary          text,                           -- 正文摘要（纯文本，≤ 8 KiB）
    recipient_count  int,
    created_at       timestamptz  not null default now(),
    generated_at     timestamptz,
    sent_at          timestamptz,
    constraint fk_report_run_schedule foreign key (tenant_id, schedule_id)
        references report_schedule (tenant_id, id) on delete cascade,
    constraint ck_report_run_trigger check (trigger in ('SCHEDULED', 'MANUAL')),
    constraint ck_report_run_state check (state in ('PENDING', 'GENERATING', 'READY', 'SENT', 'FAILED', 'SKIPPED'))
);
create unique index uk_report_run_scheduled on report_run (schedule_id, period_start, period_end) where trigger = 'SCHEDULED';
create unique index uk_report_run_manual_active on report_run (schedule_id)
    where trigger = 'MANUAL' and state in ('PENDING', 'GENERATING');
create index idx_report_run_due on report_run (next_attempt_at) where state in ('PENDING', 'GENERATING', 'READY');
create index idx_report_run_schedule on report_run (tenant_id, schedule_id, created_at desc);
create index idx_report_run_created on report_run (created_at);
