-- V0.4-C OTA 固件升级：演示数据（表结构见 V18）。
-- 只在 4 个演示租户（default / huadong-power / huanan-water / xibei-energy）、存在即跳过、不覆盖人工数据。

-- 1. 有模拟器设备的两类 V4 演示产品（智能水表、光伏逆变器；按 V4 的产品 Key 与名称识别，绝不挂到人工建的产品下）
--    各两个固件包 1.0.0 与 1.1.0。文件内容由 SQL 确定性生成：一行
--    「conduit-demo-firmware-<产品Key>-<版本>\n」重复后截到 262144 字节（256 KiB，不到 1 MiB，即恰好 1 块），
--    两个版本内容不同；sha256 由 PostgreSQL 对同一内容计算。同产品同版本的包已存在（含人工上传）则跳过。
with source as (
    select t.id as tenant_id, p.id as product_id, p.product_key, v.version, v.age
    from tenant t
    join product p on p.tenant_id = t.id
        and p.name in ('智能水表', '光伏逆变器')
        and p.product_key in ('dejtincij1l0yqa4', 'w2fd1snbpqtlbzhr', '9jgfofkz0juzitzu', 'z60fbocjqk1cffaf',
                              'qd68hs6nyyvjzdlp', 'krt4olr7kdxcmn3i', 'a84uiv3uvcdrlci5', 'yl6159y2bl3xnt5y')
    cross join (values ('1.0.0', interval '30 days'), ('1.1.0', interval '7 days')) as v(version, age)
    where t.code in ('default', 'huadong-power', 'huanan-water', 'xibei-energy')
), content as (
    select s.*,
           substring(convert_to(repeat('conduit-demo-firmware-' || s.product_key || '-' || s.version || E'\n', 8000),
                                'UTF8') from 1 for 262144) as data
    from source s
), pkg as (
    insert into ota_package (tenant_id, product_id, version, file_name, size_bytes, sha256, description,
                             created_by_name, created_at)
    select c.tenant_id, c.product_id, c.version, 'demo-firmware-' || c.version || '.bin', length(c.data),
           encode(sha256(c.data), 'hex'), '演示固件（内容由迁移生成，供模拟器下载校验）', '演示数据', now() - c.age
    from content c
    on conflict (product_id, version) do nothing
    returning id, tenant_id, product_id, version
)
insert into ota_package_chunk (tenant_id, package_id, seq, data)
select pkg.tenant_id, pkg.id, 0, c.data
from pkg
join content c on c.product_id = pkg.product_id and c.version = pkg.version;

-- 2. 西北新能源的已完成批量升级示例任务「逆变器固件升级 1.1.0」（UPGRADE_FIRMWARE）：
--    光伏逆变器按设备 Key 排序的前 5 台升级到 1.1.0，第 2 台（与模拟器里安装恒失败的那台一致）报告「存储空间不足」，
--    其余成功；已过结果跟踪期，执行器不会认领。同租户已有同名任务、或 1.1.0 包不存在时什么也不做。
--    任务、设备记录与升级记录在同一条语句里插入：任务已存在时 CTE 不返回行，其余记录也不会插入。
--    升级记录的令牌哈希取随机值的哈希（没有对应的令牌，任务也早已结束）。
with source as (
    select t.id as tenant_id, p.id as product_id, p.product_key, pk.id as package_id,
           (select count(*) from (select 1 from device d
              where d.tenant_id = t.id and d.product_id = p.id and d.status <> 'RETIRED' limit 5) c) as n,
           (select min(u.id) from app_user u where u.tenant_id = t.id) as run_as
    from tenant t
    join product p on p.tenant_id = t.id and p.name = '光伏逆变器' and p.product_key = 'a84uiv3uvcdrlci5'
    join ota_package pk on pk.product_id = p.id and pk.version = '1.1.0'
    where t.code = 'xibei-energy'
      and not exists (select 1 from batch_job j where j.tenant_id = t.id and j.name = '逆变器固件升级 1.1.0')
), job as (
    insert into batch_job (tenant_id, name, type, product_id, product_key, target, scope_project_id, scope_site_id,
                           payload, rate, max_in_flight, canary_size, failure_threshold, min_samples_for_threshold,
                           deadline, tracking_until, state, total, succeeded_count, failed_count,
                           run_as_user_id, impersonated, created_by, created_by_name,
                           created_at, started_at, finished_at, updated_at)
    select s.tenant_id, '逆变器固件升级 1.1.0', 'UPGRADE_FIRMWARE', s.product_id, s.product_key,
           '{"type":"TENANT"}'::jsonb, null, null,
           jsonb_build_object('packageId', s.package_id, 'timeoutMinutes', 60), 10, 100, 0, 50, 10,
           now() - interval '1 day', now() - interval '1 day' + interval '10 minutes', 'COMPLETED',
           s.n, s.n - 1, 1,
           coalesce(s.run_as, 0), false, null, '演示数据',
           now() - interval '2 days', now() - interval '2 days',
           now() - interval '2 days' + interval '5 minutes', now() - interval '2 days' + interval '5 minutes'
    from source s
    where s.n >= 2
    returning id, tenant_id, product_id, started_at
), picked as (
    select j.id as job_id, j.tenant_id, j.started_at, s.package_id, d.id as device_id, d.device_key, d.seq,
           'u-demo-' || j.id || '-' || d.seq as upgrade_id
    from job j
    join source s on s.tenant_id = j.tenant_id
    join lateral (
        select dv.id, dv.device_key, row_number() over (order by dv.device_key)::int as seq
        from device dv
        where dv.tenant_id = j.tenant_id and dv.product_id = j.product_id and dv.status <> 'RETIRED'
        order by dv.device_key
        limit 5
    ) d on true
), items as (
    insert into batch_job_item (job_id, tenant_id, device_id, device_key, seq, state, reason, detail, ref_id, attempts,
                                started_at, finished_at)
    select p.job_id, p.tenant_id, p.device_id, p.device_key, p.seq,
           case when p.seq = 2 then 'FAILED' else 'SUCCEEDED' end,
           case when p.seq = 2 then 'DEVICE_FAILED' end,
           case when p.seq = 2 then 'code=3: 存储空间不足' end,
           p.upgrade_id, 1,
           p.started_at + p.seq * interval '2 seconds',
           p.started_at + p.seq * interval '2 seconds' + interval '20 seconds'
    from picked p
    returning job_id
)
insert into device_ota_upgrade (id, tenant_id, device_id, package_id, from_version, target_version, state, step,
                                percent, batch_job_id, token_hash, created_by_name, created_at, notified_at,
                                progress_at, finished_at, expires_at, device_code, device_message)
select p.upgrade_id, p.tenant_id, p.device_id, p.package_id, '1.0.0', '1.1.0',
       case when p.seq = 2 then 'FAILED' else 'SUCCEEDED' end,
       case when p.seq = 2 then 'FAILED' else 'INSTALLING' end,
       100, p.job_id,
       encode(sha256(convert_to(random()::text || clock_timestamp()::text || p.upgrade_id, 'UTF8')), 'hex'),
       '演示数据（批量 #' || p.job_id || '）',
       p.started_at + p.seq * interval '2 seconds',
       p.started_at + p.seq * interval '2 seconds',
       p.started_at + p.seq * interval '2 seconds' + interval '15 seconds',
       p.started_at + p.seq * interval '2 seconds' + interval '20 seconds',
       p.started_at + p.seq * interval '2 seconds' + interval '60 minutes',
       case when p.seq = 2 then 3 end,
       case when p.seq = 2 then '存储空间不足' end
from picked p;
