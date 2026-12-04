-- V0.4-B 设备开通与凭据：演示数据（表结构见 V16）。
-- 只在 4 个演示租户（default / huadong-power / huanan-water / xibei-energy）、存在即跳过、不覆盖人工数据。
-- 占位哈希与 V4 的种子设备一致（全零，任何口令都不会匹配），所以已退役设备永远连不上。

-- 1. 每个演示租户 1 台「已退役演示设备」：产品取该租户 id 最小的 V4 演示产品（按 V4 的产品 Key 识别，绝不挂到人工建的产品下），站点取默认站点，
--    带一条 CANCELLED(RETIRED) 轮换记录，用于展示退役状态与历史。设备已存在（含人工改过）则整体跳过。
with source as (
    select t.id as tenant_id, left('demo-retired-' || t.code, 32) as device_key,
           (select min(p.id) from product p where p.tenant_id = t.id
              and p.product_key in ('dejtincij1l0yqa4', 'w2fd1snbpqtlbzhr', '9jgfofkz0juzitzu', 'z60fbocjqk1cffaf',
                                    'qd68hs6nyyvjzdlp', 'krt4olr7kdxcmn3i', 'a84uiv3uvcdrlci5', 'yl6159y2bl3xnt5y')) as product_id,
           (select s.id from site s where s.tenant_id = t.id and s.is_default) as site_id
    from tenant t
    where t.code in ('default', 'huadong-power', 'huanan-water', 'xibei-energy')
), retired as (
    insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status,
                        retired_at, retired_by_name)
    select s.tenant_id, s.product_id, s.site_id, s.device_key, '已退役演示设备',
           repeat('0', 64), repeat('0', 32), 'RETIRED', now() - interval '3 days', '演示数据'
    from source s
    where s.product_id is not null and s.site_id is not null
    on conflict (device_key) do nothing
    returning id, tenant_id, device_key
)
insert into device_credential_rotation (id, tenant_id, device_id, state, created_by_name, created_at, expires_at,
                                        completed_at, reason)
select 'r-demo-retired-' || r.id, r.tenant_id, r.id, 'CANCELLED', '演示数据',
       now() - interval '4 days', now() - interval '3 days', null, 'RETIRED'
from retired r;

-- 2. 西北新能源的已完成批量轮换示例任务「逆变器季度轮换密钥」（ROTATE_SECRET）：
--    光伏逆变器按设备 Key 排序的前 5 台，第 1 台（与模拟器里始终拒绝轮换的那台一致）被设备拒绝，其余成功；
--    已过结果跟踪期，执行器不会认领。同租户已有同名任务即跳过；产品不存在时什么也不做。
--    任务、设备记录与轮换记录在同一条语句里插入：任务已存在时 CTE 不返回行，其余记录也不会插入。
with source as (
    select t.id as tenant_id, p.id as product_id, p.product_key,
           (select count(*) from (select 1 from device d
              where d.tenant_id = t.id and d.product_id = p.id and d.status <> 'RETIRED' limit 5) c) as n,
           (select min(u.id) from app_user u where u.tenant_id = t.id) as run_as
    from tenant t
    join product p on p.tenant_id = t.id and p.name = '光伏逆变器'
    where t.code = 'xibei-energy'
      and not exists (select 1 from batch_job j where j.tenant_id = t.id and j.name = '逆变器季度轮换密钥')
), job as (
    insert into batch_job (tenant_id, name, type, product_id, product_key, target, scope_project_id, scope_site_id,
                           payload, rate, max_in_flight, canary_size, failure_threshold, min_samples_for_threshold,
                           deadline, tracking_until, state, total, succeeded_count, failed_count,
                           run_as_user_id, impersonated, created_by, created_by_name,
                           created_at, started_at, finished_at, updated_at)
    select s.tenant_id, '逆变器季度轮换密钥', 'ROTATE_SECRET', s.product_id, s.product_key,
           '{"type":"TENANT"}'::jsonb, null, null,
           '{}'::jsonb, 10, 100, 0, 50, 10,
           now() - interval '1 day', now() - interval '1 day' + interval '10 minutes', 'COMPLETED',
           s.n, s.n - 1, 1,
           coalesce(s.run_as, 0), false, null, '演示数据',
           now() - interval '2 days', now() - interval '2 days',
           now() - interval '2 days' + interval '3 minutes', now() - interval '2 days' + interval '3 minutes'
    from source s
    where s.n > 0
    returning id, tenant_id, product_id, started_at
), picked as (
    select j.id as job_id, j.tenant_id, j.started_at, d.id as device_id, d.device_key, d.seq,
           'r-demo-' || j.id || '-' || d.seq as rotation_id
    from job j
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
           case when p.seq = 1 then 'FAILED' else 'SUCCEEDED' end,
           case when p.seq = 1 then 'REJECTED' end,
           case when p.seq = 1 then 'code=1: 设备不支持在线轮换' end,
           p.rotation_id, 1,
           p.started_at + p.seq * interval '1 second',
           p.started_at + p.seq * interval '1 second' + interval '3 seconds'
    from picked p
    returning job_id
)
insert into device_credential_rotation (id, tenant_id, device_id, state, batch_job_id, created_by_name, created_at,
                                        acked_at, completed_at, expires_at, device_code, device_message)
select p.rotation_id, p.tenant_id, p.device_id,
       case when p.seq = 1 then 'REJECTED' else 'COMPLETED' end,
       p.job_id, '演示数据（批量 #' || p.job_id || '）',
       p.started_at + p.seq * interval '1 second',
       p.started_at + p.seq * interval '1 second' + interval '1 second',
       case when p.seq = 1 then null else p.started_at + p.seq * interval '1 second' + interval '3 seconds' end,
       now() - interval '1 day',
       case when p.seq = 1 then 1 end,
       case when p.seq = 1 then '设备不支持在线轮换' end
from picked p;
