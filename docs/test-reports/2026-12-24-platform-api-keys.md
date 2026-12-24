# 平台密钥（V0.7-A 补充）测试报告

- 日期：2026-12-24；分支 `feat/platform-api-keys`
- 设计：[spec](../superpowers/specs/2026-12-24-conduit-v0.7a-platform-api-keys-design.md)，[计划](../superpowers/plans/2026-12-24-conduit-v0.7a-platform-api-keys.md)
- 环境：前端与单元测试在 Windows 开发机（JDK 21）；集成测试在测试机的 `maven:3.9.9-eclipse-temurin-21` 容器内离线运行（Testcontainers）

## 结论

各模块测试全部有通过记录，但后端全量不是一次跑完：第一轮被系统因内存不足中断，未跑到的部分补跑通过。演示脚本全部预期满足，界面已在浏览器核对。

## 后端

| 轮次 | 代码 | 命令 | 结果 |
|---|---|---|---|
| 全量 | `fdd6312` | `mvn -B -o verify -Dmaven.test.failure.ignore=true` | common 100 + 64、transport 267 + 19、server 单测 3314 全部通过；server IT 跑到 1126 个时测试进程被系统杀掉（退出码 137，内核日志确认内存不足），其中 1 个失败；17 个 IT 类与 simulator 没跑到 |
| 补跑 | `45092fa` | `verify -pl conduit-server,conduit-simulator -am -Dtest=NoSuchTest -Dit.test=<失败的 1 类 + 未跑的 17 类 + PlatformApiKeyIT + LatestBatchEnforceIT>` | 122 / 122 通过 |
| 模拟器 | `45092fa` | `verify -pl conduit-simulator` | 158 + 10 通过 |

- 失败的 1 个是 `AuthorizationIT.everyExistingBusinessRouteHasRegisteredPermission`：springdoc 分组文档新增路由 `/api/v1/openapi.json/{group}` 未列入例外。这些路由由 `SecurityConfig` 管住、`PlatformApiKeyIT` 覆盖，已补例外（`45092fa`，只改测试）。
- 两轮合计 server IT 1222 个（国际化 A 时 1209，新增 `PlatformApiKeyIT` 13）。两轮之间主代码没有变化。
- 日志在测试机 `/opt/conduit-ci/`：`run-full-platform-keys.log`、`run-rest-platform-keys.log`、`run-sim-platform-keys.log`。

## 前端

`npx vitest run`：164 个文件、1298 个用例通过（106 秒）；`npm run build` 通过。既有的 stderr 噪声（jsdom `AggregateError`）不变，见 `docs/backlog.md`。

## 测试与审查中发现并修复

- **平台接口文档泄露给租户用户**：springdoc 分组会自动开 YAML 地址 `/api/v1/openapi.json.yaml/platform`，落到通用 GET 规则后租户用户可取。改为除登记地址外的分组地址一律拒绝，三种身份都有测试。未进入 main，也未部署过。
- 写操作日志原在请求进入业务前记录，创建人须先改密码（403）时也会记成一次写；改为结束时记录并带状态码。
- 独立审查（整个分支）：0 严重、2 重要、5 次要。重要的两条是验证证据不足，已补过滤器分派、平台限流键与上限、认证失败原因、重放接口的测试并写本报告；次要的都已处理。
- 演示脚本逐个连发时没有出现 429：租户列表一次约 0.5 秒，每秒不到上限，不是限流失效；改为同时发出后 15 次中 5 次 200、10 次 429。
- 界面：1440 宽时状态列被固定的操作列挡住；浏览器时钟略慢时新建的 7 天密钥不显示到期提示。均已修。

## 演示验收（测试机）

部署 `45092fa` 的 server 与本分支最终的 web，Flyway 到 V33，服务健康、启动日志无 ERROR。部署前备份 `pg-pre-platkey-45092fa-20261224.sql.gz`，镜像回滚标签 `rollback-pre-45092fa`。

- [x] `platform-api-demo.py` 全部预期满足：读接口 200；新建租户 403 `API_KEY_READ_ONLY`；停用、进入租户、密钥管理、租户接口 403 `API_KEY_PATH_NOT_ALLOWED`；429；调用记录；吊销后 401。
- [x] 服务日志中没有完整密钥文本；无效密钥访问 YAML 分组地址 401。
- [x] 代入租户时打开 `/platform-api-keys` 回到首页，菜单不显示；退出租户后显示。
- [x] 创建（7 / 30 / 60 / 90 天，缺省 30）、只显示一次的密钥与关闭确认、到期提示、吊销、调用记录抽屉。
- [x] 接入中心「平台接口 / 租户接口」切换，两份内容不混。
- [x] 平台密钥页与创建对话框的英文界面。

验收中建的 4 把密钥都已吊销，记录保留。

## 未执行

- 完整密钥的写接口没有在测试机上真实执行（会新建租户、扩容总线不能缩回、触发重放），只在集成测试中覆盖；其中总线扩容与发起重放只验证到业务层的参数校验。
- e2e（`-Pe2e`）与压测：本次不涉及接入链路与总线。
- 每次调用的数据库校验开销未压测（同租户密钥）。
