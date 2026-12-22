-- V0.6-C 报表计划演示数据（表结构见 V29），设计见 2026-12-16-conduit-v0.6c-report-schedules-design.md 第 12 节。
-- 只在三个演示租户，同租户已有同名计划即跳过（不覆盖人工修改）。
-- 三条计划一律以停用创建：owner 与 next_run_at 为空、disabled_reason = NO_OWNER。启用时由应用把启用者设为负责人并按
-- 计划时区计算下次运行时刻，本迁移不做任何时区计算（演示租户全新安装时可能没有任何用户）。
-- 收件人为该租户启用且已填邮箱的用户（按 id 取前 20），另填 <租户编码>-report@demo.conduit.local（Mailpit 收取），
-- 因此没有用户时也有收件人。收件人行只随本次新建的计划写入，重放不会加回人工移除的收件人。

with seed(tenant_code, name, type, frequency, weekday, description) as (
    values
        ('huadong-power', '每日告警汇总', 'ALARM_SUMMARY', 'DAILY', null::smallint,
         '演示数据：汇总前一天开启的全部级别告警'),
        ('xibei-energy', '光伏逆变器周报', 'TELEMETRY', 'WEEKLY', 1::smallint,
         '演示数据：上一周光伏逆变器交流功率与日发电量（日桶）'),
        ('huanan-water', '每日设备状态', 'DEVICE_STATUS', 'DAILY', null::smallint,
         '演示数据：生成时刻的设备状态快照')
),
created as (
    insert into report_schedule (tenant_id, name, description, type, params, frequency, weekday, send_time, timezone,
                                 extra_emails, enabled, disabled_reason, created_by_name, updated_by_name)
    select t.id, s.name, s.description, s.type, coalesce(inverter.params, '{}'::jsonb), s.frequency, s.weekday,
           time '08:00', 'Asia/Shanghai', array[t.code || '-report@demo.conduit.local'], false, 'NO_OWNER',
           '演示数据', '演示数据'
    from seed s
    join tenant t on t.code = s.tenant_code
    -- 遥测参数：按 V4 的产品 Key 与名称识别逆变器（不挂到人工建的产品上），两个测点须都在物模型中；
    -- 设备取启用设备按 Key 排序前 20 台（V17 的退役演示设备不取）。一台都没有时本行为空
    left join lateral (
        select jsonb_build_object('productKey', p.product_key,
                                  'deviceKeys', jsonb_agg(d.device_key order by d.device_key),
                                  'properties', jsonb_build_array('pac', 'eday')) as params
        from product p
        cross join lateral (
            select device_key from device
            where device.tenant_id = p.tenant_id and device.product_id = p.id and device.status = 'ENABLED'
            order by device_key
            limit 20
        ) d
        where s.type = 'TELEMETRY'
          and p.tenant_id = t.id and p.product_key = 'a84uiv3uvcdrlci5' and p.name = '光伏逆变器'
          and (select count(*) from product_property pp
               where pp.product_id = p.id and pp.identifier in ('pac', 'eday') and pp.data_type <> 'TEXT') = 2
        group by p.id, p.product_key
    ) inverter on true
    -- 遥测计划没有可用的产品或设备时整条跳过（参数要求 1～20 台设备）
    where (s.type <> 'TELEMETRY' or inverter.params is not null)
      and not exists (select 1 from report_schedule r where r.tenant_id = t.id and r.name = s.name)
    returning id, tenant_id
)
insert into report_schedule_recipient (tenant_id, schedule_id, user_id)
select c.tenant_id, c.id, u.id
from created c
cross join lateral (
    select id from app_user
    where app_user.tenant_id = c.tenant_id and app_user.status = 'ACTIVE' and btrim(coalesce(app_user.email, '')) <> ''
    order by id
    limit 20
) u;
