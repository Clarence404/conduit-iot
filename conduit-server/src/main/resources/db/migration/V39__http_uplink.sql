-- V1.1-A HTTP 上报：HTTP 设备没有连接，超过这么久没有上报算离线。只对用 HTTP 上报的设备起作用。
alter table product add column http_offline_minutes integer not null default 10;
alter table product add constraint ck_product_http_offline check (http_offline_minutes between 1 and 1440);
