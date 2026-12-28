# 固件包「选中即上传」实施计划

**Spec:** `docs/superpowers/specs/2026-12-07-conduit-ota-staged-upload-design.md`

执行方式：在本会话内直接实施（改动集中在 OTA 包管理与一个对话框），最后整体复查。

## Task 1：数据与服务端
- V20 迁移：`state` 列、`version` 可空、两条 check、部分索引。`OtaSchemaIT` 增加约束断言。
- `OtaPackage.state`；`OtaPackageService`：`stage`、`discardStaging`、`create`（JSON 保存）；列表、`findForProduct`、`versions`、按版本查重、删除只看 `READY`。
- `OtaPackageController`：`POST /staging`、`DELETE /staging/{id}`、JSON `POST`（与 multipart `POST` 按 consumes 分派）。
- 测试：`OtaStagedUploadIT`（spec 第 7 节后端各项）；既有 `OtaPackageApiIT` 全部通过。

## Task 2：清理
- `OtaProperties.stagingTtl`（默认 24h）；`OtaSweepMapper.purgeStaged`；`OtaUpgradeSweeper.Result` 增加 `stagingPurged`。
- 测试：`OtaUpgradeSweeperIT` 增加过期暂存被删、未过期与 READY 不删。

## Task 3：前端
- `api/ota.ts`：`stage(productKey, file, onProgress, signal)`、`discardStaging`、`create`；类型 `FirmwareStagingView`、`FirmwareCreateRequest`。
- `FirmwareUploadDialog.vue` 按 spec 第 6 节改写；`FirmwarePackagesPanel` 不变。
- 测试：`FirmwareUploadDialog.spec.ts` 按 spec 第 7 节前端各项改写。

## Task 4：网关、文档与部署
- `conduit-ui/nginx.conf.template` location 正则加 `(/staging)?`。
- CLAUDE.md「OTA 固件升级 · 固件包」与第 4 节决定记录、`docs/guides/zh/device-integration.md` 无需改（设备协议不变）、测试报告、README 如有上传说明同步。
- 全量后端 / 前端测试，部署 129（server + web），在 Chrome 实测选文件即出现进度。
