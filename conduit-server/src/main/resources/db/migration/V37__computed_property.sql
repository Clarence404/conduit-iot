-- V0.5-C 计算字段：非空即由平台按公式从同一条上报的其他测点算出，设计见 2026-12-29-conduit-v0.5c-computed-fields-notify-design.md 第 2 节。
alter table product_property add column expression varchar(500);
alter table product_property add constraint ck_product_property_expression
    check (expression is null or (data_type = 'DOUBLE' and not writable));
