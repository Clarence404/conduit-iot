-- V0.5-C 计算字段：演示数据（表结构见 V37）。只在演示租户的演示产品下，用到的测点须都在物模型中，同名属性已存在即跳过。
-- 每条上报都会算出这些值：两种三相电表的总电流与电流不平衡度，光伏逆变器按 50 kW 额定功率的负载率。
with seed(tenant_code, product_key, product_name, identifier, name, unit, decimals, expression, inputs, description) as (
    values
        ('default', 'dejtincij1l0yqa4', '三相电表（演示）', 'currentTotal', '三相总电流', 'A', 1, 'Ia + Ib + Ic', array['Ia', 'Ib', 'Ic'],
         '计算字段：三相电流之和'),
        ('default', 'dejtincij1l0yqa4', '三相电表（演示）', 'currentUnbalance', '电流不平衡度', '%', 1,
         'if(avg(Ia, Ib, Ic) > 0, (max(Ia, Ib, Ic) - min(Ia, Ib, Ic)) / avg(Ia, Ib, Ic) * 100, 0)', array['Ia', 'Ib', 'Ic'],
         '计算字段：最大与最小相电流之差占平均电流的比例'),
        ('huadong-power', '9jgfofkz0juzitzu', '三相电表（华东）', 'currentTotal', '三相总电流', 'A', 1, 'Ia + Ib + Ic', array['Ia', 'Ib', 'Ic'],
         '计算字段：三相电流之和'),
        ('huadong-power', '9jgfofkz0juzitzu', '三相电表（华东）', 'currentUnbalance', '电流不平衡度', '%', 1,
         'if(avg(Ia, Ib, Ic) > 0, (max(Ia, Ib, Ic) - min(Ia, Ib, Ic)) / avg(Ia, Ib, Ic) * 100, 0)', array['Ia', 'Ib', 'Ic'],
         '计算字段：最大与最小相电流之差占平均电流的比例'),
        ('xibei-energy', 'a84uiv3uvcdrlci5', '光伏逆变器', 'loadRate', '负载率', '%', 1, 'pac / 50 * 100', array['pac'],
         '计算字段：交流功率占额定功率（50 kW）的比例')
)
insert into product_property (tenant_id, product_id, identifier, name, data_type, unit, decimals, expression, description)
select t.id, p.id, s.identifier, s.name, 'DOUBLE', s.unit, s.decimals, s.expression, s.description
from seed s
join tenant t on t.code = s.tenant_code
join product p on p.tenant_id = t.id and p.product_key = s.product_key and p.name = s.product_name
where (select count(*) from product_property pp where pp.product_id = p.id and pp.identifier = any (s.inputs)
           and pp.data_type <> 'TEXT' and pp.expression is null) = cardinality(s.inputs)
  and not exists (select 1 from product_property pp where pp.product_id = p.id and pp.identifier = s.identifier);
