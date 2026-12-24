-- V0.7-B 事件推送（Webhook）：表结构与告警时间线触发器，没有演示数据（见 deploy/demo/webhook-demo.py）。
-- 两张表都带 tenant_id、受租户拦截器过滤；范围至多一个（都空 = 全租户），组合外键拒绝跨租户、不级联。
create table webhook (
    id                   bigserial     primary key,
    tenant_id            bigint        not null references tenant (id) on delete cascade,
    name                 varchar(64)   not null,
    url                  varchar(1024) not null,
    on_alarm             boolean       not null default true,
    on_handling          boolean       not null default false,
    on_presence          boolean       not null default false,
    severities           varchar(16)[] not null default '{}',
    scope_project_id     bigint,
    scope_site_id        bigint,
    enabled              boolean       not null default true,
    -- 以 CONDUIT_JWT_SECRET 派生的密钥加密；旧签名密钥在 prev_secret_until 之前与新的一起签
    secret_enc           varchar(256)  not null,
    prev_secret_enc      varchar(256),
    prev_secret_until    timestamptz,
    authorization_enc    varchar(4096),
    -- 健康状态：probe_at 非空 = 异常，只在该时刻后试探一条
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
    constraint uk_webhook_tenant_id unique (tenant_id, id),
    constraint uk_webhook_tenant_name unique (tenant_id, name),
    constraint fk_webhook_project foreign key (tenant_id, scope_project_id) references project (tenant_id, id),
    constraint fk_webhook_site foreign key (tenant_id, scope_site_id) references site (tenant_id, id),
    constraint ck_webhook_scope check (scope_project_id is null or scope_site_id is null),
    constraint ck_webhook_content check (on_alarm or on_handling or on_presence),
    constraint ck_webhook_severities check (severities <@ array['CRITICAL', 'MAJOR', 'MINOR']::varchar[])
);

create table webhook_delivery (
    id              bigserial    primary key,
    uid             uuid         not null default gen_random_uuid(),
    tenant_id       bigint       not null references tenant (id) on delete cascade,
    webhook_id      bigint       not null,
    event           varchar(32)  not null,
    -- 来源：告警时间线的一行，或设备（上下线）；来源删除后尚未生成报文的记录放弃
    alarm_event_id  bigint       references alarm_event (id) on delete set null,
    device_id       bigint       references device (id) on delete set null,
    -- 同一推送内相同顺序键的记录按 id 先后发送
    order_key       varchar(64)  not null,
    occurred_at     timestamptz  not null,
    -- 首次发送前生成，之后不变
    body            text,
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
    constraint uk_webhook_delivery_uid unique (uid),
    constraint fk_webhook_delivery_webhook foreign key (tenant_id, webhook_id)
        references webhook (tenant_id, id) on delete cascade,
    constraint ck_webhook_delivery_status check (status in ('PENDING', 'SENT', 'FAILED', 'ABANDONED'))
);
create index idx_webhook_delivery_pending on webhook_delivery (webhook_id, next_attempt_at) where status = 'PENDING';
create index idx_webhook_delivery_order on webhook_delivery (webhook_id, order_key, id) where status = 'PENDING';
create index idx_webhook_delivery_list on webhook_delivery (webhook_id, id desc);
create index idx_webhook_delivery_failed on webhook_delivery (webhook_id) where status = 'FAILED';
create index idx_webhook_delivery_created on webhook_delivery (created_at);
create index idx_webhook_delivery_alarm_event on webhook_delivery (alarm_event_id) where alarm_event_id is not null;
create index idx_webhook_delivery_device on webhook_delivery (device_id) where device_id is not null;

-- 告警时间线每插一行，就在同一事务里为匹配的推送各写一条待发记录。放在触发器里而不是各写入点：
-- 时间线有四处写入（规则写库、确认、关闭与重新打开、清理任务的整批 SQL），一处不漏，也不依赖 server 版本。
create function webhook_enqueue_alarm_event() returns trigger language plpgsql as $$
declare
    ev varchar(32) := case new.kind
        when 'OPENED' then 'alarm.opened'
        when 'RECOVERED' then 'alarm.recovered'
        when 'ACKNOWLEDGED' then 'alarm.acknowledged'
        when 'CLOSED' then 'alarm.closed'
        when 'REOPENED' then 'alarm.reopened'
    end;
begin
    insert into webhook_delivery (tenant_id, webhook_id, event, alarm_event_id, device_id, order_key, occurred_at, expires_at)
    select w.tenant_id, w.id, ev, new.id, a.device_id, 'alarm:' || a.id, new.at, now() + interval '72 hours'
      from webhook w
      join alarm a on a.tenant_id = w.tenant_id and a.id = new.alarm_id
      join device d on d.tenant_id = a.tenant_id and d.id = a.device_id
      join site s on s.tenant_id = d.tenant_id and s.id = d.site_id
     where w.tenant_id = new.tenant_id and w.enabled
       and case when new.kind in ('OPENED', 'RECOVERED') then w.on_alarm else w.on_handling end
       and (cardinality(w.severities) = 0 or a.severity = any (w.severities))
       and (w.scope_site_id is null or w.scope_site_id = s.id)
       and (w.scope_project_id is null or w.scope_project_id = s.project_id)
       -- 推送正被删除时等它提交后跳过；不加锁则外键检查报错，告警会跟着回滚
       for key share of w;
    return null;
end $$;

create trigger trg_alarm_event_webhook after insert on alarm_event for each row
    when (new.kind in ('OPENED', 'RECOVERED', 'ACKNOWLEDGED', 'CLOSED', 'REOPENED'))
    execute function webhook_enqueue_alarm_event();
