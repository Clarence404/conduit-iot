-- V1.1-D 接入协议：产品上选「打算用什么」，只决定界面显示哪些设置，不拦截设备。
alter table product add column protocol varchar(16) not null default 'MQTT';
alter table product add constraint ck_product_protocol
    check (protocol in ('MQTT', 'HTTP', 'COAP', 'LWM2M', 'MODBUS', 'OPCUA'));
alter table product add constraint ck_product_gateway_protocol check (node_type <> 'GATEWAY' or protocol = 'MQTT');

update product p set protocol = 'MODBUS'
where p.node_type <> 'GATEWAY' and exists (select 1 from modbus_point m where m.product_id = p.id);
update product p set protocol = 'OPCUA'
where p.node_type <> 'GATEWAY' and exists (select 1 from opcua_point o where o.product_id = p.id);
-- 设备实际在用什么记在 Redis 里，这里看不到；改过 HTTP 离线时长的产品就是给 HTTP 设备用的
update product set protocol = 'HTTP' where protocol = 'MQTT' and node_type <> 'GATEWAY' and http_offline_minutes <> 10;
