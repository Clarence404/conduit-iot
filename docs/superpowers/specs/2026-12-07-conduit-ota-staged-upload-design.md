# 固件包「选中即上传」设计（V0.4-C 补充）

日期：2026-12-07。所有者 2026-12-07 确认方案与暂存 24 小时清理。状态：已实施（2026-12-07），测试见 [`2026-12-04-v0.4c-ota.md`](../../test-reports/2026-12-04-v0.4c-ota.md) 第 5 节。

## 1. 背景与目标

- 现状：「上传固件」对话框选完文件什么都不发生，点「上传」才把文件连同版本等字段一次 multipart 提交。所有者实测时以为选完文件就在上传，看到界面不动，认为「卡住、没有进度条」。
- 目标：**选中文件即开始上传**，在文件那一行显示进度（已传字节 / 总字节，传完后「服务器校验中」，完成后显示大小与 SHA-256）；版本号等字段可在上传期间填写；按钮改为「保存」，只提交元数据、改一行数据库，瞬间完成。
- 非目标：断点续传、分片并发上传、对象存储（仍留到 V0.8）；固件包上限、分块存储、签名不验签等既有规则不变。

## 2. 方案

考虑过的做法：
- A（采用）：包行增加状态 `STAGED` / `READY`。选文件时建 `STAGED` 包（无版本），按块写入 `ota_package_chunk`；保存时在锁住的行上填版本等字段并改为 `READY`，不复制文件内容。
- B：另建暂存表与暂存块表，保存时把块复制进正式表。50 MiB 复制约 1 秒，保存不再是「瞬间」，且多两张表。
- C：文件暂存在 server 本地磁盘。分布式部署三台 server 不共享卷，保存请求可能落到另一台，不可用。

## 3. 数据（Flyway V20，只含表结构）

- `ota_package.state varchar(16) not null default 'READY'`，check `in ('STAGED','READY')`；已有行为 `READY`。
- `version` 改为可空，check `state = 'STAGED' or version is not null`；唯一约束 `(product_id, version)` 不变（多个 NULL 不冲突）。
- 部分索引 `ota_package (created_at) where state = 'STAGED'` 供清理。
- `STAGED` 包对一切业务查询不可见：列表、发起升级 / 批量升级选包、按版本查重、删除接口都只看 `READY`。下载按升级 id 关联包，升级只能引用 `READY` 包，不受影响。

## 4. 接口（`/api/v1/products/{productKey}/firmware`，权限同既有：写 `product.manage`）

1. `POST /staging`（multipart，只有 `file`）→ 201 `{id, fileName, size, sha256}`。
   - 产品 404 → 缺文件 400 `INVALID_REQUEST` → 超限 400 `FILE_TOO_LARGE` / 空文件 400 `EMPTY_FILE`。
   - 一个事务内插入 `STAGED` 行、按 1 MiB 流式写块、回填大小与 SHA-256。记一行 INFO（产品、大小、操作人）。
2. `DELETE /staging/{id}` → 204。只删本产品的 `STAGED` 包；不存在、已保存或属于其他产品 404 `STAGING_NOT_FOUND`。
3. `POST`（`application/json`）`{stagingId, version, sha256, sign, signAlg, description}` → 201 包视图。
   - 产品 404 → 字段 400 `INVALID_REQUEST`（缺 `stagingId` 也是）→ 版本重复 409 `PACKAGE_VERSION_EXISTS` → 事务内 `for update` 锁暂存行：不存在 / 已保存 / 已被清理 404 `STAGING_NOT_FOUND`（「文件已过期或不存在，请重新选择文件」）→ 填了 SHA-256 且不符 400 `CHECKSUM_MISMATCH`（暂存保留，可改正后再保存）→ 写版本、签名、说明、上传人，`created_at = now()`，状态 `READY`；并发同版本由唯一约束兜底 409。记一行 INFO。
4. 原有的一次性 multipart `POST`（带 `version` 与 `file`）保留，行为不变（脚本与 e2e 继续可用）。按 `Content-Type` 分派。

nginx：固件大请求的 location 改为 `^/api/v1/products/[^/]+/firmware(/staging)?$`（70m、关闭请求缓冲）。

## 5. 清理

- `conduit.ota.staging-ttl`（默认 24h，非正启动失败）。`OtaUpgradeSweeper` 每轮经 `OtaSweepMapper` 删除 `created_at` 早于 `now − staging-ttl` 的 `STAGED` 包（最多 `sweep-batch` 个，块级联删除），计入该轮 INFO。
- 与保存的并发：保存锁住行并改为 `READY` 后，清理的 `delete … where state = 'STAGED'` 重新判断条件而不删。
- 前端在换文件、取消、关闭对话框时调 `DELETE /staging/{id}`（尽力而为，失败忽略），漏删的由清理兜底。

## 6. 界面（`FirmwareUploadDialog`）

- 选文件：前端先校验 ≤ 64 MiB 与非空；通过即调 `/staging`，文件行下方显示进度条与「正在上传：已传 X / Y」；发送完毕显示不确定进度条与「服务器校验中…」；成功显示「已上传 · 大小 · SHA-256 前 12 位」；失败显示原因与「重试」。
- 上传中换文件：取消进行中的请求，删除上一份暂存，开始新上传。
- 「保存」按钮：文件未上传完成时置灰并在旁边说明「文件上传完成后才能保存」；版本为空、字段标红时同样说明原因。保存期间按钮 loading。
- 填写的 SHA-256 与上传结果不一致时，字段下方立即提示（服务端仍会校验）。
- 取消 / 关闭：中止上传、删除暂存。

## 7. 演示与测试

- 演示：既有演示包与入口不变；对产品「固件」标签选任意文件即可看到进度（`deploy/demo` 无需改动）。
- 后端集成测试：暂存上传与分块、暂存不出现在列表与升级选包、保存成功、保存时版本重复 / 校验值不符 / 暂存不存在 / 他产品暂存、删除暂存、清理过期暂存（不删 READY、不删未过期）、只读身份 403、跨租户 404。
- 前端组件测试：选中即上传与进度文案、换文件取消并删除旧暂存、未完成时保存置灰与原因、保存只提交元数据、关闭时删除暂存、上传失败重试。
