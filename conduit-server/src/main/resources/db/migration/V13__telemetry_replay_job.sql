-- 遥测重放任务（分布式部署 spec 6.5）：任务从单个 server 进程的内存移到 PostgreSQL，任意实例都能提交、查询、取消，
-- 执行者以租约认领，宕机后租约过期，由其他实例从 cursor_id 之后续跑。平台级表，不带 tenant_id（租户拦截器白名单）。
create table telemetry_replay_job (
    id               bigserial    primary key,
    from_ms          bigint       not null,
    to_ms            bigint       not null,
    state            varchar(16)  not null,
    cancel_requested boolean      not null default false,
    -- 已处理到的流条目 id；null 表示从头开始
    cursor_id        varchar(64),
    scanned          bigint       not null default 0,
    written          bigint       not null default 0,
    skipped          bigint       not null default 0,
    rejected         bigint       not null default 0,
    error            text,
    created_by       varchar(64),
    lease_owner      varchar(128),
    lease_until      timestamptz,
    started_at       timestamptz  not null,
    finished_at      timestamptz,
    constraint ck_replay_job_state check (state in ('RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    constraint ck_replay_job_range check (from_ms < to_ms)
);

-- 同一时刻只允许一个 RUNNING 任务：并发提交时唯一冲突即 409。
create unique index ux_replay_job_running on telemetry_replay_job (state) where state = 'RUNNING';
