-- V1.1-D CoAP 上报：演示数据。只在演示租户华南水务，存在即跳过，不覆盖人工数据。
-- 3 台「土壤墒情仪（CoAP）」由模拟器用 CoAP 每分钟上报；最后一台每 20 分钟休眠 10 分钟，超过 5 分钟没上报即离线。
-- 部署时没有打开 CoAP，这 3 台就一直是「还没连过」。
insert into product (tenant_id, product_key, name, description, codec, http_offline_minutes, protocol)
select t.id, 'coapq7k2m9x4vd3s', '土壤墒情仪（CoAP）', '绿化灌溉监测，电池供电，经 NB-IoT 用 CoAP 上报', 'standard-json', 5, 'COAP'
from tenant t
where t.code = 'huanan-water'
  and not exists (select 1 from product p where p.tenant_id = t.id and p.name = '土壤墒情仪（CoAP）')
on conflict (product_key) do nothing;

with seed(identifier, name, unit, decimals, min_value, max_value) as (
    values ('temp', '土壤温度', '℃', 1, -20, 60),
           ('humidity', '土壤湿度', '%', 1, 0, 100),
           ('battery', '电池电量', '%', 0, 0, 100)
)
insert into product_property (tenant_id, product_id, identifier, name, data_type, unit, decimals, min_value, max_value)
select p.tenant_id, p.id, s.identifier, s.name, 'DOUBLE', s.unit, s.decimals, s.min_value, s.max_value
from seed s
join product p on p.product_key = 'coapq7k2m9x4vd3s'
join tenant t on t.id = p.tenant_id and t.code = 'huanan-water'
where not exists (select 1 from product_property pp where pp.product_id = p.id and pp.identifier = s.identifier);

-- 占位哈希任何口令都不匹配，由模拟器经平台管理员重置密钥
with source(device_key, name, ordinal) as (
    values ('demo-soil-coap-01', '1号绿地墒情仪', 1),
           ('demo-soil-coap-02', '2号绿地墒情仪', 2),
           ('demo-soil-coap-03', '3号绿地墒情仪（间歇休眠）', 1)
)
insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status)
select p.tenant_id, p.id,
       coalesce((select s.id from site s where s.tenant_id = t.id and s.code = 'demo-site-' || src.ordinal),
                (select s.id from site s where s.tenant_id = t.id and s.is_default)),
       src.device_key, src.name, repeat('0', 64), repeat('0', 32), 'ENABLED'
from source src
join tenant t on t.code = 'huanan-water'
join product p on p.tenant_id = t.id and p.product_key = 'coapq7k2m9x4vd3s'
on conflict (device_key) do nothing;
