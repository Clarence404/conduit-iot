-- V20：固件包「选中即上传」（2026-12-07-conduit-ota-staged-upload-design.md 第 3 节），只含表结构。
-- 选中文件即建 STAGED 包（无版本）并写入块；保存时填版本等字段并改为 READY，不复制内容。
-- STAGED 包对列表、选包、按版本查重、删除接口都不可见；超过 conduit.ota.staging-ttl（默认 24 小时）由 OTA 清扫删除。
alter table ota_package add column state varchar(16) not null default 'READY';
alter table ota_package add constraint ck_ota_package_state check (state in ('STAGED', 'READY'));
alter table ota_package alter column version drop not null;
alter table ota_package add constraint ck_ota_package_version check (state = 'STAGED' or version is not null);
create index idx_ota_package_staged on ota_package (created_at) where state = 'STAGED';
