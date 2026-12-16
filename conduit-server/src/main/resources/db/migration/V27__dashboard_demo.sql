-- V0.6-A 仪表盘演示数据（表结构见 V26），设计见 2026-12-15-conduit-v0.6a-assets-dashboards-design.md 第 6.1 节。
-- 只在 4 个演示租户；同租户已有同名仪表盘即跳过（不覆盖人工修改）；创建人与更新人为「演示数据」。
-- 产品按 V4 的产品 Key 与名称一起识别（不挂到人工建的同名产品上），属性须在该产品的物模型中；
-- 设备按产品内启用设备的 Key 排序取第 N 台（大屏按站点 demo-site-1 内排序），不写死 Key；查不到设备或产品的组件不写入（不生成悬空引用）。
-- 布局直接写成 LayoutValidator 的规范化形式（schema、settings 与各组件 limit 都已补齐），与接口保存的结果一致。
-- 本迁移不移动任何演示设备、不写告警数据：告警组件的内容来自 V23 演示规则运行中产生的告警。

with board(tenant_code, board_code, name, description, site_code, preset, refresh) as (
    values
        ('default', 'overview', '运行总览', '演示数据：全租户运行概况，数值由设备模拟器生成', null, '24h', '30s'),
        ('huadong-power', 'overview', '运行总览', '演示数据：全租户运行概况，数值由设备模拟器生成', null, '24h', '30s'),
        ('huanan-water', 'overview', '运行总览', '演示数据：全租户运行概况，数值由设备模拟器生成', null, '24h', '30s'),
        ('xibei-energy', 'overview', '运行总览', '演示数据：全租户运行概况，数值由设备模拟器生成', null, '24h', '30s'),
        ('xibei-energy', 'screen', '光伏电站大屏', '演示数据：西北光伏东区站点大屏，每 10 秒刷新', 'demo-site-1', '24h', '10s')
),
-- 产品槽位：每个租户两个演示产品
slot(tenant_code, slot, product_key, product_name) as (
    values
        ('default', 1, 'dejtincij1l0yqa4', '三相电表（演示）'),
        ('default', 2, 'w2fd1snbpqtlbzhr', '环境传感器'),
        ('huadong-power', 1, '9jgfofkz0juzitzu', '三相电表（华东）'),
        ('huadong-power', 2, 'z60fbocjqk1cffaf', '变压器温控器'),
        ('huanan-water', 1, 'qd68hs6nyyvjzdlp', '智能水表'),
        ('huanan-water', 2, 'krt4olr7kdxcmn3i', '水质监测仪'),
        ('xibei-energy', 1, 'a84uiv3uvcdrlci5', '光伏逆变器'),
        ('xibei-energy', 2, 'yl6159y2bl3xnt5y', '气象站')
),
-- 组件：网格位置与静态 config（设备、属性、产品 Key 由下面的引用补进来）；title 为空时由设备名 + 属性名生成
widget(tenant_code, board_code, seq, wid, type, title, x, y, w, h, cfg) as (
    select o.tenant_code, 'overview', v.seq, v.wid, v.type, v.title, v.x, v.y, v.w, v.h,
           case when v.wid = 'w-value-2' then coalesce(o.value2_cfg, '{}'::jsonb)
                when v.wid = 'w-gauge' then o.gauge_cfg
                else v.cfg end
    from (values
        ('default', '{"thresholds": {"warning": 30, "critical": 35, "direction": "ABOVE"}}'::jsonb,
         '{"min": 0, "max": 100}'::jsonb),
        ('huadong-power', '{"thresholds": {"warning": 85, "critical": 95, "direction": "ABOVE"}}'::jsonb,
         '{"min": 0, "max": 150}'::jsonb),
        ('huanan-water', '{"thresholds": {"warning": 6.5, "direction": "BELOW"}}'::jsonb,
         '{"min": 0, "max": 1}'::jsonb),
        ('xibei-energy', null::jsonb, '{"min": 0, "max": 100}'::jsonb)
    ) o(tenant_code, value2_cfg, gauge_cfg)
    cross join (values
        (1, 'w-status', 'DEVICE_STATUS', '设备状态', 0, 0, 6, 6, '{"scope": {"type": "TENANT"}}'::jsonb),
        (2, 'w-value-1', 'VALUE', null, 6, 0, 5, 3, '{}'::jsonb),
        (3, 'w-value-2', 'VALUE', null, 6, 3, 5, 3, '{}'::jsonb),
        (4, 'w-gauge', 'GAUGE', null, 11, 0, 6, 6, '{}'::jsonb),
        (5, 'w-text', 'TEXT', '看板说明', 17, 0, 7, 6,
         '{"text": "本看板为演示数据。\n数值由设备模拟器生成，曲线中的断开处表示该时段没有上报（缺测不补零）。\n告警列表显示演示告警规则运行中开出的活跃告警。"}'::jsonb),
        (6, 'w-line', 'LINE', '趋势', 0, 6, 12, 8, '{}'::jsonb),
        (7, 'w-bar', 'BAR', '设备对比', 12, 6, 12, 8, '{"sort": "DESC"}'::jsonb),
        (8, 'w-table', 'DEVICE_TABLE', '一号站点设备', 0, 14, 14, 8,
         '{"scope": {"type": "SITE", "code": "demo-site-1"}, "limit": 20}'::jsonb),
        (9, 'w-alarms', 'ALARM_LIST', '活跃告警', 14, 14, 10, 8, '{"scope": {"type": "TENANT"}, "limit": 10}'::jsonb)
    ) v(seq, wid, type, title, x, y, w, h, cfg)
    union all
    select 'xibei-energy', 'screen', v.seq, v.wid, v.type, v.title, v.x, v.y, v.w, v.h, v.cfg
    from (values
        (1, 'w-status', 'DEVICE_STATUS', '东区设备状态', 0, 0, 6, 6,
         '{"scope": {"type": "SITE", "code": "demo-site-1"}}'::jsonb),
        (2, 'w-pac-1', 'VALUE', null, 6, 0, 5, 3, '{}'::jsonb),
        (3, 'w-pac-2', 'VALUE', null, 11, 0, 5, 3, '{}'::jsonb),
        (4, 'w-pac-3', 'VALUE', null, 6, 3, 5, 3, '{}'::jsonb),
        (5, 'w-pac-4', 'VALUE', null, 11, 3, 5, 3, '{}'::jsonb),
        (6, 'w-gauge', 'GAUGE', '辐照度', 16, 0, 8, 6, '{"min": 0, "max": 1200}'::jsonb),
        (7, 'w-line', 'LINE', '功率与辐照度', 0, 6, 14, 8, '{}'::jsonb),
        (8, 'w-bar', 'BAR', '日发电量', 14, 6, 10, 8, '{"sort": "DESC"}'::jsonb),
        (9, 'w-table', 'DEVICE_TABLE', '逆变器', 0, 14, 14, 8,
         '{"scope": {"type": "SITE", "code": "demo-site-1"}, "limit": 20}'::jsonb),
        (10, 'w-alarms', 'ALARM_LIST', '东区活跃告警', 14, 14, 10, 8,
         '{"scope": {"type": "SITE", "code": "demo-site-1"}, "limit": 10}'::jsonb)
    ) v(seq, wid, type, title, x, y, w, h, cfg)
),
-- 引用：组件用到的（产品槽位，属性，第 rn_from～rn_to 台）；site_code 非空时按该站点内的设备 Key 排序；
-- rn_from 为空 = 只引用产品与属性（DEVICE_TABLE 的列）；rn 为负数 = 从后往前数（-1 为按 Key 排序的最后一台启用设备）
ref(tenant_code, board_code, wid, ord, slot, property, rn_from, rn_to, site_code) as (
    values
        ('default', 'overview', 'w-value-1', 1, 1, 'Ua', 1, 1, null),
        ('default', 'overview', 'w-value-2', 1, 2, 'temp', 1, 1, null),
        ('default', 'overview', 'w-gauge', 1, 2, 'humidity', 1, 1, null),
        ('default', 'overview', 'w-line', 1, 1, 'Ia', 1, 3, null),
        ('default', 'overview', 'w-bar', 1, 1, 'EPimp', 1, 6, null),
        ('default', 'overview', 'w-table', 1, 1, 'Ua', null, null, null),
        ('default', 'overview', 'w-table', 2, 1, 'Ia', null, null, null),
        ('default', 'overview', 'w-table', 3, 1, 'EPimp', null, null, null),

        ('huadong-power', 'overview', 'w-value-1', 1, 1, 'Ua', 1, 1, null),
        ('huadong-power', 'overview', 'w-value-2', 1, 2, 'oilTemp', 1, 1, null),
        ('huadong-power', 'overview', 'w-gauge', 1, 2, 'oilTemp', 1, 1, null),
        ('huadong-power', 'overview', 'w-line', 1, 1, 'Ua', 1, 2, null),
        ('huadong-power', 'overview', 'w-line', 2, 2, 'oilTemp', 1, 1, null),
        ('huadong-power', 'overview', 'w-bar', 1, 1, 'EPimp', 1, 6, null),
        ('huadong-power', 'overview', 'w-table', 1, 1, 'Ua', null, null, null),
        ('huadong-power', 'overview', 'w-table', 2, 1, 'Ia', null, null, null),
        ('huadong-power', 'overview', 'w-table', 3, 1, 'EPimp', null, null, null),

        ('huanan-water', 'overview', 'w-value-1', 1, 1, 'flow', 1, 1, null),
        ('huanan-water', 'overview', 'w-value-2', 1, 2, 'ph', 1, 1, null),
        ('huanan-water', 'overview', 'w-gauge', 1, 1, 'pressure', 1, 1, null),
        ('huanan-water', 'overview', 'w-line', 1, 1, 'flow', 1, 3, null),
        -- 最后一台水表是模拟器的间歇在线设备（每 10 分钟离线 2 分钟），曲线上可看到缺口处断线
        ('huanan-water', 'overview', 'w-line', 2, 1, 'flow', -1, -1, null),
        ('huanan-water', 'overview', 'w-bar', 1, 1, 'totalVol', 1, 6, null),
        ('huanan-water', 'overview', 'w-table', 1, 1, 'flow', null, null, null),
        ('huanan-water', 'overview', 'w-table', 2, 1, 'pressure', null, null, null),
        ('huanan-water', 'overview', 'w-table', 3, 1, 'totalVol', null, null, null),

        ('xibei-energy', 'overview', 'w-value-1', 1, 1, 'pac', 1, 1, null),
        ('xibei-energy', 'overview', 'w-value-2', 1, 2, 'irradiance', 1, 1, null),
        ('xibei-energy', 'overview', 'w-gauge', 1, 1, 'invTemp', 1, 1, null),
        ('xibei-energy', 'overview', 'w-line', 1, 1, 'pac', 1, 4, null),
        ('xibei-energy', 'overview', 'w-bar', 1, 1, 'eday', 1, 10, null),
        ('xibei-energy', 'overview', 'w-table', 1, 1, 'pac', null, null, null),
        ('xibei-energy', 'overview', 'w-table', 2, 1, 'eday', null, null, null),
        ('xibei-energy', 'overview', 'w-table', 3, 1, 'invTemp', null, null, null),

        ('xibei-energy', 'screen', 'w-pac-1', 1, 1, 'pac', 1, 1, 'demo-site-1'),
        ('xibei-energy', 'screen', 'w-pac-2', 1, 1, 'pac', 2, 2, 'demo-site-1'),
        ('xibei-energy', 'screen', 'w-pac-3', 1, 1, 'pac', 3, 3, 'demo-site-1'),
        ('xibei-energy', 'screen', 'w-pac-4', 1, 1, 'pac', 4, 4, 'demo-site-1'),
        ('xibei-energy', 'screen', 'w-gauge', 1, 2, 'irradiance', 1, 1, 'demo-site-1'),
        ('xibei-energy', 'screen', 'w-line', 1, 1, 'pac', 1, 4, 'demo-site-1'),
        ('xibei-energy', 'screen', 'w-line', 2, 2, 'irradiance', 1, 1, 'demo-site-1'),
        ('xibei-energy', 'screen', 'w-bar', 1, 1, 'eday', 1, 20, 'demo-site-1'),
        ('xibei-energy', 'screen', 'w-table', 1, 1, 'pac', null, null, null),
        ('xibei-energy', 'screen', 'w-table', 2, 1, 'eday', null, null, null),
        ('xibei-energy', 'screen', 'w-table', 3, 1, 'invTemp', null, null, null)
),
-- 识别到的演示产品（Key + 名称都对上）
product_slot as (
    select s.tenant_code, s.slot, t.id as tenant_id, p.id as product_id, p.product_key
    from slot s
    join tenant t on t.code = s.tenant_code
    join product p on p.tenant_id = t.id and p.product_key = s.product_key and p.name = s.product_name
),
-- 演示产品的启用设备：产品内正序 rn_all、倒序 rn_rev，产品 + 站点内排序 rn_site。
-- 只取启用设备：V17 的退役演示设备挂在演示产品下，Key 以 demo-retired- 开头，排序会排到部分产品的第一台
ranked as (
    select d.product_id, d.device_key, d.name, si.code as site_code,
           row_number() over (partition by d.product_id order by d.device_key) as rn_all,
           row_number() over (partition by d.product_id order by d.device_key desc) as rn_rev,
           row_number() over (partition by d.product_id, d.site_id order by d.device_key) as rn_site
    from device d
    join site si on si.id = d.site_id and si.tenant_id = d.tenant_id
    where d.product_id in (select product_id from product_slot)
      and d.status = 'ENABLED'
),
-- 引用解析：产品找不到、属性不在物模型中、第 N 台不存在的引用全部丢弃
resolved as (
    select r.tenant_code, r.board_code, r.wid, r.ord, n.rn, ps.product_key, r.property, pp.name as property_name,
           dv.device_key, dv.name as device_name
    from ref r
    join product_slot ps on ps.tenant_code = r.tenant_code and ps.slot = r.slot
    join product_property pp on pp.product_id = ps.product_id and pp.identifier = r.property
    left join lateral generate_series(r.rn_from, r.rn_to) n(rn) on true
    left join ranked dv on dv.product_id = ps.product_id and r.rn_from is not null
        and (case when r.site_code is not null then dv.rn_site
                  when n.rn > 0 then dv.rn_all
                  else -dv.rn_rev end) = n.rn
        and (r.site_code is null or dv.site_code = r.site_code)
    where r.rn_from is null or dv.device_key is not null
),
-- 按类型组装 config；组装不出（缺设备 / 缺产品）的为 null，不写入
built as (
    select w.tenant_code, w.board_code, w.seq,
           case
               when w.type in ('VALUE', 'GAUGE') then (
                   select w.cfg || jsonb_build_object('deviceKey', x.device_key, 'property', x.property)
                   from resolved x
                   where (x.tenant_code, x.board_code, x.wid) = (w.tenant_code, w.board_code, w.wid)
                   order by x.ord, x.rn limit 1)
               when w.type = 'LINE' then (
                   select w.cfg || jsonb_build_object('series', jsonb_agg(
                           jsonb_build_object('deviceKey', x.device_key, 'property', x.property) order by x.ord, x.rn))
                   from resolved x
                   where (x.tenant_code, x.board_code, x.wid) = (w.tenant_code, w.board_code, w.wid)
                   having count(*) > 0)
               when w.type = 'BAR' then (
                   select w.cfg || jsonb_build_object('property', min(x.property),
                           'deviceKeys', jsonb_agg(x.device_key order by x.ord, x.rn))
                   from resolved x
                   where (x.tenant_code, x.board_code, x.wid) = (w.tenant_code, w.board_code, w.wid)
                   having count(*) > 0)
               when w.type = 'DEVICE_TABLE' then (
                   select w.cfg || jsonb_build_object('productKey', min(x.product_key),
                           'properties', jsonb_agg(x.property order by x.ord))
                   from resolved x
                   where (x.tenant_code, x.board_code, x.wid) = (w.tenant_code, w.board_code, w.wid)
                   having count(*) > 0)
               else w.cfg
           end as config,
           coalesce(w.title, (
               select left(x.device_name || ' ' || x.property_name, 64)
               from resolved x
               where (x.tenant_code, x.board_code, x.wid) = (w.tenant_code, w.board_code, w.wid)
               order by x.ord, x.rn limit 1)) as title,
           w.wid, w.type, w.x, w.y, w.w, w.h
    from widget w
)
insert into dashboard (tenant_id, scope_project_id, scope_site_id, name, description, layout, created_by_name,
                       updated_by_name)
