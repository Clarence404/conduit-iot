-- V1.1-C OPC UA 采集：连接（属于网关）、点表（属于产品）、设备用哪个连接。设计见 2026-12-30-conduit-v1.1c-opcua-collector-design.md。
create table opcua_server (
    id                bigserial primary key,
    tenant_id         bigint       not null,
    gateway_device_id bigint       not null,
    name              varchar(64)  not null,
    url               varchar(512) not null,
    security          varchar(20)  not null check (security in ('NONE', 'SIGN', 'SIGN_AND_ENCRYPT')),
    -- 现场配置文件里的账号名称；密码不存在平台
    account           varchar(32),
    -- 已信任的服务器证书的 SHA-256 指纹
    fingerprint       varchar(64)  check (fingerprint ~ '^[0-9a-f]{64}$'),
    constraint uk_opcua_server_name unique (gateway_device_id, name),
    constraint uk_opcua_server_tenant unique (tenant_id, id),
    constraint ck_opcua_server_account check (account is null or security <> 'NONE'),
    constraint fk_opcua_server_gateway foreign key (tenant_id, gateway_device_id) references device (tenant_id, id) on delete cascade
);

-- 一个测点对应一行；测点从物模型删除时随之删除
create table opcua_point (
    id           bigserial primary key,
    tenant_id    bigint        not null,
    product_id   bigint        not null,
    property     varchar(64)   not null,
    node         varchar(1024) not null,
    scale        numeric,
    offset_value numeric,
    constraint uk_opcua_point unique (product_id, property),
    constraint fk_opcua_point_product foreign key (tenant_id, product_id) references product (tenant_id, id) on delete cascade,
    constraint fk_opcua_point_property foreign key (product_id, property)
        references product_property (product_id, identifier) on delete cascade
);

-- 设备改绑到别的网关后，原来的连接不再属于它的网关，读取时忽略
create table opcua_address (
    device_id        bigint primary key,
    tenant_id        bigint       not null,
    server_id        bigint       not null,
    node_key         varchar(256),
    interval_seconds integer      not null check (interval_seconds between 1 and 86400),
    constraint fk_opcua_address_device foreign key (tenant_id, device_id) references device (tenant_id, id) on delete cascade,
    constraint fk_opcua_address_server foreign key (tenant_id, server_id) references opcua_server (tenant_id, id) on delete cascade
);
create index ix_opcua_address_server on opcua_address (server_id);
