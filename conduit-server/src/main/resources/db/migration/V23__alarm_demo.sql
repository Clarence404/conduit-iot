-- V0.5-B 规则与告警：演示数据（表结构见 V22），设计见 2026-12-11-conduit-v0.5b-rules-alarms-design.md 第 9 节。
-- 只在演示租户、存在即跳过、不覆盖人工数据。演示现象由模拟器产生：
--   华东电力「变压器温控器」：模拟器让设备 Key 排序第一台每 10 分钟有约 4 分钟绕组温度 92～95 ℃（其余时间不超过约 65 ℃）；
--   华南水务「智能水表」：间歇在线设备每 10 分钟离线 2 分钟，离线 1 分钟即开告警、上线即恢复；
--   西北新能源「光伏逆变器」：日发电量（设备当日累计）白天约 9 点后超过 50 kWh，次日 0 点归零后恢复。

-- 1. 三条演示规则。产品按 V4 演示产品的 Key 与名称识别（绝不挂到人工建的产品下），引用的属性须在物模型中；
--    同租户已有同名规则（含人工改过参数、级别或停用的）即跳过。另填邮箱保证全新安装（演示租户还没有用户）时也有收件人，
--    由演示环境的 Mailpit 收取。参数与接口校验（RuleParams）一致：阈值为数字、比较符 GT、持续分钟为整数。
with seed(tenant_code, product_key, product_name, property, name, type, severity, params, description) as (
    values
        ('huadong-power', 'z60fbocjqk1cffaf', '变压器温控器', 'oilTemp',
         '绕组温度 > 90 ℃ 持续 3 分钟', 'THRESHOLD', 'CRITICAL',
         '{"property":"oilTemp","op":"GT","value":90,"durationMinutes":3,"recoverMinutes":0}',
         '演示：绕组温度持续超过 90 ℃ 3 分钟即开告警，回落即恢复'),
        ('huanan-water', 'qd68hs6nyyvjzdlp', '智能水表', null,
         '水表离线超过 1 分钟', 'OFFLINE', 'MAJOR',
         '{"offlineMinutes":1}',
         '演示：间歇在线水表每 10 分钟离线 2 分钟，离线 1 分钟开告警、上线恢复'),
        ('xibei-energy', 'a84uiv3uvcdrlci5', '光伏逆变器', 'eday',
         '日发电量超过 50 kWh', 'DAILY', 'MINOR',
         '{"property":"eday","method":"DEVICE_TOTAL","direction":"ABOVE","limit":50}',
         '演示：设备上报的当日累计发电量超过 50 kWh 开告警，次日归零后恢复')
)
insert into alarm_rule (tenant_id, product_id, name, type, severity, enabled, params, extra_emails, description,
                        created_by_name)
select t.id, p.id, s.name, s.type, s.severity, true, s.params::jsonb,
       array[t.code || '-alarm@demo.conduit.local'], s.description, '演示数据'
from seed s
join tenant t on t.code = s.tenant_code
join product p on p.tenant_id = t.id and p.product_key = s.product_key and p.name = s.product_name
where (s.property is null
       or exists (select 1 from product_property pp where pp.product_id = p.id and pp.identifier = s.property))
  and not exists (select 1 from alarm_rule r where r.tenant_id = t.id and r.name = s.name);

-- 2. 演示租户中邮箱为空（null 或空白）的用户补演示邮箱（<用户名>@demo.conduit.local，Mailpit 收取）；已有邮箱的不改，平台管理员（无租户）不改。
--    迁移只作用于此刻已有的用户：之后由演示脚本或界面创建的用户需在「个人资料」或用户页自行填写邮箱。
update app_user u
set email = u.username || '@demo.conduit.local'
from tenant t
where t.id = u.tenant_id
  and t.code in ('default', 'huadong-power', 'huanan-water', 'xibei-energy')
  and (u.email is null or btrim(u.email) = '');