select t.id, null, si.id, b.name, b.description,
       jsonb_build_object(
           'schema', 1,
           'settings', jsonb_build_object('timeRange', jsonb_build_object('preset', b.preset), 'refresh', b.refresh),
           'widgets', coalesce((
               select jsonb_agg(jsonb_strip_nulls(jsonb_build_object(
                          'id', x.wid, 'type', x.type, 'title', x.title,
                          'x', x.x, 'y', x.y, 'w', x.w, 'h', x.h)) || jsonb_build_object('config', x.config)
                      order by x.seq)
               from built x
               where x.tenant_code = b.tenant_code and x.board_code = b.board_code and x.config is not null
                 -- 站点范围的组件只在该站点存在时写入（不生成悬空范围）
                 and (x.config #>> '{scope,type}' is distinct from 'SITE'
                      or exists (select 1 from site s2 where s2.tenant_id = t.id
                                 and s2.code = x.config #>> '{scope,code}'))
           ), '[]'::jsonb)),
       '演示数据', '演示数据'
from board b
join tenant t on t.code = b.tenant_code
left join site si on si.tenant_id = t.id and si.code = b.site_code
where (b.site_code is null or si.id is not null)
  and not exists (select 1 from dashboard d where d.tenant_id = t.id and d.name = b.name);
