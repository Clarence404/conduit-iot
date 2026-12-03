-- V0.4-A2 设备影子（期望属性）：属性可写标记、影子表与演示数据。

-- 属性可写标记：只有可写属性才允许设期望值并下发给设备。
alter table product_property
    add column writable boolean not null default false;

-- 设备影子：每台设备最多一行，没有设过期望值的设备没有行。
-- desired 为 属性标识 -> {value, updatedAt, updatedBy, version} 的 jsonb 对象。
create table device_shadow (
    device_id         bigint      primary key,
    tenant_id         bigint      not null references tenant (id),
    desired           jsonb       not null default '{}',
    version           bigint      not null default 0,
    acked_version     bigint      not null default 0,
    acked_at          timestamptz,
    rejected_version  bigint,
    reject_code       int,
    reject_message    varchar(256),
    reject_property   varchar(64),
    rejected_at       timestamptz,
    last_sent_version bigint,
    last_sent_at      timestamptz,
    send_attempts     int         not null default 0,
    updated_at        timestamptz not null default now(),
    constraint ck_device_shadow_desired check (jsonb_typeof(desired) = 'object'),
    constraint fk_device_shadow_device
        foreign key (tenant_id, device_id) references device (tenant_id, id) on delete cascade
);
create index idx_device_shadow_tenant on device_shadow (tenant_id);
-- 重发扫描（按 device_id 游标分页）与上线补发只关心尚未确认的行：部分索引只含这些行，确认后自动移出。
create index idx_device_shadow_unacked on device_shadow (device_id) where acked_version < version;

-- 演示数据（只对演示租户、按产品与标识存在即跳过，不覆盖人工数据）。
-- 1) 智能水表的阀门状态设为可写。
update product_property pp
   set writable = true
  from product p
  join tenant t on t.id = p.tenant_id
 where pp.product_id = p.id and pp.identifier = 'valve'
   and t.code = 'huanan-water' and p.name = '智能水表';

-- 2) 光伏逆变器新增「有功限值」，变压器温控器新增「超温阈值」，均可写。
insert into product_property
    (tenant_id, product_id, identifier, name, data_type, unit, min_value, max_value, decimals, writable, description)
select t.id, p.id, s.identifier, s.name, s.data_type, s.unit, s.min_value, s.max_value, s.decimals, true, s.description
from (values
    ('xibei-energy', '光伏逆变器', 'powerLimit', '有功限值', 'INT', '%', 0.0, 100.0, null::int,
        '逆变器有功输出占额定功率的百分比上限'),
    ('huadong-power', '变压器温控器', 'alarmThreshold', '超温阈值', 'DOUBLE', '℃', 60.0, 120.0, 1,
        '绕组温度超过该值时判定超温告警')
) s(tenant_code, product_name, identifier, name, data_type, unit, min_value, max_value, decimals, description)
join tenant t on t.code = s.tenant_code
join product p on p.tenant_id = t.id and p.name = s.product_name
on conflict (product_id, identifier) do nothing;

-- 3) 三个产品各给设备 Key 排序最后的 2 台设备预置期望值（最后一台是模拟器的「间歇在线」设备），版本 1、未确认。
insert into device_shadow (tenant_id, device_id, desired, version, acked_version)
select r.tenant_id, r.device_id,
       jsonb_build_object(r.identifier, jsonb_build_object(
           'value', cast(case r.rn when 1 then r.value_last else r.value_prev end as jsonb),
           'updatedAt', cast(extract(epoch from now()) * 1000 as bigint),
           'updatedBy', '演示数据',
           'version', 1)),
       1, 0
from (
    select t.id as tenant_id, d.id as device_id, s.identifier, s.value_last, s.value_prev,
           row_number() over (partition by p.id order by d.device_key desc) as rn
    from (values
        ('huanan-water', '智能水表', 'valve', '0', '1'),
        ('xibei-energy', '光伏逆变器', 'powerLimit', '60', '80'),
        ('huadong-power', '变压器温控器', 'alarmThreshold', '85.5', '90.0')
    ) s(tenant_code, product_name, identifier, value_last, value_prev)
    join tenant t on t.code = s.tenant_code
    join product p on p.tenant_id = t.id and p.name = s.product_name
    join product_property pp on pp.product_id = p.id and pp.identifier = s.identifier and pp.writable
    join device d on d.product_id = p.id and d.tenant_id = t.id
) r
where r.rn <= 2
on conflict (device_id) do nothing;
