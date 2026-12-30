-- V1.1-C OPC UA 采集：演示数据（表结构见 V43）。只在演示租户华东电力运维，存在即跳过，不覆盖人工数据。
-- 沿用 V42 的「1号采集程序」；OPC UA 服务器在模拟器里运行，因此地址是 127.0.0.1。
-- 1～3 号水泵走不加密的连接；4 号走加密的连接，第一次要在页面上确认并信任服务器的证书。
insert into product (tenant_id, product_key, name, description, codec, node_type)
select t.id, 'uapm5k8w2t7x4n9q', '循环水泵（OPC UA）', '数据在 PLC 的 OPC UA 服务器上，由采集程序读取', 'standard-json', 'DIRECT'
from tenant t
where t.code = 'huadong-power'
  and not exists (select 1 from product p where p.tenant_id = t.id and p.name = '循环水泵（OPC UA）')
on conflict (product_key) do nothing;

with seed(identifier, name, data_type, unit, decimals) as (
    values ('press', '出口压力', 'DOUBLE', 'MPa', 3), ('flow', '流量', 'DOUBLE', 'm³/h', 1),
           ('vibration', '振动', 'DOUBLE', 'mm/s', 2), ('run', '运行状态', 'BOOL', null, null)
)
insert into product_property (tenant_id, product_id, identifier, name, data_type, unit, decimals)
select p.tenant_id, p.id, s.identifier, s.name, s.data_type, s.unit, s.decimals::smallint
from seed s
join product p on p.product_key = 'uapm5k8w2t7x4n9q'
join tenant t on t.id = p.tenant_id and t.code = 'huadong-power'
on conflict (product_id, identifier) do nothing;

-- 服务器上的压力单位是 kPa，用倍率换成 MPa
with seed(property, node, scale) as (
    values ('press', 'nsu=urn:conduit:demo:pumps;s={id}.Press', 0.001::numeric), ('flow', 'nsu=urn:conduit:demo:pumps;s={id}.Flow', null),
           ('vibration', 'nsu=urn:conduit:demo:pumps;s={id}.Vibration', null), ('run', 'nsu=urn:conduit:demo:pumps;s={id}.Run', null)
)
insert into opcua_point (tenant_id, product_id, property, node, scale)
select p.tenant_id, p.id, s.property, s.node, s.scale
from seed s
join product p on p.product_key = 'uapm5k8w2t7x4n9q'
join tenant t on t.id = p.tenant_id and t.code = 'huadong-power'
on conflict (product_id, property) do nothing;

insert into opcua_server (tenant_id, gateway_device_id, name, url, security)
select g.tenant_id, g.id, v.name, 'opc.tcp://127.0.0.1:4850', v.security
from (values ('泵房 PLC', 'NONE'), ('泵房 PLC（加密）', 'SIGN_AND_ENCRYPT')) v(name, security)
join device g on g.device_key = 'demo-collector-01' and g.status = 'ENABLED'
join tenant t on t.id = g.tenant_id and t.code = 'huadong-power'
on conflict (gateway_device_id, name) do nothing;

-- 占位哈希任何口令都不匹配：水泵不直接连平台。只有这次新建的才设置采集
with pump as (
    insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status, gateway_device_id)
    select g.tenant_id, p.id, g.site_id, 'demo-pump-0' || n, n || '号循环水泵', repeat('0', 64), repeat('0', 32), 'ENABLED', g.id
    from device g
    join tenant t on t.id = g.tenant_id and t.code = 'huadong-power'
    join product p on p.tenant_id = g.tenant_id and p.product_key = 'uapm5k8w2t7x4n9q'
    cross join generate_series(1, 4) n
    where g.device_key = 'demo-collector-01' and g.status = 'ENABLED'
    on conflict (device_key) do nothing
    returning id, tenant_id, gateway_device_id, right(device_key, 1)::int as n
)
insert into opcua_address (device_id, tenant_id, server_id, node_key, interval_seconds)
select p.id, p.tenant_id, s.id, 'Pump0' || p.n, 10
from pump p
join opcua_server s on s.gateway_device_id = p.gateway_device_id
                   and s.name = case when p.n = 4 then '泵房 PLC（加密）' else '泵房 PLC' end;
