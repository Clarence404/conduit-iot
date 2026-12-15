-- V0.4-D 网关与子设备：演示数据（表结构见 V24，spec 10）。
-- 只在演示租户华东电力运维（huadong-power）、存在即跳过、不覆盖人工数据。
-- 网关设备的占位哈希与 V4 的种子设备一致（全零，任何口令都不会匹配），由模拟器经平台管理员重置密钥后连接。

-- 1. 网关产品「配电房网关」（GATEWAY，无物模型属性）。同租户已有同名产品（含人工建的）即跳过；
--    之后的语句只按这里的固定产品 Key 识别，绝不把网关挂到人工建的产品下。
insert into product (tenant_id, product_key, name, description, codec, node_type)
select t.id, 'gwhd3p8x2k7m5q1n', '配电房网关', '配电房边缘网关：现场采集电表后经网关批量上报', 'standard-json', 'GATEWAY'
from tenant t
where t.code = 'huadong-power'
  and not exists (select 1 from product p where p.tenant_id = t.id and p.name = '配电房网关')
on conflict (product_key) do nothing;

-- 2. 两台网关 demo-gw-01 / demo-gw-02，站点按 V7 规则取演示站点 demo-site-1 / demo-site-2（不存在时取默认站点），不挂资产；
--    并在同一条语句里把「三相电表（华东）」（按 V4 的产品 Key 识别）按设备 Key 排序的第 1～8 台绑到 demo-gw-01、
--    第 9～16 台绑到 demo-gw-02，其余电表（V4 的 20 台中最后 4 台）照常直连（spec 10：保留直连电表作对照）。
--    只有本次新插入的网关才绑定（网关已存在时 CTE 不返回行，重复执行什么也不改）；只绑当前未绑定的电表，已有人工绑定的不覆盖、
--    也不顺延到下一台；已退役的电表不参与排序。
with source(device_key, name, ordinal) as (
    values ('demo-gw-01', '1号配电房网关', 1),
           ('demo-gw-02', '2号配电房网关', 2)
), gateway as (
    insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status)
    select t.id, p.id,
           coalesce((select s.id from site s where s.tenant_id = t.id and s.code = 'demo-site-' || src.ordinal),
                    (select s.id from site s where s.tenant_id = t.id and s.is_default)),
           src.device_key, src.name, repeat('0', 64), repeat('0', 32), 'ENABLED'
    from source src
    join tenant t on t.code = 'huadong-power'
    join product p on p.tenant_id = t.id and p.product_key = 'gwhd3p8x2k7m5q1n' and p.node_type = 'GATEWAY'
    where not exists (select 1 from device d where d.device_key = src.device_key)
    on conflict (device_key) do nothing
    returning id, tenant_id, device_key
), meter as (
    select d.id, d.tenant_id, d.gateway_device_id,
           row_number() over (order by d.device_key) as rn
    from device d
    join tenant t on t.id = d.tenant_id and t.code = 'huadong-power'
    join product p on p.id = d.product_id and p.tenant_id = d.tenant_id
                  and p.product_key = '9jgfofkz0juzitzu' and p.node_type = 'DIRECT'
    where d.status <> 'RETIRED'
)
update device d
set gateway_device_id = g.id, updated_at = now()
from meter m
join gateway g on g.tenant_id = m.tenant_id
              and g.device_key = case when m.rn <= 8 then 'demo-gw-01' when m.rn <= 16 then 'demo-gw-02' end
where d.id = m.id
  and m.gateway_device_id is null;
