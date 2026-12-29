-- V1.1-B Modbus 采集：点表（属于产品）与设备地址，设计见 2026-12-29-conduit-v1.1b-modbus-collector-design.md。
-- 一个测点对应一行；测点从物模型删除时随之删除
create table modbus_point (
    id           bigserial primary key,
    tenant_id    bigint       not null,
    product_id   bigint       not null,
    property     varchar(64)  not null,
    area         varchar(20)  not null check (area in ('COIL', 'DISCRETE_INPUT', 'HOLDING_REGISTER', 'INPUT_REGISTER')),
    address      integer      not null check (address between 0 and 65535),
    data_type    varchar(10)  check (data_type in ('INT16', 'UINT16', 'BIT', 'INT32', 'UINT32', 'FLOAT32', 'INT64', 'UINT64', 'FLOAT64')),
    byte_order   varchar(4)   check (byte_order in ('ABCD', 'CDAB', 'BADC', 'DCBA')),
    bit_index    smallint     check (bit_index between 0 and 15),
    scale        numeric,
    offset_value numeric,
    constraint uk_modbus_point unique (product_id, property),
    constraint fk_modbus_point_product foreign key (tenant_id, product_id) references product (tenant_id, id) on delete cascade,
    constraint fk_modbus_point_property foreign key (product_id, property)
        references product_property (product_id, identifier) on delete cascade
);

-- 采集程序去哪里读这台设备；没有的不采集
create table modbus_address (
    device_id        bigint primary key,
    tenant_id        bigint       not null,
    host             varchar(253) not null,
    port             integer      not null check (port between 1 and 65535),
    framing          varchar(12)  not null check (framing in ('TCP', 'RTU_OVER_TCP')),
    unit_id          smallint     not null check (unit_id between 0 and 255),
    interval_seconds integer      not null check (interval_seconds between 1 and 86400),
    constraint fk_modbus_address_device foreign key (tenant_id, device_id) references device (tenant_id, id) on delete cascade
);
