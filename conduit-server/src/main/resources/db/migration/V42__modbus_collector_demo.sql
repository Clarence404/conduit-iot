-- V1.1-B Modbus 采集：演示数据（表结构见 V41）。只在演示租户华东电力运维，存在即跳过，不覆盖人工数据。
-- 采集程序与 4 台模拟电表都在模拟器里运行，因此地址是 127.0.0.1；4 号没有设地址，演示「没有设置，不采集」。
insert into product (tenant_id, product_key, name, description, codec, node_type)
select t.id, v.product_key, v.name, v.description, 'standard-json', v.node_type
from (values ('mbgw6t2k9q4x7w1z', 'Modbus 采集网关（演示）', '现场采集程序以它的身份连接平台', 'GATEWAY'),
             ('mbmt3r8v5n2y6c9h', '多功能电表（Modbus）', '只会 Modbus 的电表，由采集程序读取', 'DIRECT')) v(product_key, name, description, node_type)
join tenant t on t.code = 'huadong-power'
where not exists (select 1 from product p where p.tenant_id = t.id and p.name = v.name)
on conflict (product_key) do nothing;

with seed(identifier, name, data_type, unit, decimals) as (
    values ('Ua', 'A 相电压', 'DOUBLE', 'V', 1), ('Ub', 'B 相电压', 'DOUBLE', 'V', 1), ('Uc', 'C 相电压', 'DOUBLE', 'V', 1),
           ('P', '有功功率', 'DOUBLE', 'kW', 1), ('switchOn', '开关状态', 'BOOL', null, null)
)
insert into product_property (tenant_id, product_id, identifier, name, data_type, unit, decimals)
select p.tenant_id, p.id, s.identifier, s.name, s.data_type, s.unit, s.decimals::smallint
from seed s
join product p on p.product_key = 'mbmt3r8v5n2y6c9h'
join tenant t on t.id = p.tenant_id and t.code = 'huadong-power'
on conflict (product_id, identifier) do nothing;

with seed(property, area, address, data_type, byte_order, scale) as (
    values ('Ua', 'HOLDING_REGISTER', 0, 'FLOAT32', 'CDAB', null::numeric), ('Ub', 'HOLDING_REGISTER', 2, 'FLOAT32', 'CDAB', null),
           ('Uc', 'HOLDING_REGISTER', 4, 'FLOAT32', 'CDAB', null), ('P', 'HOLDING_REGISTER', 12, 'INT16', null, 0.1),
           ('switchOn', 'COIL', 3, null, null, null)
)
insert into modbus_point (tenant_id, product_id, property, area, address, data_type, byte_order, scale)
select p.tenant_id, p.id, s.property, s.area, s.address, s.data_type, s.byte_order, s.scale
from seed s
join product p on p.product_key = 'mbmt3r8v5n2y6c9h'
join tenant t on t.id = p.tenant_id and t.code = 'huadong-power'
on conflict (product_id, property) do nothing;

-- 占位哈希任何口令都不匹配，由模拟器经平台管理员重置网关的密钥；只有这次新建的网关才绑定、设地址
with gateway as (
    insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status)
    select p.tenant_id, p.id,
           coalesce((select s.id from site s where s.tenant_id = t.id and s.code = 'demo-site-1'),
                    (select s.id from site s where s.tenant_id = t.id and s.is_default)),
           'demo-collector-01', '1号采集程序', repeat('0', 64), repeat('0', 32), 'ENABLED'
    from product p
    join tenant t on t.id = p.tenant_id and t.code = 'huadong-power'
    where p.product_key = 'mbgw6t2k9q4x7w1z'
    on conflict (device_key) do nothing
    returning id, tenant_id, site_id
), meter as (
    insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status, gateway_device_id)
    select g.tenant_id, p.id, g.site_id, 'demo-modbus-0' || n, n || '号配电柜电表', repeat('0', 64), repeat('0', 32), 'ENABLED', g.id
    from gateway g
    join product p on p.tenant_id = g.tenant_id and p.product_key = 'mbmt3r8v5n2y6c9h'
    cross join generate_series(1, 4) n
    on conflict (device_key) do nothing
    returning id, tenant_id, right(device_key, 1)::int as unit
)
insert into modbus_address (device_id, tenant_id, host, port, framing, unit_id, interval_seconds)
select id, tenant_id, '127.0.0.1', 1502, 'TCP', unit, 10
from meter
where unit <= 3;
