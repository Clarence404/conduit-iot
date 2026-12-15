-- V0.5-B 规则与告警：规则、告警、时间线、副作用键、通知发件箱，以及用户邮箱。
-- 设计见 docs/superpowers/specs/2026-12-11-conduit-v0.5b-rules-alarms-design.md 第 4、5、6.3 节。
-- 五张表都带 tenant_id、受租户拦截器过滤；与产品、项目、站点、设备的关联一律用 (tenant_id, …) 组合外键，数据库层拒绝跨租户关联。

-- 告警规则：一个产品、一种类型（阈值持续 / 离线超时 / 按日累计），可限定到一个项目或一个站点。
create table alarm_rule (
    id               bigserial    primary key,
    tenant_id        bigint       not null references tenant (id),
    product_id       bigint       not null,
    -- 范围：都为空 = 该产品全部设备；至多填一个
    scope_project_id bigint,
    scope_site_id    bigint,
    name             varchar(64)  not null,
    type             varchar(16)  not null,
    severity         varchar(16)  not null,
    enabled          boolean      not null default true,
    -- 类型相关参数，结构由应用校验
    params           jsonb        not null default '{}',
    -- 规则另填的通知邮箱（去重后与平台用户合并）
    extra_emails     text[]       not null default '{}',
    description      varchar(256),
    -- 每次修改 +1，规则缓存据此判断配置是否变化
    version          bigint       not null default 1,
    created_by_name  varchar(64),
    created_at       timestamptz  not null default now(),
    updated_at       timestamptz  not null default now(),
    constraint uk_alarm_rule_tenant_id unique (tenant_id, id),
    constraint fk_alarm_rule_product foreign key (tenant_id, product_id) references product (tenant_id, id),
    constraint fk_alarm_rule_project foreign key (tenant_id, scope_project_id) references project (tenant_id, id),
    constraint fk_alarm_rule_site foreign key (tenant_id, scope_site_id) references site (tenant_id, id),
    constraint ck_alarm_rule_scope check (scope_project_id is null or scope_site_id is null),
    constraint ck_alarm_rule_params check (jsonb_typeof(params) = 'object'),
    constraint ck_alarm_rule_name check (char_length(name) between 1 and 64)
);
create index idx_alarm_rule_tenant_product on alarm_rule (tenant_id, product_id);

-- 告警：规则名称、级别、类型为开启时的快照，规则删除后告警保留（rule_id 置空）。设备删除时随之删除。
create table alarm (
    id               bigserial    primary key,
    tenant_id        bigint       not null references tenant (id),
    rule_id          bigint,
    rule_name        varchar(64)  not null,
    rule_type        varchar(16)  not null,
    severity         varchar(16)  not null,
    product_id       bigint       not null,
    device_id        bigint       not null,
    status           varchar(16)  not null,
    opened_at        timestamptz  not null,
    open_value       varchar(64),
    open_message     varchar(256),
    recovered_at     timestamptz,
    recover_value    varchar(64),
    recover_reason   varchar(64),
    acked_at         timestamptz,
    acked_by_name    varchar(64),
    ack_note         varchar(256),
    -- 已恢复且已确认时写入，取两者较晚的时刻；保留期按它计算
    closed_at        timestamptz,
    created_at       timestamptz  not null default now(),
    constraint uk_alarm_tenant_id unique (tenant_id, id),
    constraint fk_alarm_rule foreign key (tenant_id, rule_id) references alarm_rule (tenant_id, id)
        on delete set null (rule_id),
    constraint fk_alarm_device foreign key (tenant_id, device_id) references device (tenant_id, id) on delete cascade,
    constraint ck_alarm_status check (status in ('ACTIVE', 'RECOVERED'))
);
-- 同一（规则，设备）同时最多一条活跃告警
create unique index uq_alarm_active on alarm (rule_id, device_id) where status = 'ACTIVE';
create index idx_alarm_tenant_status_opened on alarm (tenant_id, status, opened_at desc);
create index idx_alarm_device_opened on alarm (device_id, opened_at desc);
create index idx_alarm_closed on alarm (closed_at) where closed_at is not null;

-- 告警时间线
create table alarm_event (
    id         bigserial    primary key,
    tenant_id  bigint       not null references tenant (id),
    alarm_id   bigint       not null,
    kind       varchar(16)  not null,
    at         timestamptz  not null,
    value      varchar(64),
    message    varchar(256),
    actor_name varchar(64),
    note       varchar(256),
    constraint fk_alarm_event_alarm foreign key (tenant_id, alarm_id) references alarm (tenant_id, id) on delete cascade,
    constraint ck_alarm_event_kind check (kind in ('OPENED', 'RECOVERED', 'ACKNOWLEDGED', 'CLOSED', 'NOTE'))
);
create index idx_alarm_event_alarm on alarm_event (alarm_id, at);

-- 规则运行时副作用的键行：事务第一条写入，主键冲突（on conflict do nothing 影响 0 行）即视为已做过（恰好一次）。
-- 随租户级联删除（否则产生过告警的租户删不掉）；保留期清理按 created_at 删除，需要索引
create table alarm_effect_key (
    effect_key varchar(200) primary key,
    tenant_id  bigint       not null references tenant (id) on delete cascade,
    created_at timestamptz  not null default now()
);
create index idx_alarm_effect_key_created on alarm_effect_key (created_at);

-- 通知发件箱：运行时只写 PENDING 行，由发送器认领发送；DIGEST 为窗口结束时的合并邮件
create table alarm_notification (
    id              bigserial    primary key,
    tenant_id       bigint       not null references tenant (id),
    alarm_id        bigint       not null,
    rule_id         bigint,
    device_id       bigint       not null,
    event           varchar(16)  not null,
    status          varchar(16)  not null default 'PENDING',
    attempts        int          not null default 0,
    next_attempt_at timestamptz  not null default now(),
    created_at      timestamptz  not null default now(),
    sent_at         timestamptz,
    last_error      varchar(256),
    constraint fk_alarm_notification_alarm foreign key (tenant_id, alarm_id) references alarm (tenant_id, id)
        on delete cascade,
    constraint ck_alarm_notification_event check (event in ('OPENED', 'RECOVERED', 'DIGEST')),
    constraint ck_alarm_notification_status check (status in ('PENDING', 'SENT', 'FAILED', 'MERGED'))
);
-- 每（规则，设备）同时最多一封待发的合并邮件
create unique index uq_alarm_notification_digest on alarm_notification (rule_id, device_id)
    where event = 'DIGEST' and status = 'PENDING';
create index idx_alarm_notification_due on alarm_notification (next_attempt_at) where status = 'PENDING';

-- 用户邮箱与告警邮件开关（app_user 不带租户过滤，仍由应用按租户查询）
alter table app_user add column email varchar(254);
alter table app_user add column alarm_email_enabled boolean not null default true;
