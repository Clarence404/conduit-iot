-- V1.1-A HTTP 上报：演示数据（表结构见 V39）。只在演示租户华南水务，存在即跳过，不覆盖人工数据。
-- 3 台「环境监测仪（HTTP）」由模拟器用 HTTP 每分钟上报；其中一台每 20 分钟休眠 10 分钟，超过 5 分钟没上报即离线。
insert into product (tenant_id, product_key, name, description, codec, http_offline_minutes)
select t.id, 'htthn4w9c2e6r8vx', '环境监测仪（HTTP）', '泵站环境监测，电池供电，经 4G 用 HTTP 上报', 'standard-json', 5
from tenant t
where t.code = 'huanan-water'
  and not exists (select 1 from product p where p.tenant_id = t.id and p.name = '环境监测仪（HTTP）')
on conflict (product_key) do nothing;

with seed(identifier, name, unit, decimals, min_value, max_value) as (
    values ('temp', '温度', '℃', 1, -40, 80),
           ('humidity', '相对湿度', '%', 1, 0, 100),
           ('battery', '电池电量', '%', 0, 0, 100)
)
insert into product_property (tenant_id, product_id, identifier, name, data_type, unit, decimals, min_value, max_value)
select p.tenant_id, p.id, s.identifier, s.name, 'DOUBLE', s.unit, s.decimals, s.min_value, s.max_value
from seed s
join product p on p.product_key = 'htthn4w9c2e6r8vx'
join tenant t on t.id = p.tenant_id and t.code = 'huanan-water'
where not exists (select 1 from product_property pp where pp.product_id = p.id and pp.identifier = s.identifier);

-- 占位哈希任何口令都不匹配，由模拟器经平台管理员重置密钥
with source(device_key, name, ordinal) as (
    values ('demo-env-http-01', '1号泵站环境监测仪', 1),
           ('demo-env-http-02', '2号泵站环境监测仪', 2),
           ('demo-env-http-03', '3号泵站环境监测仪（间歇休眠）', 1)
)
insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status)
select p.tenant_id, p.id,
       coalesce((select s.id from site s where s.tenant_id = t.id and s.code = 'demo-site-' || src.ordinal),
                (select s.id from site s where s.tenant_id = t.id and s.is_default)),
       src.device_key, src.name, repeat('0', 64), repeat('0', 32), 'ENABLED'
from source src
join tenant t on t.code = 'huanan-water'
join product p on p.tenant_id = t.id and p.product_key = 'htthn4w9c2e6r8vx'
on conflict (device_key) do nothing;
