-- V0.6-A 仪表盘（spec 5.1）：表结构，演示数据在 V27。
-- 受租户拦截器过滤（不进 TENANT_FREE_TABLES）；名称租户内唯一（复制、演示种子按名称判重依赖它）。
-- 范围至多一个（项目或站点，都空 = 全租户），组合外键拒绝跨租户、且不级联：删除被引用的项目 / 站点由服务层先查引用返回 409。
-- layout 上限 256 KiB 由服务层按 jsonb 文本字节判断（400 LAYOUT_TOO_LARGE），check 兜底。
create table dashboard (
    id               bigserial    primary key,
    tenant_id        bigint       not null references tenant (id) on delete cascade,
    scope_project_id bigint,
    scope_site_id    bigint,
    name             varchar(64)  not null,
    description      varchar(256),
    layout           jsonb        not null,
    version          integer      not null default 1,
    created_by_name  varchar(64)  not null,
    updated_by_name  varchar(64)  not null,
    created_at       timestamptz  not null default now(),
    updated_at       timestamptz  not null default now(),
    constraint uk_dashboard_tenant_id unique (tenant_id, id),
    constraint uk_dashboard_tenant_name unique (tenant_id, name),
    constraint fk_dashboard_project foreign key (tenant_id, scope_project_id) references project (tenant_id, id),
    constraint fk_dashboard_site foreign key (tenant_id, scope_site_id) references site (tenant_id, id),
    constraint ck_dashboard_scope check (scope_project_id is null or scope_site_id is null),
    constraint ck_dashboard_layout_size check (octet_length(layout::text) <= 262144)
);
create index idx_dashboard_tenant_updated on dashboard (tenant_id, updated_at desc);
