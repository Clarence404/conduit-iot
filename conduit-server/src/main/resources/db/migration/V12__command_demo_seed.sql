-- V0.4-A1 演示数据：为演示产品补充可下发的服务定义，配合模拟器的指令响应使用。
-- 按租户编码 + 产品名称定位，已存在的服务（含人工修改过的）不覆盖；产品不存在时什么也不做。
insert into product_service (tenant_id, product_id, identifier, name, description, input_params, timeout_seconds)
select t.id, p.id, s.identifier, s.name, s.description, cast(s.input_params as jsonb), 10
from (values
    ('huanan-water', '智能水表', 'setValve', '开关阀', '远程开启或关闭水表阀门',
        '[{"identifier":"open","name":"开阀","dataType":"BOOL","required":true,"min":null,"max":null,"decimals":null,"enumItems":null,"unit":null}]'),
    ('huanan-water', '智能水表', 'selfTest', '自检', '触发设备自检（演示设备固定返回未通过）', '[]'),
    ('xibei-energy', '光伏逆变器', 'setPowerLimit', '有功限值', '限制逆变器有功输出占额定功率的百分比',
        '[{"identifier":"percent","name":"限值百分比","dataType":"INT","required":true,"min":0.0,"max":100.0,"decimals":null,"enumItems":null,"unit":"%"}]'),
    ('xibei-energy', '光伏逆变器', 'diagnose', '诊断', '触发设备诊断（演示设备不回执，用于观察超时）', '[]'),
    ('default', '三相电表（演示）', 'selfTest', '自检', '触发设备自检（演示设备固定返回未通过）', '[]'),
    ('huadong-power', '三相电表（华东）', 'selfTest', '自检', '触发设备自检（演示设备固定返回未通过）', '[]')
) s(tenant_code, product_name, identifier, name, description, input_params)
join tenant t on t.code = s.tenant_code
join product p on p.tenant_id = t.id and p.name = s.product_name
on conflict (product_id, identifier) do nothing;
