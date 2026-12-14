-- V0.4-D 网关与子设备（spec 5）：
-- 1) 产品节点类型：DIRECT（缺省，直连设备）或 GATEWAY（网关产品）；有设备后不可修改（服务层校验）。
alter table product add column node_type varchar(16) not null default 'DIRECT';
alter table product add constraint ck_product_node_type check (node_type in ('DIRECT', 'GATEWAY'));

-- 2) 子设备绑定：device.gateway_device_id 指向同租户的网关设备；网关设备被删除时子设备回到直连（只置空网关列，
--    tenant_id 不可置空，故用列清单形式，PostgreSQL 15+）。
--    「被指向的设备属于 GATEWAY 产品、网关不能绑到网关、每台网关最多 200 台子设备」在服务层锁网关行后判断。
alter table device add column gateway_device_id bigint;
alter table device
    add constraint fk_device_gateway foreign key (tenant_id, gateway_device_id)
        references device (tenant_id, id) on delete set null (gateway_device_id);
create index idx_device_gateway on device (tenant_id, gateway_device_id) where gateway_device_id is not null;
