# Conduit IoT 项目说明（给 Claude 与开发者）

**命名约定**
- 对外：产品名 `Conduit IoT`，仓库 `Clarence404/conduit-iot`。
- Maven：根父工程 `dev.conduit:conduit-iot`，展示名 `Conduit IoT`；子模块父引用必须一致，展示名以 `Conduit IoT ::` 开头。
- 其余技术标识沿用 `conduit`：Java 包名、子模块 artifactId、服务名、配置前缀、部署目录、数据卷。
- 旧命名 `Conduit` / `conduit-parent` 以当前 POM 为准。
- 产品定位变化时，同步检查 GitHub About 等对外简介。

**产品目标**：面向工业、能源、园区与设备运营的生产级多租户 IoT SaaS。
- 设备经 MQTT 接入，数据经消息总线进入服务端，按物模型处理后用于存储、规则、告警、控制与开放集成。
- 生产就绪状态以阶段验收与测试报告为准。本文件记录整体设计与编码约定。

**维护规则**
- 每次升级都要写 `docs/superpowers/` 下的 spec / plan，命名与索引见 [`docs/superpowers/README.md`](docs/superpowers/README.md)：设计 `specs/YYYY-MM-DD-conduit-<主题>-design.md`、计划 `plans/` 下同日期同主题（测试计划加 `-test-plan`、技术验证加 `-spike`），开头写状态行并链接测试报告，新增或状态变化时同步索引。`docs/` 与 `deploy/` 的目录说明分别见 `docs/README.md`、`deploy/README.md`；对外的接入说明放 `docs/guides/`（中英文并排），开发与运维长期查阅的说明放 `docs/reference/`。
- 决定性质的约定同步写进本文件对应章节：技术选型、模块职责、数据语义、接口、界面、部署。并在第 4 节追加一行。
- 与新决定冲突的旧描述直接改掉，不留过期内容。
- 讨论中确定的后续方向，即使暂不实施，也要当时写进 `docs/roadmap-saas.md` 或对应 spec。

**智能体交接（必须）**
- 跨智能体或跨任务未完成的工作，按 [`docs/handoffs/README.md`](docs/handoffs/README.md) 在 `docs/handoffs/` 维护同一任务的一份交接。
- **交接文件只能放在 `docs/handoffs/`**，放错的直接移入。
- 内容：已完成、未完成、验证证据、当前 Git 与部署版本、下一步、凭据的安全获取方式。不写口令、令牌、私钥。
- 接手者先核对实时状态。完成后标记「已完成」并链接报告与提交。
- 交接不替代 spec、roadmap、架构文档和测试报告。

**架构同步（必须）**
- 范围：凡影响模块职责与依赖、拓扑、数据流、协议与接口、存储、租户隔离、可靠性、部署方式的改动。
- 必须在同一变更中更新架构文档和图。至少检查：
  - `README.md` 架构说明
  - `docs/images/architecture.svg`
  - `docs/images/module-dependencies.svg`
  - 本文件第 1 节
  - 对应 spec / plan
  - 涉及可靠上报时检查 `docs/images/reliable-uplink.svg`；涉及后续路线时更新 roadmap
- 交付说明列出已更新的架构文件；无需修改时说明原因。
- 架构图只描述已实现状态，规划能力须标注。
- 图一律用支持亮暗主题的 SVG，同一架构只维护一个源文件，各处用 Markdown 引用。改图后自检文字、间距、连线与引用。

## 1. 整体设计

**新功能演示（必须）**
- 每个新功能同时交付：可操作的演示数据、入口和预期现象，不交付空页面。
- 关系数据写进版本化 Flyway 迁移或明确的 demo 初始化脚本（如 `deploy/demo/*.py`）；动态数据由模拟器或可重复脚本生成。
- 初始化必须幂等，不覆盖人工数据、密码和密钥，只在演示环境 / 演示租户启用。
- 覆盖主要场景、权限、状态与缺测边界。自测结果写入 `docs/test-reports/`；生成不了的部分要报告原因。
- 同一要求也记录在全局 `%USERPROFILE%/.codex/AGENTS.md`。

### 1.1 组件与数据流

![Conduit 当前系统架构：设备接入、同步鉴权、异步处理与存储](docs/images/architecture.svg)

**上行链路**
1. 设备经 MQTT 接入 EMQX，EMQX 同步回调 `conduit-server` 鉴权。
2. `conduit-transport` 各实例同时工作，持有身份的连接收到上报后组装为 `RawMessage`，实例内合批写入 Redis Streams：按设备分区（V0.5-A），设备 → 1024 个固定槽 → 当前布局的 S 条上行流 `conduit:stream:up:e{epoch}:{i}`，同一批按流分组、一个 pipeline 提交。
3. server 以消费组拉取全部上行流（当前 epoch 与切换中的上一 epoch），解码、校验后写入 InfluxDB 3 的 `property` 表和 Redis 最新值。
4. 规则运行时（V0.5-A，server 进程内的旁路）按 PostgreSQL 流租约独占各条流，不经消费组顺序读取同一份上行数据，按槽保存设备状态并带栅栏存档；不写时序库，不影响入库。
5. 网关（V0.4-D）在自己的 `up/sub/*` 上批量代报子设备：transport 只拆外层结构，把一条报文拆成每台子设备一条、按子设备 deviceKey 写入其所属的流（带 `gateway` 属性），整组写成功才回 PUBACK；server 与规则运行时逐条校验绑定后按子设备身份同路处理。
6. 告警处理器（V0.5-B）是规则运行时里的三个处理器（阈值持续、离线超时、按日累计），开启 / 恢复告警经副作用事务写 PostgreSQL（效果键行 → 告警 → 时间线 → 发件箱行），从不直接发邮件；server 内的发件箱发送器认领待发行、按（规则，设备）10 分钟合并后经 SMTP 发出，清理任务恢复不再适用的告警。

7. 不方便用 MQTT 的设备经 web 入口以 HTTP 上报（V1.1-A）：入口把 `/api/v1/device-data` 这一个路径转给 transport，transport 向 server 校验设备密钥（结果缓存 1 分钟）后写同一批上行流，写成功才回 200；只上报、不下发。CoAP 上报（V1.1-D，缺省关闭）同此，入口把 UDP 转给 transport。

**下行链路**（设备指令，V0.4-A1）
1. REST 接口写指令记录（PENDING），事务提交后写 Redis 下行流 `conduit:stream:down`。
2. transport 以消费组读取，经本实例已连接的身份以 QoS 1 发布到设备的 `down/service`，发送报告写回上行流。下行条目可带完整 topic `fullTopic`（V0.4-D：子设备经网关在线时为网关的 `down/sub/*`），transport 照它发布、不需要知道拓扑。
3. 设备回执 `up/reply` 与发送报告都沿上行链路回到流水线，更新指令状态。

**设备影子**（期望属性，V0.4-A2）
1. 期望值存 PostgreSQL `device_shadow`；修改后设备在线即下发，离线只保存；上线事件、设备 `get`、重发清扫也会下发。
2. 完整文档写同一下行流（条目种类 SHADOW），transport 发布到 `down/shadow` 后直接 ack，不写发送报告。
3. 设备按版本确认 / 拒绝发到 `up/shadow`，沿上行链路回到流水线，更新确认版本；同步状态由期望值与 Redis 最新值对比得出。

**在线轮换密钥**（V0.4-B）
1. 发起时设备行写入待生效密钥（只存哈希）、插入 PENDING 轮换；提交后先清身份缓存，再把用当前密钥哈希派生的密钥加密的新密钥写同一下行流（条目种类 CREDENTIAL）。
2. transport 发布到 `down/credential` 后直接 ack，不写发送报告；设备确认 `up/credential` 沿上行链路回到流水线，更新轮换状态。
3. 设备用新密钥重连时，鉴权回调锁库复核后把待生效密钥提升为当前密钥，轮换完成、旧密钥失效；未确认或未重连的由清扫记为过期。

**OTA 固件升级**（V0.4-C）
1. 固件包上传到 server，按 1 MiB 分块存 PostgreSQL；发起升级时插入 NOTIFIED 升级（数据库只存令牌哈希），提交后把带一次性令牌的升级通知写同一下行流（条目种类 OTA，条目含明文令牌）。
2. transport 发布到 `down/ota` 后直接 ack，不写发送报告；设备经 web 入口以 HTTP 调用 server 的下载接口（`Authorization: Bearer` 令牌，支持 Range 续传），server 按块流式读出。
3. 设备的进度与版本上报 `up/ota` 沿上行链路回到流水线：进度改升级状态，`inform` 的版本等于目标版本即成功；无响应或超期由清扫记为结果未知。

**存储与前端**
- Redis 还存在线状态（含接入来源 `via`）、设备身份缓存（只存密钥校验值，见「设备开通与凭据」）、总线布局 `conduit:bus:layout` 与网关 Key 集合 `conduit:gateway:keys`（V0.4-D），以及 API 密钥的每秒限流计数 `conduit:api:rl:k:{keyId}:{秒}` / `conduit:api:rl:t:{tenantId}:{秒}`（V0.7-A，2 秒过期）。
- PostgreSQL 存租户、用户、组织、产品（含节点类型 `node_type`、物模型属性、可写标记与服务）、设备（含待生效密钥、固件版本与网关绑定 `gateway_device_id`）、设备指令、设备影子、密钥轮换记录、退役设备 Key 保留表、固件包（1 MiB 分块）与升级记录、批量任务与设备执行记录、邀请、会话，规则运行时的成员、流租约、流存档与槽状态（V0.5-A），以及告警规则、告警与时间线、告警效果键、通知发件箱（V0.5-B），仪表盘（布局 jsonb，V0.6-A），告警指派人与手工关闭人、处理事件（指派 / 评论 / 重新打开）与指派邮件行（V0.6-B），报表计划、收件人与运行记录（含 gzip 压缩的 CSV，V0.6-C），API 密钥 `api_key`（只存 keyId 与 secret 的 SHA-256）与调用审计 `api_call_log`（V0.7-A），平台密钥 `platform_api_key` 与其调用记录 `platform_api_call_log`（没有租户），事件推送 `webhook` 与待发 / 推送记录 `webhook_delivery`，数据转发 `data_forward`、待发批次兼转发记录 `data_forward_batch`（压缩数据）与每小时送达条数 `data_forward_stat`（V0.7-B）。
- Vue 前端调用同一 server 的 REST 接口；外部系统经同一 web 入口以 API 密钥（`Authorization: Bearer cdk_…`）调用开放清单内的 REST 接口（V0.7-A，见「开放 API」）。邀请邮件经 `InvitationNotificationChannel`、告警邮件经 `AlarmNotificationChannel`、报表邮件（CSV 附件）经 `ReportMailChannel` 发往同一 SMTP，演示环境由 Mailpit 收取。

![Conduit 租户内组织模型与设备归属](docs/images/organization-model.svg)

| 模块 | 职责 |
|---|---|
| `conduit-common` | `MessageBus` 接口与 Redis Streams 实现（按设备分流写入、多流读取与按流确认）、槽哈希 `BusSlots`、总线布局 `BusLayout` / `BusLayoutHolder`、租约配额 `Shares`、协议无关的 `RawMessage`；下行流 `DownlinkBus`（指令 / 影子 / 凭据 / OTA / 断开五种条目，可带完整 topic `fullTopic`）与发送报告 `CommandDispatch`；设备 Key 规则 `DeviceKeyRules`（server 与 transport 共用）、网关报文死信 `recordRawDead` |
| `conduit-transport` | 协议接入层，身份池多活：所有实例同时工作，经 Redis 租约分摊 K 个 MQTT 身份（默认 16），每个身份一条内存持久会话连接，经 EMQX 只供它使用的内部监听器（1884）以共享订阅分摊投递；实例内各连接合批、按布局分流写入总线，每 2 秒刷新布局并登记已切换；拆分网关批量报文 `up/sub/*`（每台子设备一条、整组写入后 PUBACK 与回执 `down/sub/ack`，坏报文进死信 `INVALID_GATEWAY_BATCH`）；消费下行流、经已连接的身份发布设备指令（条目带 `fullTopic` 时照它发布）、影子文档、加密的新密钥（`down/credential`）与升级通知（`down/ota`），识别轮换确认 `up/credential` 与固件版本 / 升级进度 `up/ota`；经 EMQX REST API 监控本实例持有的会话；接收设备的 HTTP（`http` 包，V1.1-A）与 CoAP（`coap` 包，V1.1-D）上报；不做业务解析 |
| `conduit-server` | EMQX 鉴权回调、总线消费流水线（解码 → 物模型校验 → 时序库 / 最新值）、REST API、多租户与用户、邀请 / 会话、租户内组织与设备归属、物模型服务与设备指令（下发、状态改写、超时清扫）、设备影子（期望值、同步状态、上线补发、退避重发清扫）；批量任务（创建 / 圈选 / 控制接口与租约执行器，复用单设备指令、影子与轮换逻辑，结果跟踪）；设备批量导入、在线轮换密钥（加密下发、鉴权时提升、过期清扫）与退役；OTA 固件升级（固件包上传与分块存储、单台升级与取消、令牌鉴权的 HTTP 固件下载、进度与版本处理、超时清扫，批量升级）；网关与子设备（节点类型、绑定接口与导入、流水线与规则运行时的绑定校验、在线来源 `via`、网关掉线级联、指令与影子经网关路由）；总线布局服务（初始化、封口、删除旧流）与规则运行时（流租约、按槽状态与存档、换主与交接、自检处理器、平台接口）；规则与告警（规则接口与规则缓存、三个告警处理器、效果键恰好一次写库、告警查询与确认、清理任务、邮件发件箱发送与合并、收件人计算、用户告警邮箱）；资产工作台与仪表盘（组织树、设备与告警的范围筛选、批量调整归属、多设备最新值、范围设备统计、仪表盘增删改查与布局校验，范围判断经 `ScopeAccess`）；告警处理（指派与候选人、评论、手工关闭与重新打开、指派邮件，`AlarmWorkflowService`）与 CSV 导出（设备、告警、单设备历史，`export` 包）；报表计划（计划增删改查与启停、立即运行、定时入队、按负责人权限生成三类 CSV 报表、附件邮件发送与重试、运行文件下载，`report` 包）；开放 API（密钥创建 / 吊销 / 列表与调用记录接口、密钥认证过滤器 `ApiKeyAuthFilter` 与开放清单 `OpenApiCatalog`、Redis 每秒限流、调用审计异步写入与保留清理、按清单过滤的 OpenAPI 文档，`apikey` 包）；平台密钥（`PlatformApiCatalog` 登记表、`PlatformApiKeyAuthenticator`、管理接口与平台接口文档，同在 `apikey` 包）；事件推送（管理接口、出站地址检查、签名、发送器与上下线处理器，`webhook` 包）；数据转发（随规则运行时存档取数、待发批次、HTTP / Kafka / MQTT 发送器与管理接口，`forward` 包）；错误目录与本地化（`web` 包：`ApiException` 码 + 目录键 + 参数、`ErrorMessages` 按 `Accept-Language` 从 `i18n/messages_*.properties` 生成 `detail`、`GlobalExceptionHandler`、过滤器层共用的 `ProblemWriter`、`ConduitLocaleResolver`、逐行说明 `LocalizedMessage`，国际化 A） |
| `conduit-simulator` | 演示设备模拟器与可靠上报参考实现：自动建演示产品 / 设备，按物模型上报；收到业务回执才删待确认消息，超时重发、队列满背压；响应平台指令（按 id 去重）、设备影子（按版本应用）、在线轮换密钥（解密、确认、新密钥重连、失败回退）与 OTA 升级（连上即上报版本、HTTP 下载校验、报进度、重连上报新版本）；间歇在线设备演示离线补发；演示网关（login、每 60 秒批量代报名下电表、处理经网关的指令与影子、间歇离线演示级联）；一台变压器温控器周期越限演示阈值告警 |
| `conduit-collector` | 现场的采集程序（V1.1-B Modbus、V1.1-C OPC UA），不依赖其他模块：按平台下发的点表与地址轮询 Modbus TCP / 串口透传设备与 OPC UA 服务器，以网关身份经 MQTT 上报；没确认的数据存本地文件，断网后补传；上报读取情况、执行试读、试连与浏览。安装包与手册在 `deploy/collector/` |
| `conduit-ui` | Vue 3 + TypeScript + Element Plus + ECharts；平台页「系统管理 → 规则引擎」（布局、扩容、流与实例、设备自检）；「告警中心」「规则管理」、产品「规则」与设备「告警」标签、个人告警邮箱；产品节点类型、网关详情「子设备」标签、设备「接入方式」列与筛选；「资产」工作台、共享树形选择 `OrgTreeSelect`、设备「站点 / 资产」列与筛选，「仪表盘」列表 / 查看 / 编辑器 / 大屏（8 种组件，取数合并在 `useDashboardData`）；告警中心「指派给我」与批量指派 / 关闭、告警详情处理区与评论、菜单待处理徽标，设备列表 / 告警中心「导出 CSV」与历史「导出」弹框；「报表」列表 / 编辑对话框 / 详情（运行记录、下载、立即运行）；「开放集成 → API 密钥」（我的密钥 / 全部密钥、创建对话框与只显示一次的完整密钥、吊销、调用记录抽屉、下载 OpenAPI 文档、「接入说明」「在线文档」入口）；「开放集成 → 平台密钥」（只有平台管理员本人）；「开放集成 → 接入中心」（全部身份：快速开始、设备接入与系统接入两份文档的 markdown-it 渲染、接口文档标签以 swagger-ui 按需加载渲染开放清单文档并在线试调）；「开放集成 → 数据推送」（标签「事件推送」「数据转发」：列表、测试、推送 / 转发记录与重发）；中英文界面（vue-i18n 11.5.3，词条 `src/locales/zh-CN.ts` / `en.ts`，`src/i18n` 的 `setLocale`；顶栏与登录页语言菜单 `LanguageMenu`、个人设置语言选择，统一确认框 `confirmAction`，国际化 A） |
| `conduit-e2e` | `-Pe2e` 端到端测试：Testcontainers + 本地 jar，2 个 server、3 个 transport，18 个场景（故障、扩缩容、调大 K、指令往返、在线轮换、OTA 升级、网关批量上报、规则流换主、S 翻倍、告警跨换主恰好一次、从旧单流升级）不丢数据、指令不重复执行、规则计数守恒、告警不重不漏 |
| `deploy/` | `dev/` 开发基础服务、`standalone/` 独立部署、`split/` EMQX 与应用分机、`distributed/` 三节点分布式部署、`helm/` Kubernetes 部署、`demo/` 演示初始化脚本、`package.sh` 打包 |

### 1.2 关键设计决定

#### 租户、组织与权限

**多租户**（V0.2-C，10-22 加固；隔离方案定为不采用 RLS，见第 4 节）

*租户过滤*
- `product`、`device`、`product_property` 等业务表带 `tenant_id`，由 MyBatis-Plus 租户拦截器按令牌中的租户自动过滤。
- `tenant`、`app_user`、`telemetry_replay_job`（平台级重放任务）、`device_key_tombstone`（退役设备 Key 保留表，V0.4-B）与规则运行时的 5 张表（`rule_runtime_member`、`rule_stream_lease`、`rule_stream_checkpoint`、`rule_slot_state`、`rule_runtime_probe_effect`，V0.5-A；槽状态含多个租户的设备，只由运行时访问、不经接口暴露原始内容）、平台密钥的 `platform_api_key` / `platform_api_call_log`（只由 `apikey` 包的平台密钥代码访问）列入 `TENANT_FREE_TABLES`，不过滤；按租户查用户必须显式带 `tenant_id`。
- 关联表用 `(tenant_id, …)` 组合外键，数据库层拒绝跨租户关联。

*跨租户访问*
- 跨租户 Mapper 只能放在 `dev.conduit.server.tenant.system` 包，并标注 `@InterceptorIgnore`；其他包不得使用该注解，写全名也不行（`InterceptorIgnoreArchitectureTest`）。
- 调用必须经 `TenantContext.callAsSystem(purpose, …)`，每次进入记一行 INFO。
- 唯一例外：周期性维护任务用 `callAsSystemQuietly`，进入只记 DEBUG，确有改动时由调用方记一行 INFO。目前只有十二处使用：指令超时清扫（每 2 秒一轮，`command-sweep`）、影子重发清扫（每 10 秒一轮，`shadow-sweep`）、批量任务执行器的认领 / 续租 / 保留期清理（每 2 秒与每 10 秒，`batch-claim` / `batch-heartbeat` / `batch-retention`）、密钥轮换过期清扫（每 10 秒一轮，`credential-sweep`）、OTA 升级超时清扫（每 10 秒一轮，`ota-sweep`）、告警规则缓存的版本轮询与重载（每 5 秒，`alarm-rule-cache`）、告警发件箱认领与发送（每 2 秒，`alarm-notify`）、告警清理与保留期删除（每 60 秒，`alarm-reconcile`）、报表计划的入队 / 运行认领（生成与发送）/ 保留期清理（每 30 秒 / 每 5 秒 / 每天，`report-schedule`）、事件推送的认领与发送（每 2 秒，`webhook-dispatch`）、数据转发的筛选条件读取与认领、发送（每 5 秒 / 每 2 秒，`forward-dispatch`）、在线状态核对（每 5 分钟，`presence-reconcile`）；请求路径与一次性管理操作不得使用。单个批量任务的执行、单条报表运行的生成与发送在各自租户的上下文中进行，不进入系统模式。
- 鉴权时的待生效密钥提升走普通的 `callAsSystem("credential-promote")`（每次进入一行 INFO，每次轮换通常只一次）；批量导入预览的跨租户 Key 占用检查为 `callAsSystem("device-import-key-check")`；OTA 固件下载按升级 id 查升级与租户为 `callAsSystem("ota-download")`（属于请求路径，每次下载请求一行 INFO，不得用 quiet 变体）；网关掉线级联查子设备为 `callAsSystem("gateway-cascade")`（只在确有网关断开时，每批一行 INFO）；子设备经网关下发时身份缓存未命中回源为 `callAsSystem("downlink-route")`（每次一行 INFO）。两者都不用 quiet 变体（V0.4-D）。
- 认证 / 审计例外（V0.7-A）：API 密钥校验（按 keyId join 用户与租户）、最后使用时间更新、调用审计的批量写入与保留清理直接用 `JdbcTemplate`（显式带 `tenant_id`），不经租户拦截器、不进入系统模式、不记每次 INFO，与 `UserSessionRegistry` 的会话校验同属认证阶段的平台级读写；`callAsSystemQuietly` 使用者仍是上面十二处。密钥列表与调用记录查询在请求租户上下文中经 MyBatis（受租户过滤）。
- 一个事务只服务一个租户；已绑定租户的事务不得切换租户或进入系统模式。

*Redis / InfluxDB 访问*
- 必须先经受租户过滤的 PostgreSQL 查询拿到设备，再用查出的 `deviceKey` 读写，禁止直接用请求参数中的 `deviceKey`。
- 身份缓存 `conduit:auth:v2:{deviceKey}` 是唯一的平台级例外：缓存身份必须携带可信的 `tenantId`，后续处理只采用该值。缓存只存密钥校验值（当前与待生效），不存哈希；V0.4-B 之前的旧键 `conduit:auth:{deviceKey}` 不再读取，清缓存时一并删除。
- 网关 Key 集合 `conduit:gateway:keys`（V0.4-D）也是平台级键：只存「代理过子设备的网关」deviceKey，用于判断断开的设备是否要级联，不承载授权；级联的子设备仍由数据库按绑定查出。

*角色与账号规则*
- 角色：`PLATFORM_ADMIN`（`tenant_id` 为空，数据库约束保证）、`TENANT_ADMIN`、`TENANT_VIEWER`。
- 用户名 3～32 位，字母开头（字母、数字、`_-.`），全平台唯一。
- 密码固定为 8～64 位、含字母和数字，BCrypt 存储。不支持租户级密码策略、锁定或 MFA（已决定不实施）；**登录失败不限流**。
- 租户编码 `^[a-z][a-z0-9-]{1,31}$`，不可修改。
- 界面语言 `app_user.locale`（国际化 A，Flyway V32，可空，check `zh-CN` / `en`）：`GET /auth/me` 与签发会话的响应带 `locale`；`PUT /api/v1/me` 只在请求体带该字段时修改（显式 null 清除，其他值 400 `INVALID_REQUEST`、`path = locale`），代入期间改的是平台管理员本人。供界面恢复语言，后台邮件与报表也按它选语言；请求的语言只看 `Accept-Language`（见「国际化」）。

*平台管理员与租户保护*
- 启动时若没有平台管理员，按 `CONDUIT_PLATFORM_ADMIN_USERNAME`（默认 `sysadmin`）/ `_PASSWORD` 创建；密码为空只记 WARN。
- 多个 server 同时首次启动时，默认租户、租户管理员、平台管理员的插入撞上唯一约束（`DuplicateKeyException`）改为重新读取并记一行 INFO，不再启动失败（2026-12-03）。
- 默认租户 `default` 不能停用或删除。删除租户要求先没有产品和设备，用户随之删除。
- 不能删除、禁用自己或修改自己的角色；本租户最后一个启用的管理员受保护（在租户行锁内检查）。
- 停用租户时，**事务提交后**清该租户设备的身份缓存并断开它们（提交前清，设备此刻重连会按旧状态回填）；之后 MQTT 鉴权拒绝该租户设备，还没断开的上报进死信 `TENANT_DISABLED`。

**会话与令牌**（V0.2-C + V0.3-B3）

*令牌*
- JWT access 15 分钟；refresh 7 天，放 HttpOnly Cookie。
- 声明：`sub`、`tid`（平台管理员没有）、`role`、`typ`、`sid`、`av`；代入租户时加 `imp`，需改密码时加 `mcp`。

*每次请求的校验*
- 以 PostgreSQL 的 `user_session` 与 `app_user.authz_version` 校验：禁用、改权、登出、撤销会话在下一请求即失效。
- refresh 在同一会话内按哈希比较并轮换；生产环境拒绝旧版无 `sid` 的令牌。
- `Authorization: Bearer cdk_…` 是 API 密钥（V0.7-A）：`JwtAuthFilter` 一律跳过、不当 JWT 解析，由排在它之前的 `ApiKeyAuthFilter` 处理，见「开放 API」。
- 未认证 401 problem 带 `code` = `UNAUTHENTICATED`，Security 层拒绝与权限网关 403 带 `FORBIDDEN`、网关 404 带 `NOT_FOUND`（V0.7-A 终审，见「开放 API」错误码）；`detail` 按请求语言取错误目录（国际化 A，经 `ProblemWriter`）。

*强制改密码*
- 适用：新用户、首个管理员、被重置密码。
- 此时除 `GET /auth/me`、`PUT /me/password` 与登录、刷新、登出外，一律返回 403 `PASSWORD_CHANGE_REQUIRED`。

*代入租户*
- 平台管理员经 `POST /platform/tenants/{code}/enter` 进入租户（停用租户返回 409），经 `POST /auth/exit-tenant` 退出；两者各记一行 INFO。
- 代入期间每个写请求由 `ImpersonationLogFilter` 记一行 INFO，不记请求体；代入期间不能改密码。
- 续期时若目标租户已停用或删除，退回平台管理员自己的令牌。

**邀请**（V0.3-B3）
- 只存一次性 token 的 SHA-256；48 小时过期，可撤销，只能接受一次。
- 经 `InvitationNotificationChannel` 发送（首个实现为 SMTP）；邮件发送失败则回滚，未配置通道则拒绝创建。
- **只支持租户级管理员 / 只读两种角色，这是最终形态**。需要细粒度范围的成员，接受邀请后由管理员到用户页配置。
- 演示数据：`deploy/demo/identity-demo.py`；详见 `docs/reference/identity-governance.md`。

**组织模型**（V0.3-B1，Flyway V6 / V7）
- `tenant` 是合同、计费、资源与安全边界。
- `customer` 是租户内的业务归类，不是子租户。
- `project` 是主要授权范围，可选关联客户；`site` 必属一个项目；`asset` 必属一个站点，最多 8 层嵌套。
- 产品是租户级共享模板。设备必须属于一个站点，可选关联同站点的资产；组合外键拒绝跨租户、跨站点关联。
- V6 为每个租户建不可删除的默认项目与默认站点；新建租户在同一事务中创建两者。
- V7 只为 4 个演示租户创建 `demo-*` 组织，并把演示设备分到主设备组；不覆盖已有组织或人工归属。
- Redis 键与 InfluxDB 标签不含组织维度。

**项目 / 站点授权**（V0.3-B2，详见 `docs/reference/authorization.md`）
- 权限模型：5 个预置角色、自定义角色、租户 / 项目 / 站点三级绑定。
- 执行链：`PermissionGateFilter → AuthorizationService → 租户 / 范围 / 分页拦截器`。列表、计数、详情与写入都先在 SQL 中限制范围；访问 Redis / InfluxDB 前必须查到已授权设备。
- 业务请求每次回源 PostgreSQL，撤权下一请求即生效。
- 兼容旧账号：未接管的账号沿用旧 role；保存绑定后设 `authz_managed=true`，空绑定不回落到旧角色；最早启用的未接管管理员视为兼容 OWNER。
- 约束：至少保留一名启用的 OWNER（授权替换在租户行锁内执行）；`tenant.manage` 只属于内置 OWNER；自定义角色有绑定时不能删除，停用立即生效。
- 项目管理员只能委派本项目的权限。
- 模式 `CONDUIT_AUTHORIZATION_MODE`：`shadow`（默认，只观察，按旧 `SecurityConfig` 路径矩阵放行）、`enforce`、`read-only`。持久化审计待 B4。

![项目与站点授权链路](docs/images/authorization-flow.svg)

#### 遥测语义与查询

**缺测与零值（全局强制，详见 `docs/reference/telemetry-value-semantics.md`）**
- null 或测点缺省表示该时刻没有上报；0、false、枚举 0 都是有效值。
- 禁止缺测补零：无样本的聚合桶为 null，曲线在缺口处断线，不前值填充、不插值。
- 查询失败另报错误，不返回全零。最新值保留最后一个有效样本的时间戳。

**物模型与解码**
- 属性类型：DOUBLE / INT / BOOL / TEXT / ENUM。逐测点校验，不合格测点剔除并记 `FIELD_REJECTED`。
- 没有物模型的产品：数值一律按浮点处理。
- **计算字段**（V0.5-C，2026-12-29，`2026-12-29-conduit-v0.5c-computed-fields-notify-design.md`）：属性带 `expression` 即由平台计算（V37，类型固定 DOUBLE、不可写）。在 `FieldValidator` 校验后计算并入同一条数据，入库、规则运行时与重放同一段代码，**不得在别处另算**。
  - 只用同一条上报的测点；缺一个、除以 0、非有限、超出上下限都没有结果，不补旧值、不当 0。设备自己报的同名值剔除（`COMPUTED`）。
  - 公式由 `Formula` 解析（四则、括号、比较、`abs min max avg sqrt round if`），没有循环，最长 500 字符、嵌套 50 层；不引入脚本引擎。每产品 20 个，不能引用计算字段与文本测点。
  - 来源建好后不能改（409 `PROPERTY_SOURCE_IMMUTABLE`），被引用的属性不能删（409 `PROPERTY_IN_FORMULA`）；`PUT` 与导入省略 `expression` 保持原值。改公式不重算历史，遥测重放按当前公式算。
  - 试算 `POST /products/{pk}/formula-preview`；模拟器必须跳过计算字段。
- 物模型缓存 60 秒，编辑后在事务提交后失效。
- 解码器 SPI `PayloadDecoder`（`standard-json`、`flat-json`），按产品选择，名称重复则启动失败。

**时序库**
- InfluxDB 3 Core 3.12.0，自写 HTTP 客户端（`/api/v3/write_lp`、`/api/v3/query_sql`）。
- 所有产品共用表 `property`，tag 为 `tenant_id` / `product_key` / `device_key`，每个测点一列，保留 30 天。
- 同名测点在全表必须同一类型。

**历史查询** `GET /api/v1/devices/{deviceKey}/history`（V0.2-B）

*参数与降采样*
- 单设备 1～8 个测点，跨度 1 分钟～30 天，默认最近 1 小时。
- 每个测点 ≤ 1000 点时返回原始点；否则从固定档位（1s～12h）中选使桶数 ≤ 1000 的最小桶，用 `date_bin`（原点 1970）聚合。数值取 avg / min / max，布尔与枚举取桶内最后值。
- 先聚合并顺带数条数，超过 1000 点直接用，否则再取原始点；**不要改回先单独数一遍**：长范围的耗时都在逐个打开小文件，多查一遍就多一倍（2026-12-28 实测，`docs/test-reports/2026-12-28-history-query-speed.md`）。
- 自动刷新：一天以内 30 秒，更长 5 分钟（`refreshIntervalMs`，历史页与仪表盘曲线共用）。

*小时汇总*（2026-12-28，`2026-12-28-conduit-history-rollup-design.md`；包 `dev.conduit.server.rollup`）
- 超过约 3.5 天的曲线、整小时的导出、周报月报读汇总表 `property_hourly`，其余（今天、没算的、有补传的、两头不满一小时的）现查，由 `HourlyHistory` 拼起来。两边用同一段聚合表达式（`RollupSql.cells`），改一处就要一起改，`RollupIT` 逐点对比。
- **一天的 24 条记在当天开头的 24 秒里**，这样一天一个文件；真正的小时由 `RollupTime` 换算，直接看表时别被时刻误导。日界固定 UTC+8，不能改。
- 不变式：先写时序库 → 再登记补传（`LateData`）→ 再确认消息；当天汇总全部写完才写标记 `property_hourly_day`。标记与汇总都在时序库，恢复备份时才能一起回去。
- **新增写 `property` 表的代码必须经 `TelemetryIngestor.write`**，绕过它补传就不会登记，曲线会一直缺那些数据。
- **InfluxDB 3 Core 不把刚写入、还没落盘的数据与已落盘的去重**（实测）：任何会重写同一行的表，读取时都要能分辨新旧；汇总用 `calc`（计算时刻）取最新，补传重算先按时刻合并。
- 跨很多设备的查询在数据密集时会超出时序库的查询内存、返回到一半断开，要能切小重试（`RollupWorker.collect`）。
- 桶档位没有 15 与 30 分钟（所有者同意 7 天曲线每小时一个点）。
- 重建全部汇总：Redis 键 `conduit:rollup:rebuild-before` 写当前毫秒数。

*安全与错误码*
- SQL 参数化；列名只用 `InfluxSchema` 确认存在的标识符。
- InfluxDB 不可达或返回 5xx → 503；其他查询错误 → 500，不暴露 SQL。
- 扫描文件数超限（报文同时含 `parquet files` 与 `file limit`）→ 400 + `HISTORY_SCAN_LIMIT`。

*可查询跨度*
- 由 `INFLUXDB3_QUERY_FILE_LIMIT` 决定：Core 默认 432，本项目设 5000。
- 原因：`--gen1-duration` 只接受 1m / 5m / 10m，默认 10m 已是最大，固定每天 144 个文件；Core 不做 compaction，标签过滤也不减少文件数。
- 30 天需要 4320 个文件，故取 5000；30 天为外推，未实测。更长跨度靠分段查询，留到 V0.3-E。
- InfluxDB 容器设 `mem_limit`；启动前自动把 0 字节的 WAL 文件移到 `empty-wal/`，否则断电后会无限重启、入库停住。断电会丢最后几秒未落盘的数据，用「数据重放」补回。

*前端*
- 查询失败时保留旧曲线，并常驻提示旧曲线的真实时间范围，不弹 toast；首次加载失败显示可重试的空状态。
- ECharts 6.1.0 经 `echarts/core` 按需引入；每测点一张联动小图，框选缩放后重新查询。

**遥测重放**（V0.2-R3，平台管理员；2026-12-03 任务改存 PostgreSQL）
- 接口：`POST` / `GET` / `DELETE` `/api/v1/platform/telemetry/replay`，用于 InfluxDB 丢数后从 Redis 上行流（全部流）恢复。**任意 server 实例都能提交、查询、取消**。
- 参数 `{from, to}`：毫秒、左闭右开，跨度不超过 6 小时，否则 400。
- 任务存表 `telemetry_replay_job`（Flyway V13，平台级、无 `tenant_id`，列入 `TENANT_FREE_TABLES`）：部分唯一索引保证同时只有一个 RUNNING，再次提交返回 409；查询返回最近一次任务；取消只置 `cancel_requested`，状态仍为 RUNNING，执行者在批间读到后改为 CANCELLED，没有存活执行者时由下一个认领者直接结束为 CANCELLED。
- 执行（`ReplayRunner`，守护线程 + SmartLifecycle）：每个实例每 2 秒（`conduit.replay.poll`）尝试以带条件的 UPDATE 认领「RUNNING 且租约为空或已过期」的任务，租约 30 秒（`lease`），由独立心跳每 10 秒（`heartbeat`）续期，与批处理解耦（一批内退避最长约 90 秒，期间租约不能过期）。每批成功后写回四个计数与各流断点 `cursors`（jsonb，流键 → 断点 id；V21 之前的任务只有 `cursor_id`，视为旧单流的断点），续跑从断点之后继续。续期失败或失去租约立即中止且不收尾；停止实例不收尾，租约过期后由其他实例续跑。参数非正或心跳 ≥ 租约时启动失败；各实例按本机时钟比较租约，三台须时钟同步。
- 批量：对窗口覆盖到的每个 epoch 的每条流分别按条目 id 区间 `XRANGE`，每批 500 条，批间检查取消；已删除的旧流读不到，与超过 `MAXLEN` 同一性质；可恢复错误最多重试 8 次（约 90 秒）。
- **不更新在线状态，不写死信**；写入幂等，可与正常消费并行，重复处理一段不产生重复数据。
- 条目 id 取 Redis 服务端时钟，运维选窗口时两端各多留约 1 分钟。可回溯范围约为全部上行流合计 `MAXLEN` 100 万条（每条流约 `MAXLEN ÷ S`，设备分布不均时个别流更短）。
- 实现：共用 `TelemetryIngestor`（来源 `LIVE` / `REPLAY`，指标带 `source` 标签）与 `Backoff`；`MessageBus.range` 只读，不进消费组。认领、完成、失败各记一行 INFO。
- 前端入口：「系统管理 → 数据重放」。

#### 消息链路与可靠性

**消息总线**：经 `MessageBus` 接口，当前实现为 Redis Streams（消费组、`XPENDING` 认领、死信流 `conduit:stream:dead`）。将来换 RabbitMQ / Kafka 时只换实现。

*按设备分区*（V0.5-A，2026-12-10，`2026-12-10-conduit-v0.5a-device-partitioning-design.md`）
- 三层映射：`slot = murmur3_x86_32(deviceKey UTF-8, seed 0)` 按无符号数 `mod 1024`（槽数写死为常量，不做配置，Java 与 `docs/script/bus/bus_slot.py` 共用测试向量）→ `stream = slot mod S`（S 为 2 的幂，1～1024）→ 规则运行时实例。没有 deviceKey 的条目写流 0。
- 布局：Redis hash `conduit:bus:layout`（`epoch`、`streams`，切换中另有 `prevEpoch` / `prevStreams` / `switchedAt`）；流键 `conduit:stream:up:e{epoch}:{i}`；旧单流 `conduit:stream:up` 视为 epoch 0、S = 1。每条流 `MAXLEN ~ ceil(max-len / S)`，总保留量不变。
- 初始化：首个 server 在键不存在时原子写入 `epoch=1, S=conduit.bus.initial-streams`（16）；旧单流存在或 `conduit:transport:members` 非空时同时写 `prevEpoch=0`（升级），否则视为全新安装。没有布局时 server 流水线与遥测重放只等待（避免 MKSTREAM 建出旧单流误判为升级；重放不认领，否则只读旧单流就记为成功），transport 确认布局键不存在时写旧单流并每分钟一条 WARN。
- 写入：`BusLayoutHolder` 每次调用取一次布局，批量发布与单条发布（发送报告）共用；transport 每 2 秒（分配器同一轮，**先读布局再分配**）读布局，读到新 epoch 时先切换、等按旧布局开始的调用全部返回，再把 instanceId 写入 `conduit:bus:layout:switched:{epoch}`（Lua 原子 SADD + 续满 TTL 7 天；布局带 `prevEpoch` 期间每轮续报，切换窗口再长也不过期）。
- transport 区分「从未读成功」与「确认没有布局」：第一次读布局成功之前不心跳、不抢身份，发布直接失败（不回 PUBACK，EMQX 重投）；只有确认没有布局才写旧单流。原因：升级清掉旧单流之后，没读到布局就接手 EMQX 会话积压的实例会把消息写进没人读的旧单流并 PUBACK，静默丢失。**旧单流封口后不得再启动 V0.5-A 之前的 transport 镜像**。`conduit.bus.stream-key` 不支持自定义（epoch 0 固定为 `conduit:stream:up`）：transport 与启用布局服务的 server 启动时校验，只留给不启用布局的测试做隔离。epoch 只增不退，读到更旧的记 WARN 并忽略；读失败沿用上次的布局。失败重试按重试时刻的布局写。
- 封口（`BusLayoutService`，server，每 2 秒）：全部存活 transport 都已登记切换且距 `switchedAt` 超过 `seal-grace`（30 秒）→ 写 `conduit:bus:layout:sealed:{prevEpoch}`。封口后仍写入旧流的迟到条目入库照常，规则运行时跳过并计 `late_epoch`。
- 删除旧流：封口、入库消费组无待确认与未读、满 `prev-retention`（24 小时），且（prevEpoch ≥ 1、有存活运行时成员时）旧流全部已交接 → **先清 `prevEpoch` / `prevStreams`，再删旧流**，之后约 10 秒内补删按过期布局重建出来的空旧流（仍可能残留一个空键，无害）。
- 扩容 `POST /api/v1/platform/bus/layout {"streams": 2S}`（平台管理员）：400 `INVALID_STREAM_COUNT`（不是当前 S 的 2 倍或 > 1024）、409 `LAYOUT_SWITCH_IN_PROGRESS`（有 prevEpoch）、409 `LAYOUT_NOT_READY`（还没有布局）、409 `RUNTIME_NOT_READY`（有存活运行时成员时任一当前流无持有者、存档缺失或超过 60 秒未更新（数据库时间）、或积压比例 > 10 %；全部实例关了运行时则不检查）。不支持缩小 S。
- 配置 `conduit.bus.*`：`initial-streams` 16、`max-len` 1000000（总量）、`seal-grace` 30s、`prev-retention` 24h；`conduit.bus.layout.*`（server）：`enabled` true（关闭只用于测试与模拟旧版）、`interval` 2s、`lag-interval` 10s（入库积压仪表 `conduit.pipeline.lag{stream}`）。
- 升级顺序：**先 server，后 transport**；新旧 transport 可混跑（写不同的流）。回滚：停 transport → 等全部上行流 `pending`、`lag` 为 0（`lag` 为 nil 不算排空）→ 回滚 server → 回滚 transport → 删除全部 `conduit:bus:layout*`；再次升级前清空 V21 运行时表与残留新流（见部署包 `UPGRADING.md`）。规则运行时开关经部署包 `.env` 的 `CONDUIT_RULES_RUNTIME_ENABLED` 传入。

*复制确认 `conduit.bus.replica-acks`*（2026-12-03，默认 0 = 不等待，独立与拆分部署不变；分布式部署设 1）
- 大于 0 时，批量写入在同一 pipeline 末尾追加 `WAIT <n> <超时>`（`replica-ack-timeout`，默认 1 秒）；单条发布（含下行流 `conduit:stream:down`）也经 pipeline 专用连接发 XADD + WAIT，不占共享连接。
- 确认数不足、WAIT 应答缺失或出错：整批按写失败返回，transport 不回 PUBACK、退避重试。原因：Redis 复制异步，主库收下未传给从库即宕机时，已 PUBACK 的消息会随切换静默消失。
- **已知语义**：确认不足时消息其实已写入主库，重试会再次 XADD，从库掉线期间流内可能出现重复条目；下游按设备 + ts 幂等覆盖，符合至少一次。死信、身份缓存、在线状态、最新值、身份租约不等待复制。
- **但 `min-replicas-to-write 1` 拒绝的是一切写命令**：没有可用从库时（挂一台后剩下的从库正在全量同步等），上述写入全部报 `NOREPLICAS`，transport 续期失败即停掉身份，全平台入库停止。分布式部署因此设 `repl-backlog-size` 512mb、`client-output-buffer-limit replica 1gb 512mb 120`（`.env` 可调，估算方法见 `redis.conf.tpl`），让短暂断开走增量同步、全量同步不被打断；演练实测拒写窗口。

*Redis 死连接检测 `conduit.redis.dead-peer-timeout`*（2026-12-03，conduit-common，默认不启用 = 行为不变；分布式部署设 10s）
- 启用后每条 Lettuce 连接管道最前端加 `DeadPeerHandler`：自上次收到字节后首次写出起，超过该时长仍未收到任何字节即关闭连接，由 Lettuce 自动重连；哨兵模式下重连会重新向哨兵查主库。另开 TCP keepalive（空闲 timeout/2、间隔 timeout/6、3 次）。
- 原因：整机断电时对端发不出 RST，在途请求会挂约 15 分钟。不用 epoll 的 `TCP_USER_TIMEOUT`：classpath 上有 netty epoll 就会改变所有部署的默认传输。
- 取值必须明显大于最长阻塞读（`XREADGROUP BLOCK` 1 秒、WAIT 超时 1 秒）。

**投递语义：至少一次**

*服务端*
- 下游写入成功后才 ack。
- 可恢复错误（沿异常 cause 链判断）原地退避重试 1s→30s，不消耗投递次数。
- 意外错误：该条进死信 `PROCESSING_ERROR`。超过 5 次投递：进死信 `MAX_DELIVERY_EXCEEDED`。
- 死信一律先写记录再 ack。

*接入侧*
- EMQX 用**内存持久会话**；磁盘持久会话已关闭，积压下会静默楔死。
- transport 写入总线成功后才回 PUBACK。
- transport 离线期间，消息排在会话 mqueue 中，重连后补发。
- 默认 `EMQX_MAX_MQUEUE_LEN` 50000：mqueue 与连接堆上限（256MB，实际按 1.5 倍触发）共享内存，**调大前必须确认 `heap_size` 余量，不得上调堆上限**。2026-11-12/13 实测：过载时 10 万条放不下，连接先被堆超限强杀；5 万条零强杀。全部部署包默认已为 5 万。
- 队列溢出会丢弃并计入 `dropped_msgs`；EMQX 重启会丢未投递的消息。
- 集中补传洪峰（2.5 万台断网 5 分钟后同时恢复）会让 transport 订阅连接因信箱溢出被 `force_shutdown` 强杀，内存会话随之销毁，排队与在途消息静默丢失；4 条全被杀时还会按 `no_subscribers` 丢弃。带 `id` 的设备收不到回执会重发，不带 `id` 的会静默丢数（2026-11-16 实测）。已由 transport 内部监听器与 zone 处理，见「transport 身份池多活」。

**端到端可靠上报**（V0.2-R2）

*启用条件*
- 上报顶层带 1～128 字符的字符串 `id` 即启用；此时 `ts` 必填，重发时保持不变。

*回执*
- transport `XADD` 成功后，向 `conduit/{productKey}/{deviceKey}/down/ack` 发 QoS 0 `{"id","ts":receivedAt}`。
- 含义是「平台已持久接收」，不是「已入库」。
- 回执失败不影响 PUBACK；设备收不到回执就原样重发。真实设备必须把待确认队列持久化。

*幂等与旧设备*
- 幂等依靠同设备同 `ts` 覆盖，尚无按 `id` 去重。
- 不带 `id` 的设备只有逐跳 QoS 1 保证，EMQX 重启或队列溢出时会丢。

**transport 身份池多活**（2026-11-19，`2026-11-17-conduit-transport-multi-active-design.md`；共享订阅 10-29，内部监听器 11-16）

*身份池*
- 所有 transport 实例同时工作，共享 K 个 MQTT 身份（默认 16，2026-12-02 起；此前为 64）。一个身份就是一个固定 clientId 的连接与内存持久会话，也是共享订阅组的一个成员，不承载数据。
- K 由 `TRANSPORT_POOL_SIZE` 设定（兼容旧变量 `TRANSPORT_MQTT_CONNECTIONS`），同时决定 `conduit.transport.mqtt.connections` 与 `conduit.transport.allocation.initial-pool-size`，两者不等则启动失败。首个实例把 K 写入 Redis `conduit:transport:pool-size`，此后以 Redis 为准。
- 为什么身份要固定：共享订阅成员离线时，落给它的消息排进它的会话，不改派。实例宕机后必须由别的实例用同一 clientId 接管会话，否则这一份消息会卡在 EMQX 直到会话过期。

*分配*（`allocation` 包，`IdentityAllocator`）
- Redis 键：`conduit:transport:id:{i}` 为身份租约，值为 instanceId，TTL 15s，每次检查（2s）都续期全部持有的身份，另有每 5s 一次的单独续期；`conduit:transport:members` 为存活实例（zset，分值取 Redis `TIME` 毫秒，15s 无心跳即视为下线）。抢占、续期、释放都由 Lua 比对 instanceId。旧选主键 `conduit:transport:leader` 只检查是否存在，从不写入。
- 每 2s 检查一次：写心跳，读成员列表（字典序）与 K；本实例配额 = `⌊K/N⌋ + (p < K mod N ? 1 : 0)`，p 为本实例位置，配额合计恰为 K，各实例相差不超过 1；续期全部持有的身份；不足配额时按 rendezvous hash 偏好序抢占；超出配额且成员列表连续 10s 不变时，每次让出一个（停适配器 → 断开 → 释放租约）。
- 续期失败（被他人占有、已过期或 Redis 出错）立即停止该身份的适配器：宁可短暂没人接，也不让两个实例同时连同一个 clientId。一轮中出现 Redis 异常时，其余身份一并停掉。
- 适配器启停在单线程执行器上进行，每个启动任务只尝试一次；失败按身份记下次尝试时刻（1s 起翻倍、最多 10s），由之后的检查重新提交，同一身份最多一个排队任务，丢失身份后不再重试。原因：在执行器线程上循环重试时，一个始终起不来的身份会占住唯一的线程，本实例其他身份都无法启动。
- 实例宕机：租约与心跳在 15s 内过期，其他实例下一轮接手，期间消息排在 EMQX 会话队列。正常停止时释放全部租约并离开成员集合（`stop_grace_period: 20s`）。
- 不用 HiveMQ 自动重连：断线的身份由分配器续期确认仍持有后再重连；SUBACK 含错误码视为失败。Redis 命令超时 2s。
- **新旧版本不能混跑**：旧版靠选主锁持有全部身份，与新版同时运行会互相踢掉连接。升级时先停全部旧实例。新版检测到旧选主键 `conduit:transport:leader` 时不会抢身份（已持有的照常续期，每分钟记一次 ERROR），直到旧实例全部停止且该键过期。

*调大 K*
- 执行 `redis-cli SET conduit:transport:pool-size <新 K>`，只能调大。各实例下一轮（≤ 2s）读到并抢占新身份；新身份按 zone `transport` 的参数建会话，自动加入共享组。调大前先按「新 K × 单连接队列」核对 EMQX 主机内存。
- 不支持缩小 K：读到更小的值记 WARN 并忽略。多出的会话要先排空才能移除，留到后续。
- Redis 中的值不是正整数（非数字、0、负数）时记 ERROR（同一个值一次）并保持当前 K（尚无 K 时用初始值），续期与抢占照常，不当作 Redis 不可达。
- 存活实例数超过 K × 0.5 时记 WARN（每 10 分钟最多一次），提示调大 K。

*连接与会话*
- 每个身份 `cleanStart=false`，会话保留 86400 秒，订阅选项 `retainHandling=DO_NOT_SEND`。
- **连 EMQX 的内部监听器 `tcp:internal`（容器内 1884，zone `transport`）**，设备连 `tcp:default`（1883）。该 zone 只放宽信箱（20 万）与单连接会话队列（6 万，16 个身份合计约 96 万条缓冲），堆上限与在途窗口沿用全局值。调大 K 时按 K × 单连接队列重估总缓冲。原因：断网补传洪峰把订阅连接信箱冲过 1 万被强杀、内存会话丢失（2026-11-16 实测）。
- 内部监听器有自己的鉴权链，回调带 `X-Conduit-Listener: internal`，server 只放行 transport，设备一律拒绝（`device_on_internal_listener`）。
- K 大于 1 时订阅共享订阅 `$share/conduit-transport/conduit/+/+/up/#`。原因：EMQX 每条连接是一个单核封顶的 Erlang 进程，单连接时全平台上行挤过同一进程，信箱持续增长直至 `mailbox_overflow` 被杀（recon 实测）。
- **升级注意**：会话参数在创建时固定，接管旧会话不会换成新 zone 的队列上限。升级后对旧 clientId 执行一次 `emqx ctl clients kick`（丢弃旧会话，空闲时做），步骤见 `deploy/split/UPGRADING.md`。

*clientId*
- 身份 0 为 `conduit-transport`，身份 i 为 `conduit-transport-i`。
- **必须保留 `conduit-` 前缀**，transport 超级用户鉴权依赖它。

*身份 0 的职责*
- 持有身份 0 的实例订阅上下线事件 `$SYS/...`，并在从单连接升级时**退订旧的非共享过滤器** `conduit/+/+/up/#`。
- 退订时 EMQX 回 `NO_SUBSCRIPTIONS_EXISTED` 视为成功；其他原因码视为启动失败，由分配器重试。

*分发与回退*
- 分发策略 `mqtt.shared_subscription_strategy = round_robin`，负载最均匀。下游不依赖顺序：最新值按测点比较 ts，InfluxDB 按（序列, ts）幂等，在线状态有 `since` 守护。**键在 `mqtt` 下**，写成 `broker` 下会被静默忽略。
- K = 1 即回退开关：只有一个身份、普通订阅、不退订，由字典序最小的存活实例持有（id 更小的实例后加入时，成员稳定 10s 后交接一次）。此时忽略 Redis 中的其他值，也不支持从 1 调大。
- **从 K = 1 改回多身份前，先删除 Redis 的 `conduit:transport:pool-size`**：K = 1 的实例会把它初始化为 1，而 K 只增不减。
- **回退到 K = 1 或旧版不能只改配置重启**：身份 1～K−1 的会话是共享组的持久成员（保留 24 小时），离线后 EMQX 不改派，消息继续排进它们的队列。K = 1 时它们各排满 6 万条后丢弃（K = 16 时 15 个会话约占 EMQX 1.7～4.9 GB）；回退到旧版（8 个身份）时身份 8～15 分走 8/16 的上行、不入库。步骤：停全部新版 transport → 重建 EMQX，或对目标 K 以上的每个身份 `emqx ctl clients kick`（排队消息随之丢弃，流量低时做）→ 删除 `conduit:transport:pool-size` → 启动 K = 1 或旧版。详见两个部署包的 `UPGRADING.md`「回退：K = 1 或旧版」。
- 改 zone `transport` 的队列长度只对新建的会话生效，已有会话要 kick 或重建 EMQX 后才换成新值。

*日志、健康检查与指标*
- 日志：首次失败 WARN，后续重试 DEBUG；抢到、让出身份与成员变化 INFO，丢失身份 WARN。
- 健康组件 `allocation`，明细 `instanceId` / `held` / `members` / `poolSize` / `connected`。UP 的条件：分配器在运行，持有的身份全部已连接且订阅获批（未持有任何身份也算），会话监控没有判定「投递停滞」。持有的身份重连期间为 DOWN。
- 指标：仪表 `conduit.transport.identities.held`、`conduit.transport.pool.size`、`conduit.transport.members`；计数 `conduit.transport.identities.moved{reason=acquire|release|lost}`、`conduit.transport.batcher.failures`（合批提交器的意外错误）。

*已知限制*
- Broker 自身崩溃仍可能丢失已确认消息，见 `docs/test-reports/2026-10-19-durability-validation.md`。
- 缩小 K、缩小 S 尚未实施，见 `docs/roadmap-saas.md` 第 2 节。

**transport 微批与会话监控**（10-28；实例内合批 11-19）

*实例内合批*
- 本实例全部连接收到的消息进入同一个 `SharedBatcher`，按 `batch-size` / `batch-delay` 合成一批 `XADD`；写成功后再回到各自的连接回 PUBACK、发业务回执。会话已停的条目不写、不回执，留在 EMQX 会话里由接手者重新收到。
- 网关批量报文（V0.4-D）拆出的子消息作为一个原子组进入同一批，组内全部写成功才回 PUBACK（与批次回执）；组可让本批略超 `batch-size`，重试只重提失败条目，会话停止时整组放弃。拆分失败写死信 `INVALID_GATEWAY_BATCH` 后 PUBACK。见「网关与子设备」。
- 原因：K 变大后流量分散到更多连接，各连接自己攒的批会变小，写 Redis 的次数随之增加。
- 合批不改变各连接的在途上限：每条连接的未确认消息仍受它自己的 `max_inflight` 窗口限制。队列正常不超过「连接数 × 窗口」；写入失败重试期间，已停会话的条目要到下一轮写入前才剔除，接手的新连接又带来一个窗口，可暂时达到约两倍。
- 合批线程捕获 `Throwable`：意外错误（含 `Error`）只放弃当前批、不 ACK（这些条目占着 inflight 槽位，直到该连接重连时由 EMQX 重投），循环继续，计入 `conduit.transport.batcher.failures`。原因：只捕获 `RuntimeException` 时，一个 `Error` 就会杀死唯一的合批线程，本实例所有连接都不再 ACK，而健康检查直到投递停滞才变 DOWN。OOM 由 JVM 参数 `-XX:+ExitOnOutOfMemoryError` 直接退出、由 compose 重启策略拉起。
- 业务回执先发，PUBACK 放在 `finally` 中：回执出任何异常都照样 PUBACK（仍只在总线写入成功之后）。

*参数规则*
- 约束：**`batch-size ≤ max_inflight ≪ max_mailbox_size`**。
  - 窗口应为批的若干倍：两者相等就成了停等协议；批大于窗口则永远攒不满，每批白等满 `batch-delay` 5ms。
  - 在途消息堆在连接进程的信箱里，越过 `max_mailbox_size` 即被强杀。
- 默认值：`max_inflight` 512、`batch-size` 64，`max_mailbox_size` 10000（2026-11-13 起由 dev 文件统一定义；EMQX 自身默认 1000 在独立部署每秒 8,000 条即强杀）。
- 会话上限全部署包统一：队列 5 万、信箱 10000、开启强杀、堆 256MB。分布式部署（V0.8）沿用。
- 拆分部署的值：EMQX 主机 `max_inflight` 1024，会话上限同上（2026-11-12 由最大值改回有上限，见第 4 节）；应用主机 `batch-size` 512。

*会话监控*
- 每个实例经 EMQX REST API 只轮询本实例持有的身份的会话指标，不再持有的身份即停止监控。告警七项：丢弃、队列水位（达到队列上限的 80%）、积压绝对值（默认 ≥ 5 万条，队列不限时仍有效）、会话内存、投递停滞、持久会话被意外启用、批大于窗口。transport 会话的队列上限是 6 万，队列水位在 4.8 万条触发，积压绝对值（5 万）紧随其后也可能触发，两者先后到达、含义相近；默认值不改。
- 另轮询 `/api/v5/nodes`，EMQX 主机内存占比 ≥ 80%（默认）时告警，仪表 `conduit.transport.emqx.memory.*`，明细在健康检查的 `emqxNode` 下。
- **只有「投递停滞」把健康检查置为 DOWN**，本实例持有的任一连接停滞即判本实例 DOWN。
- 仪表带 `client` 标签。另暴露 `mailbox.len` 与 `reductions`，只暴露、不参与健康判定。

**e2e**（`ReliabilityE2EIT`）

*环境*
- Testcontainers 临时环境，EMQX 使用内存持久会话，宿主机端口取 20000～29999 间的随机固定值，容器重启后端口不变。
- 本地以 jar 启动 2 个 server（都开规则运行时与副作用探针 `probe-effects`）和 3 个 transport，初始 K = 16（与部署默认相同）；口令每次随机生成，另建随机口令的平台管理员。

*场景*（18 个）
- 设备连内部监听器被拒。
- 故障：杀 server、杀任一 transport、杀全部 transport、重启 EMQX、可靠上报途中强杀 EMQX，各发 500 条。重启 EMQX 的两个场景使用带 `id` 的设备。
- 扩缩容：负载下从 1 个实例扩到 3 个、从 3 个缩到 1 个、同时杀 2 个、把 K 从 16 调到 32。
- 指令往返：对一台会回执的设备下发 20 条（服务超时 60 秒），第 6～10 条集中下发后立即强杀一个 transport。
- 在线轮换（V0.4-B）：对一台会处理轮换的可靠上报设备发起轮换后强杀一个 transport，断言轮换 COMPLETED、设备确认的轮换 id 不重复、旧密钥被拒、新密钥可连、上报计数守恒。
- OTA 升级（V0.4-C）：上传随机 3 MiB 固件包，对一台会处理升级的可靠上报设备发起升级，设备收到通知后立即强杀一个 transport，断言升级 SUCCEEDED、设备只收到这一个升级 id、下载内容的 SHA-256 等于包的值、设备上报新版本、上报计数守恒。server 设 `CONDUIT_OTA_DOWNLOAD_BASE_URL` 指向本地端口。
- 网关批量上报（V0.4-D，场景 18，排在规则运行时场景之前）：1 台网关代 20 台子设备，每批 20 个条目、带批次 id，没等到 `down/sub/ack` 原样重发；负载中强杀一个 transport、再强杀持有子设备流较多的 server 并重启；断言每台子设备的 InfluxDB 点数等于批数、无死信、无待确认，最后断开网关、20 台子设备都经级联离线。
- 规则运行时（V0.5-A）：负载下强杀持有规则流较多的 server 再重启（约 31 秒接手）；负载下把 S 从 16 扩到 32（2 分钟内封口、32 条新流有持有者、16 条旧流全部交接，实测约 32～36 秒）；从旧单流升级（旧版 server 与 transport 写旧单流，换新版 server、逐个重启 transport，等旧单流封口）。三者都断言入库守恒、自检计数之和等于 InfluxDB 点数、副作用探针键无重复无遗漏。升级场景中新旧 transport 只混跑约 2 秒（没有暂不读布局的开关）；旧单流数据的「只入一次」按全部入库、无多余、无待确认、无死信判定。
- 告警恰好一次（V0.5-B，场景 17）：另一产品 10 台设备背景负载下，对一台设备的阈值规则（N = M = 0）反复越限 / 回落；等到告警的开启（恢复）时刻已写库后立即强杀持有该设备所在流的 server，并核对存档 `resume_id` 早于这条消息（保证幸存者必定重放它，否则换一轮，每个强杀点最多 3 轮）。断言每次越限恰好一条告警，开启 / 恢复时刻与设备记下的 ts 逐一相等，每条告警时间线只有 OPENED、RECOVERED 各一条、开启 / 恢复通知行各一条，效果键无重复、无 NOTE；入库与自检计数守恒。单独约 10 分钟。
- 断言：计数恰好、无死信、全部上行流无待确认；最终全部身份都有存活实例持有，各实例持有数相差不超过 1。指令全部 SUCCEEDED，设备对每个 id 只执行一次。

*运行*
- 需设置 `E2E_DEV_HOST`。先执行 `mvn -B -DskipTests install`，再执行 `mvn -B verify -Pe2e -pl conduit-e2e`。全量约 41 分钟（2026-12-15：18/18，`ReliabilityE2EIT` 2456 秒，`verify` 共 41 分钟）。

**服务端流水线吞吐**

*消费者*
- `PipelineWorker` 启动 `conduit.pipeline.workers` 条（默认 4）虚拟线程，每条是消费组中的一个消费者（`consumer-序号`）。
- 一次 `XREADGROUP` 带当前与上一 epoch 的全部流键，每流 `COUNT = ceil(批大小 / 当前 S)`；每条流首次读或认领时补建消费组（`MKSTREAM`）；`XAUTOCLAIM` 逐流轮转；`Delivery` 带所在流，按流分组确认；死信记录加 `stream` 字段。
- 每次重启都换消费者名，旧的由 `StreamConsumerCleaner` 每小时清理：只删没有未确认消息、且 1 小时没有读取的，判断与删除在同一段 Lua 里（`XGROUP DELCONSUMER` 会连未确认消息一起删）。
- 下游都不依赖顺序：最新值按测点比较 ts，InfluxDB 按（序列, ts）幂等，在线状态有 `since` 守护。

*批与 WAL*
- `conduit.pipeline.batch-size` 默认 20000；`-1` 表示不限，但会无界占内存。
- 每批只写一次 InfluxDB，写入要等 WAL 刷盘（默认 1s）。**不要缩短刷盘间隔**：实测 100ms 使批变小、吞吐反降 36%。

*写入切块与错误分类*
- 按 `conduit.influx.max-request-bytes`（默认 8 MiB，须小于 InfluxDB 的 10 MiB 上限）切块发送。
- **413 与 400 不可恢复**，不得原地重试；否则会无限重发同一载荷而永久停摆。

*Redis 批量化*
- 身份用一次 `MGET` 预取，未命中的一次进入系统模式、每块 1,000 个 `IN` 查询回源，再一次 pipeline 回填；最新值一次 pipeline 提交，`latest-update.lua` 原样复用。
- Lua 脚本一律经 `LuaScripts.load` 以文本构造：资源型脚本源每次取 SHA1 都会回 jar 检查资源，逐设备 EVALSHA 时曾占 server 23% 的 CPU。
- `LatestCoalescer` 剔除同批内被后续消息完全覆盖的点。
- 批量遇不可恢复错误时退回逐条处理，只让出错的那条进死信。

*指标*
- `conduit.pipeline.stage{stage=total|identity|decode|influx|latest|ack}`、`conduit.pipeline.batch.size`。

**容量结论**（守恒判据，见 `docs/script/loadtest/README.md`）

*单机部署压测 VM（8 vCPU，600 连接）*
- **可靠无损 11,500 条/秒**；13,000 为边缘；16,000 撞到硬件墙。

*拆分部署（本地两台 8 vCPU VM 与发压机同在一台物理机）*
- 每台每 10 秒 1 条：2.5 万台无损。
- 每台每秒 1 条：2026-11-16 复测 8,000、9,000、10,000 台全部通过、计数守恒（RPS 开 / 关各一轮，RPS 无收益）；11-01 的「6,000 台起掉线」不再复现，但同日一轮 6,500 台曾因 p99 与过载告警不合格，运行间波动仍大。10,000 台时发压进程已到单核 83%，更高档位需分机发压。

*真实设备画像（拆分部署，对外容量口径）*
- 画像：每条 30 个测点；间隔 70% 每 60 秒、25% 每 15 秒、5% 每秒；一半设备带 `id` 可靠上报。
- 2.5 万台 30 分钟、1 万台 2 小时浸泡均无损，内存与积压不随时间增长；两台 VM 的 CPU 不到 30%，上限未测到。
- 本机发压可信上限约 2.5 万连接（5 万连接需发压端约 13 核）；更大规模需分机发压。
- 连接本身有开销：同为 5,000 条/秒，5 万连接比 1,000 连接的 EMQX CPU 高约 1.7 倍，内存每连接约 70 KB。

*口径限制*
- 本地数字反映虚拟化网络的上限，**不得外推到物理机或云主机**。
- 吞吐不能直接换算为设备数，因为连接数本身有开销。

**MQTT 鉴权**
- EMQX 用 HTTP 回调鉴权；按协议，拒绝也回 200 + `result: deny`。
- 鉴权结论计入 `conduit.mqtt.auth{result, reason}`，启动时就注册全部 12 个序列（2026-11-16 新增 `device_on_internal_listener`；V0.4-B 新增放行 `device_pending_secret`、拒绝 `device_retired`）。
- 设备判断顺序：不存在 → 已退役 → 停用 → 租户停用 → 当前密钥 → 待生效密钥（提升，见「设备开通与凭据」）。
- 网关（V0.4-D）按普通设备鉴权，鉴权逻辑不变；经网关的子设备从不连 MQTT，代理权由流水线逐条按绑定校验（见「网关与子设备」）。
- EMQX 端：`request_timeout` 10 秒，8 条长连接。
- server 端：`server.tomcat.keep-alive-timeout: 30m`、`max-keep-alive-requests: -1`。否则 Tomcat 关闭空闲连接的瞬间，EMQX 复用该连接会失败，并直接判为未授权。

**在线状态**

*存储*
- Redis hash `conduit:presence:{deviceKey}`（online / since / clientIp / source / lastSeen / via），由 `presence-apply.lua` 原子写入。
- `via`（V0.4-D）为接入来源：`direct` 或 `gateway:{网关 deviceKey}`；没有该字段的旧记录按 `direct` 读。

*三个来源*
- EMQX 上下线事件是权威来源：使用 EMQX 时钟，只接受 `eventTime >= since` 的事件，来源 `direct`。
- 网关的子设备 login / logout（V0.4-D）：时间取 transport 接收时间，来源 `gateway:{gwDk}`，IP 为空；网关掉线级联与解绑写出的下线同属该网关来源（级联时间取网关断开事件的 EMQX 时钟）。
- 流水线在数据落库并 ack 后，按设备每批写一次（尽力而为）；经网关的数据来源为该网关。

*来源规则*
- 上线事件（任意来源）照 `since` 规则生效，并把 `via` 改为自己的来源。
- **下线事件只在当前 `via` 等于自己的来源（或本就离线）时生效**：直连的 EMQX 断开不会把经网关在线的设备置离线，网关掉线也不会把直连在线的设备置离线。时钟偏差因此只影响同一来源内的先后，各主机须时钟同步。

*数据来源的规则*
- 数据永远不推进 `since`：无记录 → 置在线；已在线 → 只刷新 lastSeen、不改 `via`；已离线 → 仅当 `ts > since + 10 秒` 才复活。置在线或复活时 `via` 取数据的来源。
- `source=data` 产生的记录，其 `since` 不可信，EMQX 事件总是生效。
- 上线事件不带 IP 时保留原 IP。

*核对*（V0.8-D，2026-12-29；`PresenceReconciler`、transport 的 `ConnectedDevicesSampler`、common 的 `ConnectedDevices`）
- 持有 0 号身份的 transport 每 5 分钟分页取 EMQX 上连着的 clientId，写 Redis `conduit:mqtt:connected:{时刻}`；任何一页失败或有节点不在运行，这一轮作废。一台 server（Redis 锁）与启用设备的在线状态比较。
- **连续两轮都相反才改**；状态在上一轮之后变过、还在上报数据、经网关接入的都不改成离线。改正是往上行流写一条普通的上下线消息（时刻 = 最新一轮开始 − 10 秒），离线告警与事件推送随之一起改正，且不会覆盖之后真正发生的上下线。
- 改正条数计 `conduit.presence.reconciled{to}`；一轮超过 5% 记 WARN。

**HTTP 上报**（V1.1-A，2026-12-29，`2026-12-29-conduit-v1.1a-http-uplink-design.md`；transport 的 `http` 包，server 的 `HttpPresenceSweeper`）
- **设备协议一律由 transport 接收，server 不直接面对设备**（所有者定，以后新增协议同此）。`POST /api/v1/device-data`（一条或数组）与 `/api/v1/device-data/sub-devices`（网关代报，沿用 `GatewayBatchSplitter`），HTTP Basic 用设备 Key 与密钥，每批最多 200 条、256 KB（解压后同样）。
- 写入总线成功才回 200，与 MQTT 收到的消息同一个合批器；10 秒没写成回 503。每实例同时 256 个请求，不挤占 MQTT；每台设备每秒 10 个请求也按实例各算。
- 校验经 `POST /internal/device/auth`（内部令牌），结果在 transport 内存里保留 1 分钟，server 连不上时最多沿用 10 分钟；缓存只存密钥的 SHA-256。拿错误密钥狂试不得影响设备自己已通过的结果。
- 消息带属性 `via=http`（`UplinkVia`），在线来源为 `http`。没有连接，离线按产品的 `http_offline_minutes`（V39，缺省 10，1～1440）判断：Redis zset `conduit:presence:http` 按到期时刻排好，server 每 30 秒取到期的、往上行流写下线消息，离线规则与推送随之触发；不逐台扫描。同一设备又连上 MQTT 时以连接为准，在线核对跳过 `http`。
- 不能下发：指令、轮换、OTA 409 `DEVICE_HTTP_ONLY`，批量 SKIPPED 同码；影子照常保存，按离线处理（`Presence.reachable()`）。**新增下发功能时用 `reachable()` 判断，不要只看 `online()`**。
- web 的上游 `CONDUIT_INGEST_UPSTREAM`（同网络别名 `conduit-ingest`；分布式经 VIP 由 HAProxy 分给三台；Kubernetes 为 transport 的 Service），连不上或 503 换一个重试一次。

**接入协议与 CoAP 上报**（V1.1-D，2026-12-31，`2026-12-31-conduit-v1.1d-more-protocols-design.md`）
- 产品 `protocol`（V45）选「打算用什么」，只决定界面显示哪些设置，**不拦截设备**；设备视图 `protocol` 为最近一次实际用的（由在线状态的 `via` 得出，离线后保留），`productProtocol` 为产品上选的，不同时界面提示。网关固定 MQTT；存了点表即改为那一种，点表没清空不能改。
- CoAP 由 transport 直接接收（Californium），`POST /device-data?key=&secret=`，**不用 EMQX 的 CoAP 网关**：没正常退出的设备再次登录会被它拒绝，不断重试就一直连不上（实测）。与 HTTP 共用校验、解析、合批，写入总线才回 2.04。
- HTTP 与 CoAP 统称没有连接的接入方式，判断一律用 `UplinkVia.isConnectionless`；规则运行时里两者算同一来源。不能下发，错误码沿用 `DEVICE_HTTP_ONLY`。
- `EXCHANGE_LIFETIME` 必须保持 30 秒左右，缺省 247 秒会撑满内存、连带停掉 MQTT；不得恢复说明页与 `.well-known/core`（放大攻击）。
- 认重传必须连内容一起比（`SameRequestDeduplicator`）：库缺省只看来源端口与 16 位编号，经 NAT 转发时会把别的设备的数据当成重传、回了成功却不保存（压测实测）。升级 Californium 后这项测试必须通过。
- web 容器的 nginx `stream` 转发 UDP，`reuseport` 与按来源哈希都不能去掉（分块与 DTLS 会话只在一个实例里）。缺省关闭，叠加 `docker-compose.coap.yml` 打开；换证书后要重启 transport。

**Modbus 采集**（V1.1-B，2026-12-29，`2026-12-29-conduit-v1.1b-modbus-collector-design.md`；模块 `conduit-collector`，server 的 `collector` 包）
- 采集程序就是一台网关：上报、上下线全用现有的 `up/sub/*`，只多一对 topic `up/collector`（`get` / `status` / `readResult`）与 `down/collector`（`config` / `changed` / `read`），下行条目种类 `COLLECTOR`，处理同 SHADOW。
- 点表 `modbus_point` 属于产品（一个测点一行，随测点删除），地址 `modbus_address` 属于子设备。**配置版本是内容的摘要，不另外存**：绑定、停用、改物模型等任何改动都会让版本变化。修改后发 `changed`，采集程序另外每分钟自己比对，因此通知可以丢。
- 读取情况与试读结果只存 Redis（`conduit:collector:*`），内容由现场程序给出，展示时只取已知字段、只列本网关的子设备；没登记过的试读 id 不收。
- 采集程序：同一地址一条连接依次读；合并读取被拒时改为逐个读，只有配错的测点没有数据；连续 3 次失败才算离线；读不到不报 0。先写本地文件再发，一次只有一批在等确认，顺序不乱。只读，不写寄存器（所有者定）。
- 协议自己写，没有引入 Modbus 库。只用模拟设备验收过。

**OPC UA 采集**（V1.1-C，2026-12-30，`2026-12-30-conduit-v1.1c-opcua-collector-design.md`；采集程序的 `opcua` 包，server `collector` 包的 `OpcUa*`）
- 与 Modbus 同一个采集程序、同一对 topic；采集方式各实现 `poll.Driver`，缓存、上报、状态共用。配置报文多一段 `opcua`，**没有设备用时整段不写**，旧采集程序的配置版本因此不变。transport 不用改。
- 连接 `opcua_server` 属于网关、点表 `opcua_point` 属于产品、`opcua_address` 属于设备。节点里的 `{id}` 读取时换成设备自己的标识，同型号共用一份点表。一个产品、一台设备只用一种采集方式（409 `COLLECTION_METHOD_CONFLICT`；给设备设一种会去掉另一种）。设备改绑到别的网关后，原连接不属于新网关，当作没有设置。
- **登录密码只在现场的 `collector.properties`**（所有者定），平台只存账号名称；不加密时禁止密码登录。
- 服务器证书由用户在页面上确认，平台存 SHA-256 指纹，采集程序在选连接方式与建立安全通道时各核对一次；采集程序自己的证书在数据目录，**不得自动重新生成**，否则每台 PLC 都要重新信任。
- 只收质量为「好」的值：坏质量会带着旧值返回（实测）。数据时间用读取时刻，不用服务器的变化时间。
- 加密算法优先 Basic256Sha256，不选「最强的」：Aes256 与 asyncua 服务器建不起连接（实测）。Milo 解析 `nsu=` 不还原转义，由 `OpcUaConnection.resolve` 自己拆。
- 定时读、不用订阅，只读（所有者定）。用 Eclipse Milo 1.1.8（EPL 2.0），其日志整个关掉，失败原因由采集程序自己记一行。只用模拟服务器验收过。

**断开设备**（V0.8-D，2026-12-29）
- 停用、退役、删除、重置密钥、停用租户后，`DeviceDisconnector` 往下行流写 `DISCONNECT` 条目（每条最多 500 个 Key，5 分钟过期），transport 调 EMQX 批量断开接口。**必须在提交与清身份缓存之后调用**，否则设备重连时按旧状态放行。尽力而为，失败只记日志。
- transport 用单独的线程调管理接口：接口不可用时每次要等到超时，不能拖住设备指令。以 `conduit` 开头的 Key 一律不断开。
- EMQX 的 API 密钥因此是**管理员角色**（只读角色返回 403），能改 EMQX 配置，**只交给 transport**；Prometheus 抓 EMQX 指标不需要密钥，不要再给它。角色由启动时的 bootstrap 文件更新，改后重启 EMQX 即生效。

**演示数据**
- Flyway V4：4 租户 / 8 产品 / 174 设备 / 36 属性。按 code 与名称复用，升级不重复。种子设备的密钥是不可用的占位哈希，由模拟器重置。
- 动态数据（在线状态、最新值、曲线）由模拟器生成。
- Flyway V12：演示产品的服务定义（见「设备指令」）。
- Flyway V14：演示产品的可写属性与 6 台设备的期望值（见「设备影子」）；演示属性数因此为 38。
- Flyway V17：每个演示租户 1 台已退役演示设备（演示设备数因此为 178）与西北新能源的批量轮换示例任务（见「设备开通与凭据」）；V16 只含表结构。
- Flyway V19：演示租户智能水表与光伏逆变器的固件包 `1.0.0` / `1.1.0` 与西北新能源的批量升级示例任务（见「OTA 固件升级」）；V18 只含表结构。
- Flyway V23：演示租户三条告警规则（阈值持续、离线超时、按日累计）与演示用户邮箱（见「规则与告警」）；V22 只含表结构。
- Flyway V25：华东电力运维的网关产品「配电房网关」、2 台网关与 16 台经网关的三相电表（另 4 台直连）（见「网关与子设备」）；演示产品数因此为 9、设备数 180；V24 只含表结构。
- Flyway V27：4 个演示租户各一个「运行总览」看板，西北新能源另有站点范围的「光伏电站大屏」（见「仪表盘」）；V26 只含表结构，不移动任何设备。
- Flyway V38：两种三相电表与光伏逆变器共 5 个计算字段（演示属性数因此为 43）；V37 只含表结构。
- Flyway V42：华东电力的 Modbus 采集网关 `demo-collector-01` 与 4 台模拟电表（演示产品数因此为 12、设备数 188、属性数 51）；V41 只含表结构。
- Flyway V44：同一台采集网关下 4 台「循环水泵（OPC UA）」与 2 个连接（演示产品数因此为 13、设备数 192、属性数 55）；V43 只含表结构。
- Flyway V46：华南水务「土壤墒情仪（CoAP）」与 3 台设备（演示产品数因此为 14、设备数 195、属性数 58）；V45 为产品接入协议。
- Flyway V40：华南水务「环境监测仪（HTTP）」与 3 台设备，模拟器以 HTTP 每分钟上报，最后一台每 20 分钟休眠 10 分钟（演示产品数因此为 10、设备数 183、属性数 46）；V39 只含表结构。
- Flyway V30：3 个演示租户各一条报表计划（华东「每日告警汇总」、西北「光伏逆变器周报」、华南「每日设备状态」），一律以停用、`NO_OWNER` 创建（见「报表计划」）；V29 只含表结构。

**模拟器**

*设备发现*
- `SIM_PLATFORM_PASSWORD` 非空时，用平台管理员发现 `SIM_TENANTS` 中启用租户的物模型产品，每个产品最多 `SIM_MAX_DEVICES_PER_PRODUCT` 台设备，并重置其密钥。
- `SIM_EXCLUDE_PRODUCTS`：默认 `压测产品`，在读物模型、重置密钥之前跳过，避免与压测脚本互相作废密钥；配成空即不排除。
- 失败处理：单个租户失败只记 WARN；单台设备失败只跳过该设备。
- 网关（V0.4-D，`SIM_GATEWAYS_ENABLED` 缺省 true）：先处理 GATEWAY 产品，网关成功时其名下启用的子设备由网关代报，不再直连、不重置密钥；网关失败则子设备照常直连；GATEWAY 产品本身不当作直连设备模拟。

*数据生成*
- 按物模型规则生成，满足上下限与小数位；日曲线按系统时区。
- 光伏模型（含 eday / etotal / pv / solar / 辐照度等测点）：功率按日照曲线，夜间为 0，并累加成日发电量。
- 有多个功率测点时取最大的一个，不求和。
- 周期越限（V0.5-B）：「变压器温控器」按设备 Key 排序第一台每 10 分钟有 4 分钟绕组温度 `oilTemp` 由 92 线性升到 95 ℃（相位按 Key 错开、由读数 ts 决定），触发演示阈值告警；其余设备正常取值约 28～65 ℃。

#### 规则运行时

**规则运行时**（V0.5-A，`2026-12-10-conduit-v0.5a-device-partitioning-design.md`；包 `dev.conduit.server.rules.runtime`；规则与告警见下一小节）

*归属*
- server 进程内的组件，`conduit.rules.runtime.enabled`（缺省 true）；关掉的实例不注册成员、不领流，入库与接口照常。
- 成员表 `rule_runtime_member` 每 `heartbeat`（5 秒）心跳，超过 `member-ttl`（15 秒）视为下线；流租约 `rule_stream_lease`（`epoch`、`stream_index`、`owner`、`lease_token`、`lease_until`），每次认领 `lease_token + 1` 作为栅栏号。时间一律取 PostgreSQL `now()`；分配器另记本地截止时刻 = 认领 / 续期时刻 + `lease − max(heartbeat, lease/5)`，过了即当作已丢失。
- 处理线程不是被要求停止而退出时，必须上报分配器（`abandon`），由它放弃租约并在下一轮重新认领；否则租约会一直续着却没有线程在处理（2026-12-25 整机卡顿实测，`docs/test-reports/2026-12-28-rule-stream-stall.md`）。
- 每 `poll`（2 秒）续期全部持有的租约，按与 transport 相同的配额（字典序位置、rendezvous 偏好，`common.lease.Shares`）抢占或让出；续期失败立即停止该流、丢弃内存状态、不写存档。
- 参与分配：当前 epoch 的 S 条流；上一 epoch（≥ 1）未交接的流。**epoch 0（旧单流）不经规则处理**。

*处理*
- 每条持有的流一个虚拟线程，从存档位置之后用**不阻塞的 `XREAD`**（每批 `batch` 2000 条，读空休眠 200 毫秒）读取：阻塞读会长期占住共享 Redis 连接池（server 16 条），持有流多时饿死入库。休眠与等待用 `ReentrantLock` + `Condition`，不用 `synchronized` + `Object.wait`（JDK 21 上后者钉住载体线程，几百条空闲流会占满调度器、拖停入库的虚拟线程）。每批读与每次存档前确认栅栏号仍被持有。
- 解码复用入库的身份缓存、解码器与物模型缓存（来源 `RULES`，不计 `rejected_fields`），**不写死信**，跳过的计 `skipped{reason}`。
- 状态按槽：`SlotState` = 槽内「设备 × 处理器 × 实例键」的状态、定时器队列与 `applied_id`；处理器接口 `KeyedProcessor`（`id`、`instanceKeys`、`onMessage`、`onTimer`、`configVersion`、`onConfigChanged`、`encode` / `decode`），配置版本变化时在该设备下一条消息前调用 `onConfigChanged`。时间以数据 ts 为准，ts 不大于已处理最大值的标 `outOfOrder`；定时器 `fireAt` 必须由事件数据算出。处理器状态编码自带格式版本，V0.5-B 已上线，改编码须能读出已有存档。
- **定时器只在追上流尾时触发**（V0.5-B 先修）：本批读到的条数少于 `batch`（含读空）时才 `fireDue`，换主重放与积压追赶期间不触发，重放不会按重放时的墙上时钟多开告警；积压期间的定时类告警因此推迟到追上为止。一次 `fireDue` 先取出全部到期定时器再回调，回调中新登记的（即使已到期）留到下一次，不会无限循环；回调抛异常时未回调的放回槽。到期时状态已不存在的孤儿定时器删除并计 `timers.orphaned`。
- 处理器 `onMessage` 抛异常只跳过这一条（`skipped{PROCESSOR_ERROR}`），`onTimer` 抛异常只跳过这个定时器。`SlotStateCodec` 解码前按剩余字节数校验每个长度与计数，损坏的存档不会触发超大分配。

*存档与副作用*
- 每 `checkpoint-interval`（5 秒）或 `checkpoint-messages`（5 万条）一个事务：锁租约行校验 `owner` 与 `lease_token` → upsert 有变化的槽到 `rule_slot_state`（条件 `epoch <= 本流 epoch`）→ upsert `rule_stream_checkpoint`（`resume_id` = 各槽 `applied_id` 最小值）。恢复时从 `resume_id` 之后读，每条只应用到 `applied_id` 更小的槽。
- 副作用经 `Effects` 在独立事务中立即写库，同样先校验租约；**第一条写入必须是以 effectKey 唯一的那一行**，cause 链上任何位置出现 `DuplicateKeyException` 即视为已做过（重放去重 = 效果恰好一次）。副作用写库失败不跳过：该流从上次存档重放。
- 截断：`resume_id` 早于流首条目时记 ERROR 与 `gap`，从最早条目继续。

*换主与交接*
- 换主：新持有者读存档与槽状态、恢复定时器，从 `resume_id` 之后继续，上一持有者存档后处理过的消息重放一次。
- S 翻倍（epoch e → e+1）：旧流持有者在封口后读到封口时刻的流尾，最后存档并在同一事务把本流全部槽（含空槽）改为 epoch e+1、`applied_id = 0-0`，置 `handed_over`、释放租约；新流持有者每 `poll` 检查本流全部槽都到 e+1 后才从 `0` 开读（`handoff.waiting` 计数），不缓存消息。被重新领到的已交接旧流立即释放。

*积压、告警与界面*
- 积压按时间：`lagMs` = 流尾 id 毫秒 − 已应用位置毫秒，`windowMs` = Redis 当前毫秒 − 流首 id 毫秒，比例 = 两者之比（等价于占 MAXLEN 的比例）。
- 指标前缀 `conduit.rules.runtime.`：`streams.held`、`lag{stream}`、`lag.ratio{stream}`、`checkpoint.age{stream}`、`checkpoint.duration`、`state.bytes`、`gap`、`late_epoch`、`skipped{reason}`（V0.5-B 增加 `LATE_FOR_DAY`、`FUTURE_TS`）、`handoff.waiting`、`timers.orphaned`。健康组件 `rulesRuntime` 恒为 UP（规则出问题不摘入库实例）。
- 告警（每 10 秒检查本实例持有的流，同类 WARN 每 10 分钟最多一条）：积压比例 ≥ 50 %、存档超过 60 秒未成功（年龄在 SQL 中以 `now() - updated_at` 计算，不受应用主机时钟偏差影响）、`gap` / `late_epoch` 增加。
- 接口（平台管理员）：`GET /api/v1/platform/rules-runtime`（布局、流、实例，只读数据库与 Redis 布局）、`POST /api/v1/platform/bus/layout`（扩容，错误码见「消息总线」）、`GET /api/v1/platform/rules-runtime/devices/{deviceKey}/counter`（自检计数；没有数据 404，本实例关了运行时 503 `RUNTIME_DISABLED`）。
- 界面「系统管理 → 规则引擎」（`/rules-runtime`；2026-12-24 所有者要求由「规则运行时」改名，用户可见处一律用「规则引擎」/ Rules Engine，组件名、配置与接口路径不变）：布局卡（epoch、S、无切换 / 进行中 / 已封口与旧流最早删除时间）与「扩容」（确认框写明实例上限变化与切换期间规则延迟约 30～60 秒；切换中隐藏）、流表格（每页 20 条，积压显示秒与比例，≥ 50 % 警示色）、实例表格、设备自检查询；可见时每 5 秒轮询。

*内置处理器*
- `builtin.device-counter`（总是注册）：按设备累计消息条数、按（设备，ts）去重的属性条数、最大 ts、上下线次数与未去重原始条数；**计数只存在存档里**，查询按槽读存档解码，最多落后一个存档间隔。去重窗口为数据时间 2 分钟（最多 4096 个 ts；2026-12-11 由 10 分钟改小，状态改为变长差值编码，存档写入量按估算约降为 1/14，实测见 V0.5-A 测试报告第 5.9 节），晚到 2 分钟以上的重复会再计一次。
- `builtin.effect-probe`（`conduit.rules.runtime.probe-effects=true` 才注册，缺省关）：每台设备每 100 条去重属性消息写一行 `rule_runtime_probe_effect`（确定性键），只给 e2e 验收副作用去重用。

*配置* `conduit.rules.runtime.*`：`enabled` true、`poll` 2s、`heartbeat` 5s、`member-ttl` 15s、`lease` 30s、`batch` 2000、`checkpoint-interval` 5s、`checkpoint-messages` 50000、`probe-effects` false；数值非正或不满足 `heartbeat < member-ttl < lease` 启动失败。

*部署与演示*
- Flyway V21：运行时 5 张平台级表与 `telemetry_replay_job.cursors`。无需新演示数据：模拟器的上报即可看到 16 条流被持有、积压接近 0、自检计数增长；扩容到 32 约 1 分钟内封口；停一个 server 约 30 秒内其流转移。
- 观测：redis-exporter `--check-streams=conduit:stream:up:*` 另加单独检查旧单流与死信流；Grafana「Redis 总线」按全部流求和并有按流展开的面板；`deploy/distributed/check.py` 汇总全部流并显示封口状态；`ladder.py` 按正则求和。

*已知限制*
- 规则运行时与入库各解码一次；单槽过热无法再分；跨设备关联规则需另一层分区；切换期间规则延迟约 1 分钟；S 只增不减。
- 拆分部署压测：真实画像 2.5 万台合格；每秒 1 条 8,000 台开着运行时不合格、待按基线条件复测（见第 4 节 2026-12-11 回归与 V0.5-A 测试报告）。

#### 规则与告警

**规则与告警**（V0.5-B，`2026-12-11-conduit-v0.5b-rules-alarms-design.md`；包 `dev.conduit.server.alarm`，处理器在 `alarm.processor`，通知在 `alarm.notify`）

*规则*
- 规则属于一个产品，可选限定到一个项目或站点（不选 = 该产品全部设备），只对启用设备生效。字段：名称 ≤ 64、类型、级别 CRITICAL / MAJOR / MINOR（紧急 / 重要 / 次要）、启用、类型参数 `params`（jsonb，严格读取，未知字段 400 `UNKNOWN_FIELD`、取值不合格 400 `INVALID_RULE_PARAMS`）、另填邮箱 `extraEmails` 0～10 个（≤ 254，400 `INVALID_EMAIL`）、说明 ≤ 256。每次修改 `version + 1`，但**只有判定参数变化才重置处理器状态**：规则另有「判定指纹」（类型 + 属性、比较符、阈值、N / M、离线 N、按日算法 / 方向 / 限值的 FNV-1a 哈希），与版本一起存在状态里，只改名称、级别、邮箱、通知、说明、范围时只更新版本、不重新计时、不清当日累计（告警行快照照常取新值）；产品与类型不可改；并发修改 409 `RULE_VERSION_CONFLICT`。上限每租户 200 条、每产品 50 条（409 `TOO_MANY_RULES`）。属性须在物模型中且类型适用（400 `RULE_PROPERTY_INVALID`）；之后属性被删除时规则保留但不再触发，视图 `propertyMissing`。
- 阈值持续 `THRESHOLD` `{property, op, value, durationMinutes, recoverMinutes}`：DOUBLE / INT 可用 GT GE LT LE EQ NE，BOOL / ENUM 只能 EQ / NE；N、M 为 0～1440 分钟。完全由数据驱动、不用定时器：满足起点 = 第一条满足的 ts，`ts − 起点 ≥ N` 开（时刻 = 本条 ts）；告警开着时不满足同理累计 M 后恢复；**缺测不改变任何状态**；乱序只与本规则见过的属性数据比较（状态里的属性数据最大 ts，设备时钟），不用引擎混了 EMQX / 平台时钟的 `outOfOrder`，因此重连后补传的断网期间数据照常判定。持续时间只能由数据证明：上报间隔 15 分钟、N = 5 要到第二条满足的数据才开。DOUBLE 的 EQ / NE 为精确比较。
- 离线超时 `OFFLINE` `{offlineMinutes}`（1～1440）：离线由 EMQX 下线事件判定（不依据「没数据」）；下线登记定时器 `fireAt = 下线 ts + N`，到期仍离线、设备与租户仍启用则开（时刻 = fireAt）。上线证据 = 上线事件（时刻 = 上线 ts）或离线后的属性上报（只有属性上报算作数据上线证据；设备时间与接收时间都晚于下线 10 秒以上，时刻 = 接收时间）：取消定时器，内存「开着」**或距下线已满 N** 即恢复（换主重放时上线事件可能先于定时器处理，恢复以库为准、按键幂等）。上下线事件只与上下线事件比较先后（状态里的最新上下线事件时间）。规则创建时已离线的设备不回溯；离线期间改规则时定时器回调自己应用新版本、按新 N 重新判断 / 登记，N 改小在旧的较晚时刻才开。**接入来源**（V0.4-D 合入，2026-12-15）：状态记下设备当前的 `via`（`direct` / `gateway:{网关}`），与 `presence-apply.lua` 同一规则——上线事件与数据上线证据把来源改为自己的，下线事件只在已离线或来源相同时生效（网关级联 / 解绑下线不影响自己直连在线的子设备，改经网关后迟到的直连断开同样忽略），在线时的数据不改来源，没有状态时第一条属性记下来源、网关来源的下线忽略（宁可漏一次告警也不误报，直连下线照常）；状态格式 3，能读格式 2 / 1（来源按 `direct`）。阈值与按日累计不区分来源。
- 按日累计 `DAILY` `{property, method, direction, limit}`：DOUBLE / INT；`SUM`（当天上报值求和，同一 ts 只加一次，去重窗口同自检计数器）或 `DEVICE_TOTAL`（当日 ts 最大那条的值，如 `eday`）；「一天」按站点时区（缺省 Asia/Shanghai）、数据 ts 落入哪一天。`ABOVE` 超过即开、当天结束（次日 0 点）恢复、次日重新累计；`BELOW` 在 `次日 0 点 + 10 分钟` 定时器判定，低于（含当天无数据）开、时刻 = 次日 0 点，连续不达标每天记一行 NOTE「仍未达标」，某天达标恢复。**部分观测日**（规则或状态在当天中途才开始、或当天改过判定参数）不判低于（不开、不 NOTE、不恢复），ABOVE 照常。已判定日的晚到数据计 `skipped{LATE_FOR_DAY}`；`ts − receivedAt > 24 小时` 的超前时间戳计 `skipped{FUTURE_TS}` 并忽略。

*处理器与恰好一次*
- 三个 `KeyedProcessor`：`rule.threshold`、`rule.offline`、`rule.daily`，实例键 = 规则 id，`configVersion` = 规则版本；`onConfigChanged` 判定指纹变了才重置计时状态，总是保留「开着」标记（参数修改不结束活跃告警）。`instanceKeys` 先看规则缓存里该（租户，产品，类型）有没有启用规则，没有直接返回空、不查设备映射；取设备映射或规则失败时**抛异常、从存档重放**，不返回空集合；只有设备不存在才返回空。
- 定时器回调自己复核规则：规则已删除、停用或参数类型不符，或设备已不存在、已停用 / 退役、租户已停用 → 丢弃状态、不开告警；**版本已变 → 在回调里应用配置变更**（保留开着的告警，判定指纹变了时按日累计当天记为部分观测日，离线按新 N 判断），继续判定。状态各自带 `tenantId` 与格式版本（格式 2，能读格式 1）：阈值 50 字节（含判定指纹与属性数据最大 ts）、离线 34 字节（含最新上下线事件时间），按日累计变长（含判定指纹与去重窗口）。
- 开启 / 恢复 / NOTE 经 `Effects.sideEffect` 在事件所属租户上下文写库（不进系统模式）：effectKey = `alarm:{ruleId}:{deviceKey}:{OPENED|RECOVERED|NOTE}:{告警时刻毫秒}`，**事务第一条写入是 `alarm_effect_key` 键行**（`on conflict do nothing`，0 行即已做过、跳过其余），之后才写告警、时间线与发件箱行；告警插入也是 `on conflict do nothing`，保证「每（规则，设备）一条活跃」部分唯一索引永远不抛 `DuplicateKeyException`。以数据库为准：开启时已有活跃告警只在其时间线记 NOTE「重复开启已忽略」、不发通知；恢复时没有活跃告警只写键行。告警 id 取序列（恰好一次由键行保证）。
- 清理任务 `AlarmReconciler`（守护线程，`callAsSystemQuietly("alarm-reconcile")`，每 60 秒）按顺序把不再适用的活跃告警记为已恢复（恢复时刻 = 发现时刻）：规则已删除、规则已停用、设备已停用、设备已退役、设备已不在规则范围（产品、站点、项目）；集合式 UPDATE + RECOVERED / CLOSED 事件，**不写通知**；规则与设备接口不在自己的事务里改告警。处理器状态仍「开着」而库中已被清理恢复时，要等数据先不满足一次才会再开。

*告警*
- 状态：活跃 → 已恢复；确认是独立标记，已恢复且已确认 = 已关闭（关闭时刻取两者较晚）。恢复后再触发开新告警。时间线事件 OPENED / RECOVERED / ACKNOWLEDGED / CLOSED / NOTE，V0.6-B 加 ASSIGNED / UNASSIGNED / COMMENT / REOPENED（见「告警处理」）。设备删除时告警级联删除；**产品被规则引用时不能删除**（通用 409，须先删规则）。
- 保留：已关闭超过 `retention`（90 天）的告警（事件、通知级联）与同龄的效果键每天删除一次（每批 5000），活跃与待确认的不删。

*通知*
- 运行时只写发件箱行 `alarm_notification`（PENDING / SENT / FAILED / MERGED，另有 DIGEST 合并邮件行），从不在处理器或副作用事务里发邮件。发送器 `AlarmNotificationSender`（SmartLifecycle 守护线程，`callAsSystemQuietly("alarm-notify")`，每 2 秒）以 `for update skip locked` 每次认领 ≤ 100 行，并把 `next_attempt_at` 推后 5 分钟作租约与认领令牌（结果写回都比对它，失去租约的旧持有者写不进去）；一批处理到租约一半即停、释放其余行。认领提交后在事务外发送：**邮件至少一次**（发送后、记结果前进程退出，租约到期重发；SMTP 按收件人逐封提交，部分失败整次重试）。
- 失败退避 1 分钟起翻倍、封顶 30 分钟，库中 `attempts` 达 8 次 FAILED；`last_error` 与日志只记异常类型与去掉地址的说明，WARN 每分钟最多一条。没有收件人记 SENT + `NO_RECIPIENTS`（同样占用合并窗口）。没有 SMTP（`spring.mail.host` 未配置）时不启动发送器、行留在 PENDING，告警详情显示「邮件通道未配置」。
- 合并：同一（规则，设备）在 `merge-window`（10 分钟，从上一封 SENT 起算）内、或有更早的行仍 PENDING、或已有待发 DIGEST 时，新行标 MERGED 并 upsert 一封 DIGEST 排在窗口结束；到点写明期间开启 X 次、恢复 Y 次与当前状态（查告警表），最终状态一定送达。MERGED 行的 `sent_at` 表示「已在哪封合并邮件里报告」。
- 收件人在发送时计算：本租户对该设备有 `alarm.read`（`AuthorizationService.userAllowedAt`；shadow 模式下全部租户用户）、账号与租户启用、已填邮箱、`alarm_email_enabled` 开启的用户，并上规则另填邮箱，按小写去重。邮件含级别、规则、设备名与 Key、产品、站点、说明、站点时区时刻；`conduit.notification.public-url`（部署变量 `CONDUIT_PUBLIC_URL`）非空才带详情链接；不含密钥或令牌；主题里的规则名与设备名先把控制字符与 Unicode 行 / 段分隔符换成空格（防头部注入）。
- 用户邮箱：`app_user.email`（可空、≤ 254、不要求唯一）与 `alarm_email_enabled`（缺省 true）；`PUT /api/v1/me` 与 `PUT /api/v1/users/{username}` **只在请求体带该字段时修改**（显式 null 清除），`/me` 的 `displayName` 同此规则；接受邀请时以邀请邮箱回填。

*规则缓存*
- `AlarmRuleCache`（SmartLifecycle 守护线程）：启动时全量加载，每 `rule-poll`（5 秒）经 `callAsSystemQuietly("alarm-rule-cache")` 查各租户变更戳（条数、版本和、最大更新时间），有变化按租户重载，另有全局按规则 id 的索引（`configVersion` 只有实例键）；修改到各实例生效最长约 10 秒。从未加载成功时调用抛异常（不当作没有规则）。设备 → 项目 / 站点 / 时区 / 设备状态 / 租户状态映射 `DeviceScopeCache`：本实例上改站点、停用 / 启用、退役、删除时按设备失效，否则约 `device-cache-ttl`（5 分钟，每条在 80%～120% 之间随机，避免同时过期）过期；站点时区或所属项目变更、其他实例上的设备停用与租户停用只靠过期生效。

*权限与接口*
- 新权限点 `alarm.read`（全部内置角色）、`alarm.ack`（OPERATOR 及以上）、`rule.manage`（TENANT_OWNER、TENANT_ADMIN、PROJECT_ADMIN）。全产品规则要求租户级 `rule.manage`，限定项目 / 站点的要求该范围的；规则列表按调用者范围过滤，视图 `activeAlarmCount` 只数调用者 `alarm.read` 范围内的告警。告警按设备范围在 SQL 中过滤，详情范围外 404。shadow 模式沿用旧路径矩阵（租户管理员可管理规则与确认，只读可看）。
- `/api/v1/alarm-rules`：`GET`（`productKey`、`type`、分页）、`POST`、`GET|PUT|DELETE /{id}`、`POST /{id}/enable|disable`；单条与创建越权 404。
- `/api/v1/alarms`：`GET`（`state` = `OPEN_OR_UNACKED`（缺省）/ `ACTIVE` / `UNACKED` / `CLOSED` / `ALL`，`severity`、`type`、`productKey`、`deviceKey`、`from` / `to` 按开启时刻毫秒，分页；视图带行级 `canAck`）、`GET /{id}`（告警、时间线、通知记录、`channelConfigured`）、`POST /ack` `{ids, note}`（1～100 个，超过 400 `TOO_MANY_IDS`；按 id 升序逐行加锁，避免并发确认互相死锁；范围外或不存在的进 `skipped`、已确认的进 `alreadyAcked`，确认已恢复的同时关闭；每次一行 INFO）。规则增删改各记一行 INFO。

*界面*
- 菜单「告警」组：「告警中心」（`/alarms`，默认活跃与待确认，筛选状态 / 级别 / 类型 / 产品 / 设备 / 时间，行内与批量确认带备注，可见时每 10 秒刷新）、告警详情 `/alarms/:id`（说明、时间线、通知记录）、「规则管理」（`/alarm-rules`，新建 / 编辑对话框按类型显示参数与判断说明，属性下拉来自物模型，BOOL / ENUM 只给等于 / 不等于）；产品详情「规则」标签 `?tab=rules`、设备详情「告警」标签 `?tab=alarms`（无 `alarm.read` 时隐藏）；「个人设置」告警邮箱与「接收告警邮件」开关，用户管理页邮箱列与编辑。只读身份隐藏写按钮。

*配置与部署*
- `conduit.alarm.*`：`rule-poll` 5s、`device-cache-ttl` 5m、`notify-poll` 2s、`merge-window` 10m、`reconcile-interval` 60s、`retention` 90d；非正启动失败。发送器租约 5 分钟、每次认领 100 行、退避与 8 次上限为代码常量。SMTP 复用邀请邮件的 `spring.mail.*` 与 `conduit.notification.email.from`。
- Flyway V22 表结构（5 张告警表都带 `tenant_id`、受租户过滤、组合外键，不进 `TENANT_FREE_TABLES`；`alarm_effect_key` 随租户级联删除并有 `created_at` 索引；`app_user` 两列）、V23 演示数据。只改 server 与 web，transport 不变；升级顺序 server → web。**从 V0.5-A 滚动升级要尽快升完全部 server**：旧 server 接手流时会丢掉存档里的 `rule.*` 状态与定时器（持续计时、离线定时器、当日累计从头开始）。回滚到 V22 之前：数据留在库中不再使用；回滚后再升级，开着的阈值告警要等条件再次触发后恢复，离线告警要等之后某次离线满 N 再上线。

*演示*
- V23（只在演示租户、按规则名称存在即跳过）：华东电力「变压器温控器」绕组温度 `oilTemp` > 90 ℃ 持续 3 分钟（紧急）；华南水务「智能水表」离线超过 1 分钟（重要，间歇在线水表每 10 分钟离线 2 分钟）；西北新能源「光伏逆变器」日发电量 `eday`（设备当日累计）超过 50 kWh（次要，约 9 点后可见）。演示租户中邮箱为空或空白的用户补 `<用户名>@demo.conduit.local`；每条规则另填 `<租户编码>-alarm@demo.conduit.local`（全新安装执行 V23 时还没有用户）。
- 模拟器：变压器温控器按 Key 排序第一台每 10 分钟有 4 分钟绕组温度 92→95 ℃（周期越限）。预期：约 10 分钟内告警中心出现三类告警，Mailpit 收到开启 / 恢复邮件，确认后已恢复的告警变为已关闭。详见 `deploy/demo/README.md`。

*已知限制*
- 定时类告警在积压追赶期间推迟；离线规则不回溯规则创建前已离线的设备；阈值持续只能由数据证明，上报稀疏的设备开得晚。
- 停用规则后又启用、期间该设备既无消息也无定时器到期时，状态保留（判定指纹无法区分）；另一实例上停用设备 / 租户后，最长约 6 分钟内本实例定时器仍可能开告警（映射缓存）；物模型删掉属性后开着的阈值告警不自动恢复（backlog M8）；EMQX 认为离线却有数据上来的设备会被数据清掉离线告警。
- 按日累计：超前 24 小时以内的错误时钟仍会推动换日；补判超过 366 天直接从新日重新开始（不补 ABOVE 恢复）；0 点到 0 点 10 分之间改规则会把刚结束的那天标为部分观测日；新规则追赶积压时每个无数据日写一条开启 / NOTE，之后缓冲的数据计晚到。
- 邮件至少一次；合并邮件吸收退避中的行时若另一实例正发送，会多一封；租约、退避与窗口按应用时钟，多实例须时钟同步。
- 规则缓存失效只在本实例（其他实例最长约 10 秒）；站点时区 / 项目变更最长 5 分钟生效；清理任务的 UPDATE 不分批。
- 产品被规则引用时删除产品返回通用 409（无专门错误码）。其余延后项见 `docs/backlog.md`。

**告警处理**（V0.6-B，`2026-12-16-conduit-v0.6b-alarm-workbench-export-design.md` 第 3 节；`alarm.AlarmWorkflowService`、`alarm.AlarmAssigneeService`）

*存储*
- Flyway V28 只含表结构：`alarm.assignee_user_id`（引用 `app_user.id`，用户删除时置空）/ `assigned_at` / `closed_by_name`；`alarm_event.note` 加长到 1000，新 kind ASSIGNED / UNASSIGNED / COMMENT / REOPENED；`alarm_notification` 新 event `ASSIGNED` 与三列 `recipient_user_id` / `assigned_by_name` / `assign_note`；`recover_reason` 新取值 `MANUAL`。
- `app_user` 无租户组合键：指派人同租户由应用保证，所有 `app_user` 查询显式带当前租户。

*操作*（权限一律为告警设备上的 `alarm.ack`，不新增权限点；行级 `canAck` 同时表示四种操作可用）
- 指派 `POST /api/v1/alarms/assign` `{ids, assignee, note}`：1～100 个 id，`assignee` 为 null 即取消指派，备注 ≤ 256。被指派人不存在、停用或他租户 400 `ASSIGNEE_NOT_FOUND`（整次）；逐条：范围外 `NOT_FOUND`、已关闭 `CLOSED`、被指派人对设备无 `alarm.read` `ASSIGNEE_NO_ACCESS`、指派人未变进 `unchanged`。改变时写 ASSIGNED（`value` = 被指派人用户名）或 UNASSIGNED（`value` = 原指派人）。
- 评论 `POST /api/v1/alarms/{id}/comments` `{text}`：去首尾空白后 1～1000 码点，已关闭也可评论；每条告警最多 500 条（409 `TOO_MANY_COMMENTS`）；范围外 404。
- 手工关闭 `POST /api/v1/alarms/close` `{ids, note}`（备注必填 1～256）：活跃的置 RECOVERED + `MANUAL` 并写 RECOVERED（「手工关闭」），未确认的写确认字段与 ACKNOWLEDGED，再写 `closed_at` / `closed_by_name` 与 CLOSED；**不发通知、不改规则处理器状态**（条件仍满足时处理器认为告警开着，要先恢复正常才会再开，之后的处理器恢复只写键行）。已关闭 `CLOSED`、范围外 `NOT_FOUND`。
- 重新打开 `POST /api/v1/alarms/reopen` `{ids, note}`（备注必填）：只对已关闭的，清确认与关闭字段、写 REOPENED，状态回到「待确认」（不回到活跃，活跃只由规则判定），指派保留；未关闭 `NOT_CLOSED`。`closed_at` 清空后不受保留期清理。
- 三个批量接口结果同形 `{changed, unchanged, skipped:[{id, reason}]}`（关闭与重新打开的 `unchanged` 恒为空）；整请求一个事务，按 id 升序 `for update`（同确认）；请求体严格读取（`UNKNOWN_FIELD`）。每次操作一行 INFO（条数或告警 id、操作人），不记备注与正文。

*列表、候选人与计数*
- `GET /api/v1/alarms` 新增 `assignee`：`me` / `none`（未指派）/ 用户名（按本租户查，不存在空页；名为 `none` 的用户不能作筛选值）。视图加 `assignee {username, displayName}`、`assignedAt`、`closedByName`。
- 单条候选人 `GET /api/v1/alarms/{id}/assignees?keyword`：对该设备有 `alarm.read` 的本租户启用用户，最多 50 个、按用户名排序；网关按写请求处理（权限码 `alarm.ack`），shadow 下只给租户管理员；只读模式 403（唯一例外，其他资源路径为 404；只取决于调用者是否持有 `alarm.ack`，不能探测告警是否存在）。
- 租户级候选人 `GET /api/v1/alarms/assignees?keyword`（`alarm.read`，批量指派与「指派给」筛选用）：enforce 下只列与调用者共享授权位置（含项目与其站点重叠）的用户，调用者租户级持有时列全部；shadow 下全部启用用户。SQL 先按关键字取最多 1,000 个用户，再逐个经 `AuthorizationService.userScopes()` 判断，凑满 50 个即停。
- `GET /api/v1/alarms/mine/count`（`alarm.read`）：与 `state=OPEN_OR_UNACKED&assignee=me` 列表同一查询，条数一致。用户失权后指派不自动解除，列表与计数随其 `alarm.read` 范围过滤。

*指派邮件*
- 被指派人不是操作人、邮箱非空且开着告警邮件时，每条改变的告警写一行发件箱 `event = ASSIGNED`、`rule_id` 为空、`recipient_user_id` 为被指派人。发送器对 ASSIGNED 行**不合并、不计算收件人**，合并相关查询（上一封 SENT、更早的 PENDING、DIGEST 汇总与吸收、已报告标记）都显式排除它；退避、8 次上限与租约令牌同单封邮件。
- 发送时复核：告警未关闭（指派后、发出前被关闭的不再提醒），以及（`AlarmRecipients.assignee`）租户启用、账号启用且同租户、邮箱非空、告警邮件开启、仍对设备有 `alarm.read`，任一不满足记 SENT + `NO_RECIPIENTS`。主题「[告警指派] <规则名> · <设备名>」（去控制字符），正文同开启邮件加当前状态、被指派人、指派人与备注。

*界面*
- 告警中心：「全部 / 指派给我」切换与「指派给」筛选（与 query `assignee` 同步）、「指派人」列、`state = CLOSED` 且 `closedByName` 非空时「手工关闭」列为「是」（设备详情「告警」标签同）；勾选后出现批量确认 / 指派 / 关闭，结果提示「成功 N 条，跳过 M 条（原因）」。单条用单条候选人，多条用租户级候选人。
- 告警详情：「指派」「关闭」（确认框写明条件仍满足时要先恢复正常才会再开）、「重新打开」，时间线带图标、评论按纯文本显示，下方评论框（Ctrl/⌘+Enter 提交）。只读身份与 `canAck` 为假时隐藏全部写操作与评论框。
- 菜单「告警中心」徽标：指派给我且未关闭的条数，可见时每 60 秒刷新，处理操作成功后立即刷新，身份变化清零重取。

*部署*
- 只改 server 与 web，升级顺序 server → web。**全部 server 升级完成之前不要指派告警**：旧发送器把 ASSIGNED 行当开启邮件发给全部收件人并参与合并。回滚到 V28 之前：先停 server，把 `event = 'ASSIGNED' and status = 'PENDING'` 的行改为 `status = 'SENT'`、`last_error = 'ROLLBACK'`、`sent_at = now()`；新列与新事件留在库中不再使用。步骤见两个部署包的 `UPGRADING.md`。

*已知限制*
- 手工关闭不影响处理器状态；评论不可编辑删除；没有告警升级、SLA 计时、合并 / 抑制。
- 候选人最坏约 2N + 14 次查询（N ≤ 1,000）；其余延后项见 `docs/backlog.md`。

#### 设备控制

**设备指令**（V0.4-A1，`2026-11-25-conduit-v0.4a1-device-commands-design.md`，接入说明见 `docs/guides/zh/device-integration.md` 第 6 节）

*协议*
- 物模型「服务」`product_service`（V11）：标识 `^[A-Za-z][A-Za-z0-9_]{0,63}$`，产品内唯一；输入参数最多 16 个，类型与约束同属性；超时 5～60 秒，默认 10。
- 下发 `conduit/{pk}/{dk}/down/service`，QoS 1，`{"id","service","params","ts","expiresAt"}`；`id` 为 `c-` + ULID，`expiresAt` = 下发时间 + 服务超时。
- 回执 `conduit/{pk}/{dk}/up/reply`，QoS 1，`{"id","code","message","data"}`：0 成功、非 0 失败、`-1` 设备判定过期未执行；`message` ≤ 256 字符，`data` 为对象且 ≤ 4 KiB，均不得含 NUL。不合法进死信 `INVALID_REPLY`，按租户 + 设备 + id 找不到指令进 `UNKNOWN_COMMAND`。
- 设备必须按 `id` 去重：transport 宕机后同一指令可能重发（宁可重发，不丢已提交的指令）。

*下发*（`POST /api/v1/devices/{deviceKey}/commands`）
- 顺序：设备范围（范围外 404）→ 停用 409 `DEVICE_DISABLED` → 不在线 409 `DEVICE_OFFLINE` → 服务不存在 404 → 参数不合格 400 → 同一设备未结束（PENDING / SENT）的指令达 5 条 409 `TOO_MANY_PENDING`。任一步失败都不建记录。只对在线设备下发，不排队、不能取消。
- 事务内锁设备行、插入 PENDING，提交后写下行流（`MAXLEN ~ 100000`）；写流异常时无法确定是否已写入，记录保持 PENDING，返回 503 `COMMAND_DISPATCH_UNCERTAIN`，由清扫转为 TIMED_OUT。
- 每条下发记一行 INFO（指令 id、设备、服务、操作人），不记参数值与回执 `data`。

*transport 分发*（`DownlinkDispatcher`）
- 消费组 `conduit-transport-down`，消费者名为 instanceId。本实例没有已连接的身份时不读也不认领；否则每轮先认领空闲 ≥ 30 秒（`claim-idle` 默认值，须大于等 PUBACK 的 10 秒，否则发布还在等待时就被别的实例重发）的条目，再读新条目。
- 轮流选一个已连接的身份发布，带 MQTT 5 消息过期间隔（剩余有效期向上取整，至少 1 秒）。PUBACK 成功报 SENT；无匹配订阅者：首次投递报 NOT_SENT(`NO_SUBSCRIBER`)；已过期：首次投递报 NOT_SENT(`EXPIRED_BEFORE_SEND`)。**认领来的条目（投递次数 > 1）无订阅者或已过期都报 UNKNOWN(`TAKEOVER_UNKNOWN`)**——前一个实例可能已发出、设备收到后才断开，不能断言没执行。
- 发送报告 `COMMAND_DISPATCH` 写入上行流成功后才 ack 下行条目；发布异常或 10 秒无 PUBACK 不 ack，留给认领重试。格式不合法的下行条目记 ERROR、ack 后跳过。
- 独立的单个守护线程，与合批提交器互不阻塞，循环捕获 `Throwable`。相位 `Integer.MAX_VALUE`，分配器为 `MAX_VALUE − 1`：停止时先停下发，再停适配器。

*状态与改写*（原则：只有确定证据才判 NOT_SENT「确定没执行」，其余不确定一律 TIMED_OUT「结果未知」，之后更确定的证据可改写）
- 终态 SUCCEEDED、FAILED；NOT_SENT 与 TIMED_OUT 是暂定终态：之后到达的 SENT 报告或设备回执仍可改写（界面轮询到它们即停，改写后需手动刷新才能看到）。
- 回执任何时候到达都改为 SUCCEEDED / FAILED；超时或 NOT_SENT 之后到达的标 `late_reply`，推翻 NOT_SENT 时记 WARN。
- NOT_SENT 报告只改 PENDING 或「没有 `sent_at` 的 TIMED_OUT」。SENT 报告改 PENDING、「没有 `sent_at` 的 TIMED_OUT」与 **NOT_SENT**（已发出比没发出更确定；同一指令的报告可能被流水线乱序或重投处理，推翻 NOT_SENT 时记 WARN）；发出时刻已过期则直接记 TIMED_OUT。两者都填 `sent_at`、清空 `failure_reason`。UNKNOWN 报告只把 PENDING 改为 TIMED_OUT。同一状态的重复报告与回执不改字段。
- 状态更新是带源状态条件的乐观 UPDATE，最多 5 轮，仍失败抛可恢复异常。
- **指令消息不阻塞遥测入库**：流水线先写本批属性并 ack，再处理同批的回执与发送报告；遇可恢复错误（PostgreSQL 不可用、乐观并发连续失败）不原地重试，该条不 ack、不进死信，空闲 60 秒后由认领重投。PostgreSQL 故障期间回执只能等重投，超过最大投递次数（5）进死信 `MAX_DELIVERY_EXCEEDED`，该指令由清扫记为 TIMED_OUT（结果未知）。回执按租户（取自身份缓存）+ 设备 + id 匹配，防止设备伪造他人指令 id。

*清扫*（`CommandSweeper`，自带守护线程）
- 每 2 秒：SENT 且已过期 → TIMED_OUT；PENDING 且过期超过宽限期（`conduit.command.dispatch-grace`，默认 30 秒）→ TIMED_OUT(`NO_DISPATCH_REPORT`)。清扫从不产生 NOT_SENT。
- 记录保留 90 天，每天删除一次。经 `callAsSystemQuietly` 跨租户执行，单条条件语句，多实例并行安全。

*权限与界面*
- 下发 `device.command`，查询 `device.read`；服务定义读 `product.read`、写 `product.manage`。enforce 下范围外或无权一律 404（同重置密钥）；shadow 下按旧路径矩阵（租户管理员可下发，只读不可）。
- 设备详情「控制」标签（`?tab=control`）：按参数定义生成表单，发送后每秒轮询该条直到终态（最长服务超时 + 35 秒，覆盖清扫的 30 秒宽限期）；指令记录中 TIMED_OUT 显示「结果未知」、NOT_SENT 显示「未下发」及原因。只读身份隐藏发送区。
- 产品物模型分「属性 / 服务」子标签（`?model=properties|services`）。

*演示*
- V12 为演示产品补服务：智能水表 `setValve` / `selfTest`，光伏逆变器 `setPowerLimit`（INT 0～100 %）/ `diagnose`，两个三相电表演示产品 `selfTest`；按产品与标识存在即跳过。
- 模拟器订阅 `down/service`，按 id 去重（LRU 1000 条），回执前随机延迟 200～800 毫秒；关阀后流量为 0，有功限值截顶功率；`selfTest` 回 `code = 2` 演示失败，`diagnose` 不回执演示结果未知；过期回 `-1`。

**设备影子**（V0.4-A2，`2026-12-03-conduit-v0.4a2-device-shadow-design.md`，接入说明见 `docs/guides/zh/device-integration.md` 第 7 节）

*协议*
- 只有物模型中 `writable` 的属性能设期望值（`product_property.writable`，V14）。
- 下发 `conduit/{pk}/{dk}/down/shadow`，QoS 1，**总是完整文档** `{"version","desired","ts"}`，下发前按当前物模型去掉不可写属性；下行条目 id 为 `s-` + ULID，过期 60 秒（只用于 MQTT 过期，影子本身不过期）。
- 设备只原子应用 `version` 大于已处理版本的文档，等于或更小的重发上次回应；文档里没有的属性 = 平台不再管理，不恢复默认。
- `up/shadow`，QoS 1：`{"method":"ack","version","code","message","property"}`（`version`、`code` 必填，`message` ≤ 256，`property` 须为属性标识 `^[A-Za-z][A-Za-z0-9_]{0,63}$`）或 `{"method":"get"}`。不合法、或确认版本大于当前版本进死信 `INVALID_SHADOW`。没有业务回执。
- 设备持久保存已处理版本（按 deviceKey）。设备保存的版本高于平台（如平台数据库从备份恢复）时，平台的文档都会被当作旧版本、确认进死信 `INVALID_SHADOW`；协议不变，运维上清除设备保存的版本（恢复出厂 / 删状态文件）即可恢复。

*存储与状态*
- `device_shadow` 每台设备最多一行（没设过期望值的没有行），整台设备一个 `version`；`desired` 每项存值、修改时间与人、修改时的文档版本。
- 确认：`acked_version` 只增不减，确认更高版本清除旧拒绝；拒绝仅在 `version > acked_version` 且不低于已有拒绝时记录。都是带条件的乐观 UPDATE，重复报文幂等。
- 属性状态（自上而下取第一个）：NOT_WRITABLE（已删除或改为只读）→ REJECTED → SYNCED（已确认该项版本**且**最新上报值等于期望值；DOUBLE 按小数位，不比较时间）→ PENDING（DEVICE_OFFLINE / AWAITING_ACK / VALUE_MISMATCH）。
- 整台设备：NOT_WRITABLE 不参与；没有其他行为 EMPTY；有 REJECTED 为 REJECTED；全部 SYNCED 为 SYNCED；否则 PENDING，取最靠前的原因。
- 确认后实际值偏离（如调了 A1 服务）不自动纠正，显示「上报值与期望不符」，由用户「重新下发」。

*接口*（`/api/v1/devices/{deviceKey}/shadow`）
- `GET`：无行返回 version 0 的空影子；上报值、状态需另有读最新值权限，没有时为 null。
- `PATCH …/desired` `{"desired":{…},"expectedVersion"}`：范围外 404 → 停用 409 `DEVICE_DISABLED` → 超过 32 个 400 `TOO_MANY_PROPERTIES` → 不存在或不可写 400 `PROPERTY_NOT_WRITABLE`（null 清除不查）→ 值不合格 400 → 版本冲突 409 `SHADOW_VERSION_CONFLICT` → 合并后超过 64 个或 16 KiB 400 `SHADOW_TOO_LARGE`（按存储形式含元数据计算）。值完全相同不加版本。
- `POST …/resync`：内容不变、版本 +1；无影子、期望值为空，或期望项全部已不可写 / 已删除（下发文档里一个属性都没有）409 `SHADOW_EMPTY`。
- 写操作在事务提交返回后下发，响应 `dispatch`：SENT / DEVICE_OFFLINE / RETRY_PENDING（读在线状态或写下行流失败，200 + WARN，清扫补发）/ UNCHANGED / SUPERSEDED（认领失败，并发的另一次负责）。每次修改记一行 INFO（设备、属性标识、版本、操作人），不记期望值。

*下发与认领*（`ShadowPublisher`）
- 先以条件 UPDATE 认领（`last_sent_version / last_sent_at / send_attempts`），再写下行流；写流失败认领已生效，等清扫。
- 三种模式：RESEND（修改后与清扫；已确认或已拒绝当前版本不发；同一版本须超过退避 30 秒起翻倍、封顶 10 分钟）；RECONNECT（上线事件；同样跳过，但**不看退避**）；FORCE（设备 `get`；不看退避与确认 / 拒绝，但按设备节流：同一版本在 `get-min-interval`（默认 5 秒）内已下发给该设备则不发，由认领条件 UPDATE 原子判断，不另存 Redis 状态；无行时产品至少有一个可写属性才发 version 0 空文档，不建行）。
- RESEND / RECONNECT 都比较读到的 `last_sent_at`（+1 微秒为阈值），多实例、时钟略有先后也只发一次。
- 设备拒绝当前版本后不自动重发，等用户改值或设备 `get`。

*流水线*
- SHADOW 与指令消息同位置：先写本批属性并 ack，再处理；可恢复错误不 ack、不进死信，等认领重投。停用租户 / 设备按现有死信原因。
- 上线事件在批末按租户一次查询未确认影子，逐台 RECONNECT 下发；失败只记日志（WARN 每分钟最多一条），不影响在线状态与 ack。同一批里该设备的 `get` 确实下发了文档的不再补发（get 已发当前版本）；被节流的 `get` 不算——上次下发可能发给了已失效的连接，补发照常。没有反过来丢弃 `get`：上线补发只发未确认的影子，设备丢失状态后靠 `get` 取回已确认的文档。
- **容量限制**：每条 `get` / 确认都是逐条的 PostgreSQL 读写；下发与 A1 指令共用 transport 的单个下行分发线程；已有压测数字均不含影子 `get`。大规模集中重连（每台都 `get`）的开销未测，按租户合批处理 `get` 记入 roadmap。
- `switch` 增加 `default`：未分流的新消息类型进死信 `UNSUPPORTED_TYPE`。

*重发清扫*（`ShadowResendSweeper`，自带守护线程，`callAsSystemQuietly("shadow-sweep")`）
- `conduit.shadow.*`：`sweep-interval` 10s、`batch` 500、`backoff-base` 30s、`backoff-max` 10m、`get-min-interval` 5s（设备 `get` 节流）；非正或 max < base 启动失败。
- 按 `device_id` 游标跨租户分页（`tenant.system.ShadowSweepMapper`），只取启用设备与 ACTIVE 租户，过滤离线后先按主键复查设备与租户仍启用，再在各租户内重读、RESEND 下发；每轮最多 `batch` 台在线、最多扫 10 页，游标跨轮保留、回绕，只在内存。原因：离线设备一直到期，按 `last_sent_at` 从头取会让离线积压挡住在线设备。上界：前面有 N 台离线未确认时在线设备约等 ⌈N / 5000⌉ 轮 × 10 秒。
- 部分索引 `device_shadow (device_id) where acked_version < version`（V14）供扫描与上线补发使用，确认后的行自动移出。

*权限与界面*
- 读 `device.read`，改与重新下发 `device.command`，可写标记 `product.manage`；授权模式同指令。
- 设备详情「影子」标签（`?tab=shadow`）：整台状态与版本行、拒绝提示、逐行期望 / 上报 / 状态、设置 / 编辑 / 清除 / 重新下发；保存带**打开编辑区时**的 `expectedVersion`（编辑期间轮询刷新也不变），409 提示并刷新；可见时每 5 秒轮询，版本更低的迟到轮询响应丢弃；没有可写且有期望值的行时隐藏「重新下发」。只读身份隐藏写按钮。属性表格有「可写」列与开关。
- 物模型缓存 60 秒只在本实例内失效：属性刚改为可写后，其他实例下发的文档最长 60 秒内可能不含它，设备照常确认，界面显示「上报值与期望不符」，「重新下发」即可。

*部署*
- 先升级 transport（识别 `up/shadow` 与 SHADOW 条目），再升级 server。滚动升级期间：旧 server 把 SHADOW 上行按 `MALFORMED_ENVELOPE` 进死信；旧 transport 把影子下行条目当指令处理，产生 `UNKNOWN_COMMAND` 死信。都是暂时的，升级完成后由重发清扫补发。
- V14 给共用的 InfluxDB `property` 表带来测点列 `powerLimit`（INT）与 `alarmThreshold`（DOUBLE）。部署到已有环境前确认没有其他产品以不同类型写这两个名字（同名测点全表必须同一类型）。

*演示*
- V14（演示租户、存在即跳过、不覆盖人工数据）：智能水表 `valve` 设为可写；光伏逆变器新增 `powerLimit`（INT 0～100 %）；变压器温控器新增 `alarmThreshold`（DOUBLE 60～120 ℃，1 位小数）；3 个产品各按设备 Key 倒序取 2 台预置期望值（version 1）。
- 模拟器订阅 `down/shadow`，每次连接后发 `get`，按版本应用，回应前随机延迟 200～800 毫秒，已应用版本只在内存；`powerLimit` < 10 回 `code = 3`「低于设备最小限值」；`alarmThreshold` 决定 `overTemp`（绕组温度 `oilTemp` 超过阈值，未设时按 100）。
- 间歇在线：有可写属性的产品按设备 Key 取最后 `SIM_INTERMITTENT_DEVICES_PER_PRODUCT` 台（缺省 1，0 关闭），每 10 分钟离线 2 分钟（按 Key 错开相位）。

#### 批量任务

**批量任务**（V0.4-A3，`2026-12-03-conduit-v0.4a3-batch-jobs-design.md`，也是 OTA、凭据轮换与后续配置灰度的任务中心；设备侧无新协议，`device-integration.md` 不变）

*任务与圈选*
- 四种类型：`SET_DESIRED`（批量设期望值，逐台调 A2）、`INVOKE_SERVICE`（批量调用服务，逐台调 A1）、V0.4-B 的 `ROTATE_SECRET`（批量在线轮换密钥，见「设备开通与凭据」）与 V0.4-C 的 `UPGRADE_FIRMWARE`（批量升级固件，见「OTA 固件升级」）。一个任务只针对一个产品。
- 圈选：产品 + 至多一个项目 / 站点 / 资产（资产含子资产），都不选 = 本租户该产品全部启用设备；只取调用者有 `device.command`（`ROTATE_SECRET` 为 `device.secret.rotate`）的设备，上限 1 万台，创建时快照进 `batch_job_item`，之后不变（不做动态组）。
- 创建即开始。参数：速率 1～100 台 / 秒（默认 10）、同时在途上限 1～1000（默认 100）、灰度首批台数（0 = 不灰度）、失败率阈值（默认 20 %，结束台数 ≥ 10 才判）、截止 1～72 小时（默认 24）。每租户最多 10 个 RUNNING / PAUSED 任务（创建时锁租户行串行化）。
- 状态 RUNNING / PAUSED（`MANUAL` / `CANARY` / `THRESHOLD` / `PERMISSION`，V0.4-C 加 `PACKAGE_DELETED`）→ COMPLETED / CANCELLED / EXPIRED；`CREATED` 只是创建事务内的数据库瞬态（创建即开始），界面不出现。取消、到期后已下发的设备**不撤回**，结果继续跟踪到 `deadline + 10 分钟`（`tracking-grace`），期满仍未定的记 UNKNOWN（`NO_RESULT` / `NOT_ACKED`）。
- 设备状态 PENDING / RUNNING / SUCCEEDED / FAILED / SKIPPED / UNKNOWN；结果取 A1 指令状态或 A2 确认版本：`INVOKE_SERVICE` 的 NOT_SENT / TIMED_OUT 先记 UNKNOWN，之后被改写为 SUCCEEDED / FAILED 时同步改写（`UPGRADE_FIRMWARE` 的可改写 UNKNOWN 只有原因 `TIMED_OUT` 一种，见「OTA 固件升级」）；`SET_DESIRED` 以「确认版本 ≥ 写入后的版本」为成功，设备拒绝版本 ≥ v 为 FAILED(`REJECTED`)。
- `SET_DESIRED` 对离线设备照常写入（`waiting_online`，不占在途名额，灰度不等它们）；`INVOKE_SERVICE` 开始前先批量读 Redis 在线状态，离线的不认领、不建指令、不耗令牌，只记 `DEVICE_OFFLINE` 推后 30 秒（`retry-offline`）再查；A1 返回 `DEVICE_OFFLINE` / `TOO_MANY_PENDING` 同样推后且退还令牌；到截止仍离线 SKIPPED(`OFFLINE_UNTIL_DEADLINE`)。取到期设备时从未推后过的排在前面（按 seq），推后重试的按到期先后排在后面，每轮在令牌数之外最多多看 100 台做离线检查：大量离线设备既不会占掉令牌，也不会挡住序号更大的在线设备（终审 C1）。
- 失败率 = 失败 / 样本，跳过不计，只统计上次「继续」之后结束的设备（`threshold_base_*` 基线）。样本按总量增量：`样本 = max((成功 + 失败 + 未知) − 三项基线之和, 0)`，`失败 = min(max(失败 − 失败基线, 0), 样本)`（`ThresholdSample.of`，执行器与任务视图共用）；UNKNOWN 继续之后被改写只在三项间挪动、不算新样本，继续后只有改写时不会立刻再暂停，改写确定的失败在有新样本后照计；「继续」后不再灰度暂停（`resumed_at`）。事后改写不回溯取消已发生的暂停。

*执行器*（`BatchJobRunner` + `BatchJobRound`，SmartLifecycle 守护线程，不用 `@EnableScheduling`；与 `ReplayRunner` 同一租约模式）
- `conduit.batch.*`：每 `poll` 2 秒以条件 UPDATE 认领租约为空或已过期的任务，活跃（RUNNING / PAUSED，上限 `max-jobs-per-instance` 50）与只需跟踪的终态任务（仍有 PENDING / RUNNING 设备或跟踪期内可改写的 UNKNOWN，上限 `max-tracking-jobs-per-instance` 500）**分别计数**，活跃优先，每类每轮最多 `claim-per-round` 4 个。原因：终态任务最长跟踪约 72 小时，共用名额会挡住新任务。
- 跟踪任务的认领条件：仍有 PENDING / RUNNING 设备，或类型有可改写的 UNKNOWN（`INVOKE_SERVICE`；`UPGRADE_FIRMWARE` 只算原因 `TIMED_OUT` 的）且仍在跟踪期内。
- 活跃任务每 `tick` 1 秒一轮，跟踪任务每 `poll` 2 秒一轮；租约 30 秒、独立心跳 10 秒续期，续期失败立即停手不收尾；`heartbeat` 须小于 `lease`，`stale-claim`（60 秒）须大于 `lease`，否则启动失败。租约按应用时钟，多台主机须时钟同步。
- 一轮：过期 → 取消 / 过期任务收尾 PENDING → 补回 → 结果跟踪（每轮最多 500 台）→ 执行身份检查 → 阈值 / 灰度 → 令牌桶限速开始新设备 → 完成判定。令牌只由真正调了 A1 / A2 的设备消耗：预检结论、离线推后、A1 返回离线 / 指令已满、调用被拒、认领落空都退还；在线状态读失败时本轮不开始 `INVOKE_SERVICE` 设备（WARN 每分钟最多一条）。开始新设备前先预检（删除 / 停用 / 无权 / 服务或属性已变），再以条件 UPDATE 把设备记录置为 RUNNING 后才调 A1 / A2。
- 全租户限速 `max-rate-per-tenant`（50 台 / 秒）**只按本机持有的该租户任务按比例分配**，不跨实例精确限速，分散在多个实例时合计最多 `实例数 × 上限`。
- 保留：终态任务及设备记录保留 90 天（`retention`），每天清理一次。

*不重复执行*
- 设备认领是条件 UPDATE；「RUNNING 无 `ref_id`」超过 `stale-claim` 后由新持有者补回：`INVOKE_SERVICE` 按 `device_command.batch_job_id` 找指令，`SET_DESIRED` 按影子条目的 `batchJobId` 找版本，找不到才退回 PENDING 重做。
- **租约栅栏**（`BatchLeaseFence`）：A1 插入指令、A2 写期望值的事务在锁设备行 / 影子行**之前**先以 `lease_owner = ? and lease_until > now` 锁任务行，0 行回滚、不建指令 / 不写期望值。锁顺序固定为任务行 → 设备行 / 影子行（与执行器其他事务一致，不得反向）。不重复的保证来自栅栏，`stale-claim` 只决定多久之后去查。单设备接口不经栅栏。

*权限*
- 新权限点 `batch.read`（所有内置角色）与 `batch.manage`（TENANT_OWNER、TENANT_ADMIN、PROJECT_ADMIN；OPERATOR 没有）。内置角色权限只在代码目录里，V15 不写授予行。
- 创建要求 `batch.manage` 覆盖圈选范围（全租户须租户级，越界 404）；任务范围 = 圈选范围（`scope_project_id` / `scope_site_id`）：列表在 SQL 中按范围过滤，详情与控制取出任务后在 Java 中按任务范围检查（读要 `batch.read`、控制要 `batch.manage`），范围外 404；控制成功后直接返回任务视图，只有 `batch.manage` 没有 `batch.read` 的自定义角色也得到 200 与视图；设备明细只列有 `device.read` 的设备。shadow 模式按旧路径矩阵（租户管理员可管理，只读可看），两种模式都测。
- 后台以「执行身份」（创建人；他人「继续」后改为继续者；代入创建的为该平台管理员）经 `AuthorizationContext` 调 A1 / A2。每轮检查：账号 / 租户停用、`read-only`、enforce 下已无 `batch.manage`、shadow 下已非租户管理员 → PAUSED(`PERMISSION`)；enforce 下对某台设备已无 `device.command` → 该台 SKIPPED(`PERMISSION_REVOKED`)。

*接口*（`/api/v1/batch-jobs`）
- `POST` 创建（201）、`POST /preview` 预览（匹配台数与前 20 台）、`GET` 列表（状态 / 类型 / 产品筛选）、`GET /{id}`、`GET /{id}/items`、`POST /{id}/pause|resume|cancel`；`target` 可填 `{"fromJobId","states"}` 对失败 / 未知设备新建任务（沿用来源任务范围、产品须一致）。圈选对象可填 id 或编码。
- 校验顺序：字段 400 → 产品 404 → 载荷 400（`PROPERTY_NOT_WRITABLE`、`TOO_MANY_PROPERTIES`、`SHADOW_TOO_LARGE`、`SERVICE_NOT_FOUND`、`INVALID_PAYLOAD`；不允许清除）→ 圈选对象 400 / 404 → `NO_TARGET_DEVICES` → `TOO_MANY_TARGETS`（计数与实际取到的台数各判一次）→ `TOO_MANY_ACTIVE_JOBS` 409；状态冲突 409 `JOB_STATE_CONFLICT`。
- 创建与预览的请求体严格读取（`BatchRequestReader`）：顶层与 `target` 内出现未声明的字段 400 `UNKNOWN_FIELD`，类型不符 400 `INVALID_REQUEST`。原因：全局 ObjectMapper 忽略未知字段，拼错的圈选字段会静默变成全租户圈选。
- 取消：有存活执行者时只置 CANCELLED、由执行者收尾 PENDING；没有存活执行者时接口直接把 PENDING 记为 SKIPPED(`CANCELLED`)，RUNNING 设备保留给下一个认领者跟踪。
- 任务视图含 `permissions`（enforce）、`waitingOnline`（仅灰度暂停时计算）与 `thresholdSample {finished, failed}`（自上次继续起，与阈值判断同口径）。
- 每个任务 / 创建 / 暂停 / 继续 / 取消 / 到期 / 补回各记一行 INFO，不记载荷与期望值。

*界面*
- 菜单「设备管理 → 批量任务」（`/batch-jobs`、`/batch-jobs/new`、`/batch-jobs/:id`，`requires: 'batchRead'`）；设备列表与产品详情有「新建批量任务」入口，只带产品，范围在向导里选。
- 向导三步：选设备（范围为「全部 / 项目 / 站点 / 资产」单选 + 下拉，实时预览台数）→ 设内容（可写属性与值，或服务与参数；取值控件 `ParamField`）→ 执行方式。灰度台数不小于设备数视为不灰度。详情每 3 秒轮询至终态；灰度 / 阈值暂停显示说明与「继续」；只读身份隐藏写操作。
- `ParamField` 与 A1 `CommandPanel` / A2 `ShadowPanel` 的内联取值控件是两份，改一处须同步另一处（后续可抽成共用组件）。

*部署*
- Flyway V15：`batch_job`、`batch_job_item`、`device_command.batch_job_id`、`created_by_name` 加长到 64，另含演示任务。
- **升级顺序**：全部 server 实例升级完成之前不要创建批量任务（旧实例不认识任务，且 A1 / A2 行上的新列只有新版会写）。**一旦创建过批量任务，不得回滚到 V15 之前的 server**：影子期望值条目带 `batchJobId`，旧版解析会失败；回滚前须先确认没有批量任务写过 A1 / A2 数据。
- 运行时：`conduit.batch.executor.enabled=false` 可让某实例不认领、不执行（接口照常）；执行器不涉及 transport，无需改动与重建。

*已知限制*（终审裁定保留，详见测试报告）
- 全租户限速只按本机分配（见上）。
- V15 的演示任务 `finished_at` 为迁移时刻减 2 天，长期运行的演示环境约 88 天后被保留期清理删除，不会重建。
- 租约 owner 按进程生成、不是每次认领生成：同一进程「旧调用停顿 → 他人接手又失去 → 本进程再认领」时栅栏区分不了前一次持有，可能多下发一份；触发条件极苛刻。
- 含可改写 UNKNOWN 的已结束 `INVOKE_SERVICE` 任务会被一直持有、每 2 秒扫描，直到跟踪期结束（最长约 72 小时），指令已被删除的 UNKNOWN 设备同样如此。
- `fromJobId` 不按来源任务范围复核已移动的设备（仍受调用者 `device.command` 约束）；预检与调用之间设备移出范围记为 `DEVICE_DELETED` 而非 `PERMISSION_REVOKED`；`waiting_online` 设上后不清除（在途上限可能被略微超过，灰度说明台数偏大）；`batch_job` 无 `(tenant_id, product_id)` 索引。

*演示*
- V15 为演示租户（西北新能源）预置已完成示例任务「光伏逆变器限值 80 %」（`SET_DESIRED`，10 台，9 成功 1 未知）；存在即跳过，不覆盖人工数据。
- 动态现象由既有模拟器产生：`powerLimit = 80` 在线成功、间歇在线设备上线后成功；`powerLimit = 5` 被模拟器拒绝并触发阈值暂停；水表 `selfTest` 回 `code = 2` 触发阈值暂停；`setValve` 在线成功、离线等待；灰度 10 % 首批后暂停待人工继续。

#### 设备开通与凭据

**设备开通与凭据**（V0.4-B，`2026-12-04-conduit-v0.4b-device-provisioning-design.md`，接入说明见 `docs/guides/zh/device-integration.md` 第 2、8 节）

*批量导入*
- `POST /api/v1/device-imports`（multipart：`productKey`、`file` ≤ 1 MiB、`dryRun` 缺省 `true`）。不放在 `/devices/` 下，避免与 `/devices/{deviceKey}` 路由和权限网关路径规则冲突。权限 `device.manage`（网关登记，无权 403）；enforce 下逐行检查目标站点，站点不存在与无权报同一句「站点不存在或无权限」。
- CSV（自写解析器）：UTF-8 可带 BOM，RFC 4180，空行跳过；表头不区分大小写，列 `name`（必填，≤ 128）/ `siteCode`（空 = 默认站点）/ `assetCode`（须属于该站点）/ `deviceKey`（空 = 平台生成）/ `gatewayKey`（可选，V0.4-D，见「网关与子设备」）。未知列 400 `UNKNOWN_COLUMN`（拼错的列会被静默丢掉）、缺 `name` 400 `MISSING_COLUMN`、数据行 1～1000（`TOO_MANY_ROWS` / `EMPTY_FILE`）、非法 UTF-8 或结构错误 `INVALID_CSV`（带行号）、超限 `FILE_TOO_LARGE`；名称含控制字符是行错误。
- 全部行校验完才返回 `{total, valid, errors:[{row, column, message}], preview}`（行号按文件行，表头为第 1 行，预览前 20 行）。提交时有任一行错误整批不建（400 `IMPORT_INVALID`，带同样的行错误）；否则一个事务创建，201 带每台的明文密钥，只出现这一次。提交时撞唯一约束整批回滚，409 `DEVICE_KEY_CONFLICT`；`gatewayKey` 指向的网关被并发删除 409 `GATEWAY_NOT_FOUND`。
- 跨租户占用在校验阶段查（预览与提交都做，提交时在事务外）：`tenant.system.DeviceKeyLookupMapper` 经 `callAsSystem("device-import-key-check")`，只报「设备 Key 已被占用」、不透露租户；提交事务已绑定租户、不能进系统模式，事务内只复查保留表与本租户，其余靠唯一约束。
- 上传上限：业务上限 1 MiB；Spring multipart 全局 65MB / 66MB（V0.4-C 为固件上传放大，见「OTA 固件升级」）；web 镜像 nginx 对该路径 `client_max_body_size 2m`，比业务上限大一档，1 MiB～2 MB 由 server 返回中文 400 `FILE_TOO_LARGE` 而不是网关 413。一次导入记一行 INFO（产品、条数、操作人），不记密钥与行内容。
- 界面：设备列表「批量导入」（`device.manage`）→ 选产品、下载模板（表头 + 两行中文示例）、选文件自动预览 →「导入 N 台」；成功后浏览器自动下载 `设备密钥-<产品名>-<yyyyMMddHHmmss>.csv`（`utils/keysCsv`：BOM、CRLF、RFC 4180，以 `=` `+` `-` `@` 制表符、回车开头的单元格前加单引号防公式注入），可「再次下载」，关闭前确认「密钥只显示这一次，关闭后无法再查看」。CSV 只在浏览器内生成。

*deviceKey 规则*
- 自定义 Key（如出厂序列号）`^[A-Za-z0-9][A-Za-z0-9_.-]{3,31}$`，不得以 `conduit` 开头（不区分大小写，transport 的 clientId 前缀），全平台唯一（`device_key` 同时是 MQTT 用户名与 clientId），且不在保留表 `device_key_tombstone`。
- 平台生成 Key 时避开保留表与**当前租户可见**的设备；与其他租户的设备撞上 16 位随机 Key 时由唯一约束兜底，创建返回罕见的 409（已接受）。
- `device_key_tombstone`（`device_key` 主键、原 `tenant_id`、`retired_at`、`deleted_at`）是平台级表，列入 `TENANT_FREE_TABLES`。删除退役设备时写入，新建、导入都拒绝其中的 Key，退役设备的 Key 永不复用。

*在线轮换：原理与存储*
- 平台生成新密钥（32 位），只存哈希，作为设备行上的**待生效密钥**（`pending_secret_hash` / `_salt` / `pending_rotation_id`，三者同空同不空）；旧密钥继续有效。设备用新密钥第一次鉴权成功即**提升**为当前密钥，旧密钥失效，轮换完成；`secret_updated_at` 记当前密钥生效时刻（创建、导入、重置、提升时写，V16 对已有设备回填为 `created_at`）。
- 新密钥用当前密钥哈希派生的对称密钥加密下发：`key = SHA-256("conduit-credential-v1:" + 当前哈希)`，AES-256-GCM（随机 12 字节 nonce，AAD = `deviceKey|轮换 id`），算法标识 `A256GCM-SHA256-v1`（`CredentialCipher`；设备侧参考实现为模拟器的 `CredentialDecryptor`）。Redis 下行流只有密文，只拿到 Redis 的人解不开；能读 PostgreSQL 的人能解（他也能直接读哈希）。
- `device_credential_rotation`（`r-` + ULID，`(tenant_id, device_id)` 组合外键、随设备级联删除，`batch_job_id` 可空）：PENDING → ACKED → COMPLETED，或 REJECTED / EXPIRED / CANCELLED / SUPERSEDED；部分唯一索引保证每台设备最多一个 PENDING / ACKED。原因码 `DISPATCH_FAILED` / `RESET` / `RETIRED` / `DISABLED` / `NO_ACK` / `NO_RECONNECT`，人工取消为 null。保留 90 天。
- 锁顺序：凡同时改设备行与轮换行的操作一律先锁设备行再改轮换行；批量路径为任务行 → 设备行 → 轮换行。重置密钥、停用、退役都在同一事务结束进行中的轮换（CANCELLED，原因 `RESET` / `DISABLED` / `RETIRED`）并清待生效列。

*在线轮换：协议*（`down/credential` / `up/credential`）
- 下发 QoS 1、MQTT 过期 60 秒：`{"id","alg","salt","nonce","ciphertext","ts","expiresAt"}`。下行条目种类 `CREDENTIAL`，与 SHADOW 相同：transport 发布到 `down/credential` 后直接 ack，不写发送报告（发布成功、无订阅者、已过期都 ack）。
- 确认 `up/credential`（`MessageType.CREDENTIAL_ACK`）`{"id","code","message"}`：`id` 1～64 字符、`code` 整数、`message` ≤ 256，都不得含 NUL；不合法进死信 `INVALID_CREDENTIAL_ACK`，按租户 + 设备 + id 找不到进 `UNKNOWN_ROTATION`。只改 PENDING：0 → ACKED，非 0 → REJECTED（清待生效列）；重复或迟到确认不改字段。流水线中与指令、影子消息同位置：先写本批属性并 ack，再处理；可恢复错误不 ack、等认领重投。
- 设备侧：保存新密钥（不删旧密钥）→ 回确认 → 用新密钥重连，被拒回退旧密钥、每 60 秒最多再试一次直到 `expiresAt`；按 id 去重；用新密钥连上才删旧密钥。

*在线轮换：鉴权与提升*
- 身份缓存键 `conduit:auth:v2:{deviceKey}`（TTL 5 分钟），**只存校验值** `v = hex(SHA-256(哈希))`（当前与待生效各一）、盐、待生效轮换 id 与设备 id，从不存哈希（哈希是派生加密密钥的输入）。新版不读旧键 `conduit:auth:{deviceKey}`，清缓存时新旧两个键一并删除；新键里出现旧格式条目按未命中回源重建。
- 鉴权顺序：不存在 → 已退役（`device_retired`）→ 停用 → 租户停用 → 当前校验值 → 待生效校验值。待生效匹配时才提升：`tenant.system.CredentialPromotionMapper` 经 `callAsSystem("credential-promote")`（每次进入一行 INFO，每次轮换通常只一次）在事务中按可信 `tenant_id` + `deviceKey` 锁设备行，复核轮换 id、库中待生效哈希与 `expires_at > now`（过期未清扫的待生效密钥等同错误口令），才写为当前、清待生效列、轮换 COMPLETED，提交后清缓存、放行（`device_pending_secret`）。
- 锁住后已不匹配：口令等于库中当前密钥则放行（别的连接刚提升），否则拒绝 `wrong_secret` 并清缓存。**提升路径从不仅凭缓存放行**；数据库不可用时拒绝（记 WARN），设备按协议回退旧密钥。随机错口令只比校验值、不触库。

*在线轮换：发起、取消与过期*
- `POST /api/v1/devices/{deviceKey}/credential-rotations`（`device.secret.rotate`）：范围外 404 → 已退役 409 `DEVICE_RETIRED` → 停用 409 `DEVICE_DISABLED` → 不在线 409 `DEVICE_OFFLINE` → 经网关在线 409 `SUB_DEVICE_VIA_GATEWAY`（V0.4-D）→ 锁设备行、把进行中的轮换记为 SUPERSEDED → 写待生效列、插入 PENDING（`expires_at = now + rotation-ttl`）→ 提交后**先清身份缓存、再写下行流**（否则设备用新密钥重连会被旧缓存拒绝）。
- 清缓存或写下行流失败：平台不存新密钥明文、无法重发，同一请求把该轮换改为 CANCELLED(`DISPATCH_FAILED`)、按轮换 id 清待生效列，返回 503 `CREDENTIAL_DISPATCH_FAILED`。每次发起记一行 INFO（轮换 id、设备、操作人）。
- `POST …/{id}/cancel`（`device.secret.rotate`）只对 PENDING / ACKED，否则 409 `ROTATION_STATE_CONFLICT`，原因留空；`GET …?page&size`（`device.read`）按时间倒序，视图不含任何密钥材料。设备视图增加 `secretUpdatedAt` 与 `activeRotation`（id、state、expiresAt），列表按页一次查询。
- 确认超时 `ack-timeout`（默认 2 分钟）：PENDING 没收到确认 → EXPIRED(`NO_ACK`)。原因：凭据条目不写发送报告，设备不支持协议时平台无从得知，不设短超时批量任务的在途名额会被占满 24 小时。ACKED 到 `expires_at` 仍没用新密钥连上 → EXPIRED(`NO_RECONNECT`)。
- 清扫 `CredentialRotationSweeper`（守护线程，`callAsSystemQuietly("credential-sweep")`，跨租户 Mapper 在 `tenant.system`）：每轮最多 `sweep-batch` 条到期的 PENDING（超过确认超时或已过 `expires_at`，均记 `NO_ACK`）/ ACKED（已过 `expires_at`），逐条独立事务按锁顺序锁设备行、条件 UPDATE 置 EXPIRED，只在 `pending_rotation_id` 仍是该轮换时清待生效列，提交后清缓存；有改动时记一行 INFO（条数）。每天删 90 天前的终态记录。多实例并行安全。
- 配置 `conduit.credential.*`：`rotation-ttl` 24h、`ack-timeout` 2m、`sweep-interval` 10s、`sweep-batch` 500、`retention` 90d。

*退役*
- `POST /api/v1/devices/{deviceKey}/retire`（`device.manage`）：任何非 RETIRED 状态可退役，已退役 409 `DEVICE_RETIRED`。同一事务锁设备行，`status = RETIRED`、当前密钥哈希改为不可匹配的占位值、清待生效列、进行中的轮换 CANCELLED(`RETIRED`)、写 `retired_at` / `retired_by_name`；提交后清身份缓存与在线状态，记一行 INFO。
- 不可逆：`PUT /devices/{key}` 改状态、重置密钥、指令、影子写入、轮换对退役设备一律 409 `DEVICE_RETIRED`（退役先于停用判断）；批量任务预检 SKIPPED(`DEVICE_RETIRED`)，圈选只取 ENABLED。读接口不受影响；设备列表 `status` 筛选增加 `RETIRED`。
- 随后断开它的 MQTT 连接（见「断开设备」）；没能断开时，之后的上报按停用设备进死信 `DEVICE_DISABLED`，下一次连接被拒（`device_retired`）。
- 退役设备仍可删除（否则会永久挡住删除产品与租户），Key 写入保留表。首页总览 `DeviceStats` 未改：退役设备计入设备总数，不计入启用数。

*批量轮换*（A3 第三种类型 `ROTATE_SECRET`）
- 载荷为空对象；圈选、灰度、速率、阈值、截止、暂停 / 继续 / 取消同 A3。A3 中按类型二分的分支（预检、调用、补回、跟踪、圈选权限点、界面文案）全部改为穷举 `switch`，新类型不得落入默认分支。
- 圈选与执行身份要求每台设备的 `device.secret.rotate`（另两种为 `device.command`）；`PreviewRequest` 增加 `type`（缺省 `SET_DESIRED`，严格读取白名单同步加入），决定圈选用哪个权限点。V16 先删再建 `ck_batch_job_type`。
- 预检：删除 → 退役 SKIPPED(`DEVICE_RETIRED`) → 停用 → 无权。离线处理同 `INVOKE_SERVICE`（只读在线状态、不认领、不耗令牌、推后重试，截止仍离线 SKIPPED）；调用返回 `DEVICE_OFFLINE` 推后并退还令牌，`CREDENTIAL_DISPATCH_FAILED` 记 FAILED(`DISPATCH_FAILED`)。经 `BatchContext` 走单台发起逻辑，租约栅栏在同一事务、先锁任务行，轮换记 `batch_job_id`。
- 结果：COMPLETED → SUCCEEDED；REJECTED → FAILED(`REJECTED`)；EXPIRED(`NO_ACK`) → FAILED(`NO_ACK`)（设备没回应协议，计入失败率）；其他 EXPIRED → UNKNOWN(`EXPIRED`)；CANCELLED / SUPERSEDED → UNKNOWN（原因取轮换原因，没有时取状态）。轮换有效期取 `min(rotation-ttl, 任务跟踪截止)`，任务结束后不留悬空的待生效密钥。补回按 `device_credential_rotation.batch_job_id` 找本任务的轮换。

*权限与界面*
- 不新增权限点：导入与退役 `device.manage`，轮换 `device.secret.rotate`，查询 `device.read`，批量轮换 `batch.manage` + 执行身份 `device.secret.rotate`。OPERATOR 可单台轮换，但没有 `batch.manage`。enforce 下缺 `device.secret.rotate` 或范围外一律 404（与 A1 / A2 一致）；shadow 模式按旧路径矩阵，只读用户的写操作 403。
- 设备详情「凭据」标签（`?tab=credential`，`CredentialPanel`）：当前密钥生效时间、进行中的轮换与剩余有效期；「在线轮换」（确认框写明新旧并存、需设备支持协议、不能用于已泄露的密钥；离线禁用并提示）、「取消轮换」、「重置密钥」（从设备列表行内移到此处，确认框写明旧密钥立即失效、新密钥须线下写入）；轮换记录分页 10 条、七种状态中文，有进行中的轮换时每 5 秒刷新。只读身份隐藏全部操作。
- 设备详情头部「更多 → 退役」（`device.manage`），确认框须输入 deviceKey，写明「不可撤销；设备将无法接入，记录与历史数据保留」；退役设备顶部常驻提示条，编辑、控制、影子、凭据写操作与「更多」全部隐藏。设备列表状态列与筛选增加「已退役」（灰色描边标签），退役行不显示启用 / 禁用。
- 批量任务向导第三种类型「批量轮换密钥」：第二步无内容表单，显示协议要求提示；明细原因中文化（`EXPIRED` 过期未完成、`REJECTED` 设备拒绝、`DISPATCH_FAILED` 下发失败、`DEVICE_RETIRED` 设备已退役、`NO_ACK` 设备未确认新密钥），明细链到设备详情「凭据」标签。

*部署*
- Flyway V16 只含表结构（`device` 新列、`device_credential_rotation`、`device_key_tombstone`、`ck_batch_job_type`）；V17 为演示数据。
- **先升级 transport，再升级 server**：滚动期间旧 transport 对不认识的条目种类记 ERROR 后 ack 跳过，旧 server 把 `up/credential` 按 `MALFORMED_ENVELOPE` 进死信，只影响升级窗口内发起的轮换（确认超时后过期，重新发起即可）。全部 server 升级完成**并再等约 5 分钟**（身份缓存 TTL）后才发起轮换或创建批量轮换任务：旧 server 的鉴权不认识待生效密钥；且旧格式缓存键含密钥哈希（下发密文的派生输入），最后一个旧 server 停止后最长再存活 5 分钟，其间发起的轮换可被只拿到 Redis 的人解开。
- 新旧 server 混跑窗口：旧实例清缓存只删旧键，新实例的缓存最长过时一个 TTL（5 分钟，例如在旧实例上停用设备后新实例仍按缓存放行）；升级时尽快完成全部 server。
- 回滚：回滚到 V16 之前的 server 时，**先处理进行中的轮换**：回滚前在新版取消全部进行中的轮换；若已无法在新版操作，则在回滚后、重新升级前由运维对 PostgreSQL 主库执行清理（两条语句放在同一事务）：`update device_credential_rotation set state = 'CANCELLED', reason = 'ROLLBACK', completed_at = now() where state in ('PENDING', 'ACKED');` 与 `update device set pending_secret_hash = null, pending_secret_salt = null, pending_rotation_id = null where pending_rotation_id is not null;`。原因：旧版「重置密钥」不清待生效列，重新升级后泄露的旧密钥持有者可解出待生效密钥并抢先提升。回滚窗口内不要在旧版上启用、重置或删除已退役设备：旧版不认识 `RETIRED`，可被改回 `ENABLED` 并重置出可匹配的哈希（退役设备复活），旧版删除退役设备也不写保留表，Key 之后可被复用。已完成的轮换不受影响。

*已知限制*
- 在线轮换不能用于已泄露的密钥（持有旧密钥的人也能解出新密钥并抢先提升），只能重置密钥（立即吊销、线下交付）。
- 提升或重置后，若另一个请求恰好在清缓存的同一时刻回填身份缓存，旧密钥最长可在一个缓存 TTL（5 分钟）内仍被接受；窗口极窄、需并发未命中，与原有重置密钥的模式相同。
- 平台不保存新密钥明文，不自动重发；下发失败直接作废（503），网络抖动时需重新发起。设备保存新密钥后又丢失，只能等轮换过期或人工取消，期间旧密钥仍可用。
- 单台新建设备时名称含 NUL 等控制字符返回通用 409（数据库拒绝存储，国际化 A 起带 `code` = `CONFLICT`「操作与现有数据冲突」，没有专门的码；导入已按行错误拒绝），记入 `docs/backlog.md`。
- V17 的批量轮换示例任务 `finished_at` 为迁移时刻减 2 天，与 V15 的示例任务一样约 88 天后被保留期清理，不会重建。

*演示*
- V17（只在 4 个演示租户、存在即跳过、不覆盖人工数据）：每个演示租户 1 台「已退役演示设备」（固定 Key `demo-retired-<租户编码>`，截断到 32 位；挂在该租户 id 最小的 V4 演示产品下），带一条 CANCELLED(`RETIRED`) 轮换记录；西北新能源一个已完成的批量轮换示例任务「逆变器季度轮换密钥」（`ROTATE_SECRET`，5 台，4 成功 1 设备拒绝），轮换记录齐全。
- 模拟器订阅 `down/credential`，按协议解密、内存中保存新旧密钥、回确认（随机延迟 200～800 毫秒）、用新密钥重连，失败回退旧密钥，按 id 去重；光伏逆变器按设备 Key 排序的第一台始终回 `code = 1`「设备不支持在线轮换」。重启时照旧经平台管理员重置密钥。
- 导入：`deploy/demo/import-demo.csv`（西北新能源，10 行，文件第 8 行的资产编码故意不属于其站点），预览显示该行错误，删掉即可导入。
- 预期现象：单台在线轮换 1～2 秒内「已完成」，设备短暂重连后继续上报；对那台逆变器轮换显示「设备拒绝」；离线设备「在线轮换」禁用；批量轮换灰度 10 % 首批后暂停；退役后设备下次重连被拒、详情可查历史。

#### OTA 固件升级

**OTA 固件升级**（V0.4-C，`2026-12-04-conduit-v0.4c-ota-design.md`，接入说明见 `docs/guides/zh/device-integration.md` 第 9 节）

*固件包*
- `ota_package`（带 `tenant_id`、`(tenant_id, product_id)` 组合外键，唯一 `(product_id, version)`）存元数据与 SHA-256；`ota_package_chunk` 按 1 MiB 分块（`seq` 从 0，最后一块可更小）存文件，包删除级联。两张表都受租户拦截器过滤。原因：分布式部署三台 server 都要能下载，存 PostgreSQL 无需共享卷、随备份与复制（spec 13.1）；代价是数据库体积，单包上限 64 MiB，大文件与海量并发下载留到对象存储（V0.8）。
- 版本 `^[0-9A-Za-z][0-9A-Za-z._+-]{0,31}$`（包与设备上报共用）；平台不比较大小，允许降级；对已上报为目标版本的设备单台 409 `ALREADY_AT_VERSION`、批量 SKIPPED。
- 接口 `/api/v1/products/{productKey}/firmware`：`POST` multipart 上传（`product.manage`；产品 404 → 字段 400 → 版本重复 409 `PACKAGE_VERSION_EXISTS` → 超限 / 空文件 400 `FILE_TOO_LARGE` / `EMPTY_FILE` → 校验值不符 400 `CHECKSUM_MISMATCH`），一个事务内边读边按块写入、累加 SHA-256，不整文件进内存；`GET` 分页（`product.read`）；`DELETE /{id}`（`product.manage`，被 NOTIFIED / IN_PROGRESS 升级引用 409 `PACKAGE_IN_USE`，删除与发起升级以 `for update` / `for share` 锁包行互斥；已结束的升级保留目标版本、`package_id` 置空）。签名与算法只保存、原样转发，平台不验签。
- **选中即上传**（2026-12-07，`2026-12-07-conduit-ota-staged-upload-design.md`）：界面选中文件即 `POST …/firmware/staging`（只收文件，`product.manage`；产品 404 → 缺文件 400 → 超限 / 空文件 400），建 `state = STAGED`、无版本的包并按块写入；保存为 JSON `POST …/firmware` `{stagingId, version, sha256, sign, signAlg, description}`（字段 400 → 版本重复 409 → `for update` 锁暂存行，不存在 / 已保存 / 他产品 404 `STAGING_NOT_FOUND` → 校验值不符 400，暂存保留），只把该行改为 `READY`、上传时刻改为保存时刻，不复制内容；`DELETE …/staging/{id}` 删除暂存。`STAGED` 包对列表、选包（单台与批量）、按版本查重、删除接口都不可见。超过 `staging-ttl`（24h）未保存的由 OTA 清扫删除。原有一次性 multipart `POST`（带 `version` 与 `file`）保留，按 `Content-Type` 分派。Flyway V20 只含表结构（`state` 列、`version` 可空、两条 check、暂存部分索引）。
- 上传上限：Spring multipart `max-file-size` 65MB、`max-request-size` 66MB（批量导入仍由业务校验 1 MiB 上限）；web 镜像 nginx 对 `~ ^/api/v1/products/[^/]+/firmware(/staging)?$` 设 `client_max_body_size 70m`、`proxy_request_buffering off`（导入路径仍为 2m），超限由 server 返回中文 400。

*单台升级*
- `device` 加 `firmware_version` / `firmware_changed_at`（版本**变化**时才写）；`device_ota_upgrade`（`u-` + ULID，`(tenant_id, device_id)` 组合外键随设备级联删除，`batch_job_id` 可空）：NOTIFIED → IN_PROGRESS → SUCCEEDED，或 FAILED / TIMED_OUT / CANCELLED；部分唯一索引保证每台设备最多一个 NOTIFIED / IN_PROGRESS。原因码 `SUPERSEDED` / `RETIRED` / `DISABLED` / `DISPATCH_FAILED` / `NO_ACK` / `NO_RESULT`，人工取消为 null。保留 90 天。
- 发起 `POST /api/v1/devices/{deviceKey}/ota-upgrades` `{packageId, timeoutMinutes}`（`device.command`）：范围外 404 → 缺包 id 400（字段校验先于状态）→ 未配置下载地址 503 `OTA_NOT_CONFIGURED` → 退役 409 → 停用 409 → 离线 409 `DEVICE_OFFLINE` → 经网关在线 409 `SUB_DEVICE_VIA_GATEWAY`（V0.4-D）→ 包 404 `PACKAGE_NOT_FOUND` → 已是目标版本 409 → 有效期不在 5～1440 分钟（默认 60）400 → 锁设备行、锁包行（`for share`）、把进行中的升级记为 CANCELLED(`SUPERSEDED`) → 32 字节随机令牌（Base64URL 下发，库里只存 SHA-256）、插入 NOTIFIED → 提交后写下行流（种类 OTA）。写流失败同一请求作废为 CANCELLED(`DISPATCH_FAILED`)，503 `OTA_DISPATCH_FAILED`（数据库只存令牌哈希，平台不能重发同一通知）。
- 取消 `POST …/{id}/cancel`（`device.command`）只对进行中的升级，否则 409 `UPGRADE_STATE_CONFLICT`；令牌随之失效，**不撤回设备上已开始的安装**。查询 `GET …?page&size`（`device.read`），视图不含令牌。设备视图增加 `firmwareVersion`、`firmwareChangedAt`、`activeUpgrade`，列表按页一次查询。
- 退役、停用在各自事务内锁设备行后把进行中的升级 CANCELLED(`RETIRED` / `DISABLED`)；重置密钥不影响升级。锁顺序：设备行 → 包行 → 升级行；批量为任务行 → 设备行 → 包行 → 升级行。

*协议与下载*（`down/ota` / `up/ota`）
- 通知 QoS 1、MQTT 过期 60 秒，字段顺序 `id, version, url, token, size, sha256, sign, signAlg, ts, expiresAt`；`url = download-base-url（去末尾 /）+ /api/v1/ota/download/{id}`。transport 发布后直接 ack，不写发送报告（同 SHADOW / CREDENTIAL）；payload 含令牌，禁止写日志。**数据库只存令牌哈希；下行流 `conduit:stream:down` 的条目含明文令牌、保存到被 MAXLEN 修剪为止**，能读 Redis 的人可在升级有效期内下载该固件。
- 下载 `GET /api/v1/ota/download/{id}`（SecurityConfig `permitAll`，不经 JWT 与权限网关）：`Authorization: Bearer <token>`；经 `tenant.system.OtaDownloadMapper` 以 `callAsSystem("ota-download")` 查升级与租户，常量时间比较令牌哈希，令牌错 / 升级非 NOTIFIED·IN_PROGRESS / 已过 `expires_at` / 设备非 ENABLED / 租户非 ACTIVE 一律 404；再在该租户上下文中按块流式写出。单段 Range 206 + `Content-Range`，无 Range 或多段 200 全文件，越界 416；`ETag` 为 `"<sha256>"`。**下载是同步写响应**：每个并发下载占一个 Tomcat 线程（异步请求超时会切断慢速的大文件下载）。开始写出后的任何意外错误（块缺失、读库失败等，客户端断开除外）记 ERROR 并中断连接，不交给全局异常处理器（不在固件内容后追加错误 JSON）。日志中的 id / Range 截断到 64 字符并替换控制字符。
- 上报 `up/ota`：`{"method":"inform","version"}` 每次连上后发；`{"method":"progress","id","step","percent","code","message"}`，`step ∈ {DOWNLOADING, VERIFYING, INSTALLING, FAILED}`，`FAILED` 时 `code` 非 0。不合法进死信 `INVALID_OTA`，找不到升级进 `UNKNOWN_UPGRADE`；没有业务回执。**以 `inform` 的版本等于目标版本判成功**，不以设备自报安装完成为准。

*流水线与清扫*
- `MessageType.OTA` 与指令、影子、凭据消息同位置：先写本批属性并 ack 再处理；可恢复错误不 ack、等认领重投。
- `inform` 按批、按租户处理：每租户一条语句只更新版本确实变化的设备，再一条查询取本批 `inform` 设备中有 NOTIFIED / IN_PROGRESS / TIMED_OUT（`late_result = false`，且是该设备最新一次升级：之后又发起过升级的旧 TIMED_OUT 不改写，上报的版本可能来自后一次）升级的，版本等于目标 → SUCCEEDED（TIMED_OUT 改写时置 `late_result`、记 WARN）。每租户每批固定两条语句，集中重连时不逐台写库。
- `progress` 只改进行中的升级：非 FAILED → IN_PROGRESS（`percent` 不回退，同 step 重复报文幂等）；FAILED → FAILED（记设备 code / message）。带源状态条件的乐观 UPDATE，最多 5 轮。
- 清扫 `OtaUpgradeSweeper`（守护线程，`callAsSystemQuietly("ota-sweep")`，跨租户 Mapper 在 `tenant.system`）：每 10 秒，NOTIFIED 超过 `ack-timeout`（2 分钟）没有进度 → TIMED_OUT(`NO_ACK`)；进行中已过 `expires_at` → TIMED_OUT(`NO_RESULT`)；删除超过 `staging-ttl` 未保存的暂存固件包（每轮最多 `sweep-batch` 个）；每天删 90 天前的终态记录；有改动时一行 INFO。多实例并行安全。
- 配置 `conduit.ota.*`：`download-base-url`（为空时单台发起与批量升级的创建 / 预览都 503 `OTA_NOT_CONFIGURED`，启动不失败）、`ack-timeout` 2m、`sweep-interval` 10s、`sweep-batch` 500、`retention` 90d、`max-package-bytes` 64MiB、`staging-ttl` 24h；时长与数值非正启动失败。部署变量 `CONDUIT_OTA_DOWNLOAD_BASE_URL` 必须是**设备能访问的 web 入口**（独立部署为本机 web 端口；拆分部署为应用主机而非 EMQX 主机；分布式部署为 VIP），**部署包不兜底**（不取 `CONDUIT_PUBLIC_URL` 或 VIP），未设置即不能升级。

*批量升级*（A3 第四种类型 `UPGRADE_FIRMWARE`）
- 载荷 `{packageId, timeoutMinutes}`（严格读取，包须属于任务产品，否则 400 `PACKAGE_NOT_FOUND`；有效期缺省 60）；任务视图 `targetVersion` 由包取，包已删除为 null。圈选与执行身份权限点 `device.command`；离线处理同 `INVOKE_SERVICE`（只读在线状态、不认领、不耗令牌、推后重试，截止仍离线 SKIPPED）。
- 创建与预览：平台未配置下载地址时 503 `OTA_NOT_CONFIGURED`（在产品 404 之后、载荷与圈选之前），不建任务。
- 预检：删除 → 退役 → 停用 → 无权 → 包已删除时任务 PAUSED(`PACKAGE_DELETED`) → 已是目标版本 SKIPPED(`ALREADY_AT_VERSION`)。包在预检与调用之间被删：该设备退回 PENDING，下一轮任务暂停 `PACKAGE_DELETED`。因 `PACKAGE_DELETED` 暂停的任务「继续」返回 409 `PACKAGE_DELETED`（「固件包已删除，任务无法继续，请取消后用新包重建」），界面隐藏「继续」。
- 调用经 `BatchContext` 走单台发起逻辑，租约栅栏在同一事务、先锁任务行；升级有效期取 `min(timeoutMinutes, 任务跟踪截止)`；`DEVICE_OFFLINE` 推后并退还令牌，`OTA_DISPATCH_FAILED` 记 FAILED(`DISPATCH_FAILED`)；任务创建后才去掉下载地址配置时，之后开始的设备按通用分支记 FAILED(`OTA_NOT_CONFIGURED`)。
- 结果：SUCCEEDED → SUCCEEDED；FAILED → FAILED(`DEVICE_FAILED`，明细带设备 code / message)；TIMED_OUT(`NO_ACK`) → FAILED(`NO_ACK`)（设备不支持协议，计入失败率，**之后不改写**，明细说明「之后的结果见设备固件记录」）；TIMED_OUT(`NO_RESULT`) → UNKNOWN(`TIMED_OUT`)，跟踪期内升级被改写为 SUCCEEDED 时同步改写；CANCELLED → UNKNOWN（原因取升级原因）。补回按 `device_ota_upgrade.batch_job_id` 找本任务的升级。

*权限与界面*
- 不新增权限点：上传 / 删除包 `product.manage`，查看包 `product.read`，单台升级与取消 `device.command`，查询升级 `device.read`，批量 `batch.manage` + 执行身份 `device.command`；enforce 下范围外或无权 404，shadow 模式沿用旧矩阵。`PermissionGateFilter` 登记 `/products/*/firmware/**` 与 `/devices/*/ota-upgrades/**`。
- 产品详情「固件」标签（`?tab=firmware`，`FirmwarePackagesPanel`）：包列表（版本、文件名、大小、SHA-256 前 12 位可复制全文、签名有无、上传人、时间）、「上传固件」对话框（`FirmwareUploadDialog`：选中文件即上传，立即显示「正在准备上传」，收到首个进度事件后文件行下显示「已传 X / Y」进度、服务器校验中、完成后的大小与 SHA-256 前 12 位，失败可重试；上传期间可填版本等字段，「保存」只提交元数据，文件未传完时置灰并说明原因；文件行有「移除」（上传中为「取消上传」）；换文件中止并删除旧暂存，取消 / 关闭删除暂存；前端按同一规则校验版本 / 大小 / 校验值，填写的 SHA-256 与上传结果不一致就地提示）、删除确认与占用提示。
- 设备详情「固件」标签（`?tab=firmware`，`DeviceFirmwarePanel`）：当前版本与变更时间（未上报「—」）、进行中的升级（等待设备响应 / 下载中 / 校验中 / 安装中、进度条、剩余有效期）、「升级固件」（同版本的包不可选并注明「已是此版本」，离线禁用）、「取消升级」（确认框写明不撤回设备上已开始的安装）、升级记录分页 10 条与设备回执；有进行中的升级时每 3 秒刷新。退役设备与只读身份隐藏操作。设备列表增加「固件版本」列。
- 批量任务向导第四种类型「批量升级固件」：第二步选固件包（版本、大小、上传时间）与单台有效期；详情显示目标版本，原因中文化，明细链到设备详情「固件」标签。

*部署*
- Flyway V18 只含表结构（`device` 新列、`ota_package`、`ota_package_chunk`、`device_ota_upgrade`、`ck_batch_job_type` 与暂停原因约束先删再建）；V19 为演示数据；V20 为暂存上传的表结构（2026-12-07）。
- **先升级 transport，再升级 server**：滚动期间旧 transport 对不认识的条目种类记 ERROR 后 ack 跳过，旧 server 把 `up/ota` 按 `MALFORMED_ENVELOPE` 进死信，只影响升级窗口内发起的升级（确认超时后结果未知，重新发起即可）。
- 回滚到 V18 之前的 server：先取消全部进行中的升级；一旦创建过 `UPGRADE_FIRMWARE` 批量任务，不得回滚（同 A3 规则）。
- 容量：固件文件进入 PostgreSQL 主库与备份，按「包数 × 包大小」估算增量；分布式部署同步复制到从库。

*已知限制*
- 下载同步写响应，每个并发下载占一个 Tomcat 线程；大量设备同时下载大文件会占满线程池，靠批量任务限速与在途上限控制，对象存储留到 V0.8。
- 通知丢失不自动重发（2 分钟后 NO_ACK）；平台不验签、不做密钥管理；不支持差分包、模块级多固件、按版本圈选、维护窗口与定时（记入 roadmap）。
- 取消不撤回设备上已开始的安装；单台 TIMED_OUT 可被之后的目标版本改写为成功（只限该设备最新一次升级），批量 FAILED(`NO_ACK`) 不改写。
- 数据库只存令牌哈希，但下行流条目含明文令牌直到被 MAXLEN 修剪：能读 Redis 的人可在升级有效期内下载该固件。
- `inform` 按租户提交：同批后面的租户意外失败时，前面租户的 `inform` 也进 `PROCESSING_ERROR` 死信（数据已写入，无丢失）；进度处理每条多一次按 deviceKey 查设备。
- 下载接口每个带 Bearer 头的请求记两行 INFO（`callAsSystem` 与控制器），无限流。
- 模拟器：重复通知可能触发两次重启；安装后重启期间有若干条 WARN。
- 演示种子中 4 台已升级到 `1.1.0` 的记录与模拟器上报的 `1.0.0` 不一致（模拟器版本只在内存、启动为 `1.0.0`），属演示数据的已知现象。
- V19 的批量升级示例任务 `finished_at` 为迁移时刻减 2 天，与 V15 / V17 的示例任务一样约 88 天后被保留期清理，不会重建。

*演示*
- V19（只在演示租户、存在即跳过、不覆盖人工数据）：智能水表、光伏逆变器各有固件包 `1.0.0` / `1.1.0`（SQL 生成的约 256 KiB 确定性内容，`sha256` 由 PostgreSQL 计算）；西北新能源一个已完成的批量升级示例任务「逆变器固件升级 1.1.0」（5 台，4 成功 1 设备报告失败），升级记录齐全。
- 模拟器每次连上后 `inform`（内存中的当前版本，初始 `1.0.0`，`SIM_FIRMWARE_VERSION` 可改）；订阅 `down/ota`，按 id 去重，经 HTTP 下载（`SIM_OTA_URL_BASE` 非空时替换 url 的协议与主机，演示环境为 `http://conduit-web`），每 25 % 报下载进度，校验后报 VERIFYING、INSTALLING，等 2 秒断开、3 秒后重连并 `inform` 新版本；下载失败报 `code = 1`、校验失败 `code = 2`；光伏逆变器按设备 Key 排序的第二台安装时报 `code = 3`「存储空间不足」。版本只在内存，重启回到初始版本。
- 预期现象：对在线水表单台升级到 `1.1.0`，约 5～10 秒内依次显示下载中 → 校验中 → 安装中，设备短暂掉线后显示「成功」、当前版本 `1.1.0`；对那台逆变器升级显示「失败」与设备回执「3 存储空间不足」；批量升级逆变器灰度 10 % 首批后暂停；离线设备「升级固件」禁用；包被进行中的升级引用时不能删除。

#### 网关与子设备

**网关与子设备**（V0.4-D，`2026-12-14-conduit-v0.4d-gateway-subdevices-design.md`，接入说明见 `docs/guides/zh/device-integration.md` 第 10 节）

*模型与绑定*
- 产品节点类型 `product.node_type`：`DIRECT`（缺省）/ `GATEWAY`，创建时选，有设备后改变 409 `NODE_TYPE_LOCKED`。网关是普通设备：有密钥、照常直连 MQTT、可有自己的物模型属性；任何 `DIRECT` 产品的设备都可作子设备。
- 绑定 `device.gateway_device_id`（`(tenant_id, gateway_device_id)` 组合外键，删除网关时置空）：被指向的必须是网关产品的设备（400 `NOT_A_GATEWAY`）、网关不能作子设备（400 `GATEWAY_CANNOT_BE_CHILD`，无多级）、一台子设备最多一个网关（已绑别处 409 `ALREADY_BOUND`，须先解绑，不支持直接改绑）、每台网关最多 200 台（400 `TOO_MANY_SUB_DEVICES`）。先锁网关行再计数，条件 UPDATE 兜底并发，一次请求全有或全无。子设备可与网关不在同一站点。
- 绑定只是授权：不改子设备的 Key、密钥、物模型、站点；子设备保留密钥，绑定期间也可直连，两种来源都接受。绑定 / 解绑在提交后清子设备身份缓存（身份缓存带 `gatewayDeviceId`），旧网关立即失去代理权。
- 接口 `/api/v1/devices/{gatewayKey}/sub-devices`：`GET` 分页（`device.read`）、`POST {"deviceKeys"}` 绑定、`POST …/unbind` 解绑（`device.manage`，enforce 下网关与子设备都须在范围内，越界 404）；每次请求一行 INFO（网关、台数、操作人）。批量导入增加可选列 `gatewayKey`（网关不存在 / 范围外 / 非网关 / 目标产品是网关 / 超 200 台都是行错误；提交事务内锁网关重新计数，网关被并发删除 409 `GATEWAY_NOT_FOUND`）。设备视图增加 `gatewayKey` / `gatewayName`（按调用者范围过滤，网关不在范围内时为 null）、`hasGateway`（是否绑定了网关，不按范围过滤，只透露有无）与 `onlineVia`（`direct` / `gateway:{网关 Key}`；网关不在范围内时只有 `gateway`、不含 Key），列表筛选 `access=DIRECT|GATEWAY`。

*上行与拆分*
- 网关在自己的 topic 下发 `up/sub/login|logout|property|reply|shadow`，EMQX ACL 不变。login / logout `{"devices":["k1",…]}`；批量属性 `{"id","devices":[{"deviceKey","ts","params"},…]}`，条目规则与直连 `up/property` 相同（按子设备产品的解码器）；回执 / 影子为直连报文加 `deviceKey`。1～200 个条目、整条 ≤ 256 KiB。
- transport（`GatewayBatchSplitter`）只拆外层结构，拆出每台子设备一条 `RawMessage`（deviceKey 为子设备、productKey 留空、属性 `gateway` / `gatewayProductKey`，条目去掉 `deviceKey` 后与直连报文同形），按子设备写入其所属的流。**一条报文的全部子消息作为一个原子组进合批器，全部写成功才回 PUBACK**（批次带 `id` 时先发 QoS 0 `down/sub/ack`），部分失败只重提失败条目、会话停止整组放弃。
- 拆分失败（非 JSON、`devices` 缺失 / 为空 / 超 200、条目缺 Key 或 Key 不合 `DeviceKeyRules`、超 256 KiB）：transport 写一条死信 `INVALID_GATEWAY_BATCH`（payload 截断 4 KiB）后照常 PUBACK，避免网关无限重发坏报文；死信写失败不 PUBACK、原地退避。条目内容（params）不在 transport 判断。

*server 校验*（`GatewayBinding`，流水线与规则运行时共用）
- 带 `gateway` 属性的消息**逐条**校验：子设备存在、`gateway_device_id` 等于该网关、同租户、网关设备 ENABLED、网关租户 ACTIVE；不满足（含未绑定、绑到别的网关、跨租户、网关停用 / 退役、子设备 Key 不存在）进死信 `SUB_DEVICE_NOT_BOUND`，只影响该条。通过后 productKey 取子设备身份，与直连同路处理。子设备停用 / 退役按 `DEVICE_DISABLED`（经网关上线也拦）。
- 流水线中下线消息（网关 logout、级联、解绑）豁免绑定校验，只要求子设备存在且与网关同租户；网关已被删除时子设备仍在租户内即接受。原因：在线状态的下线只能撤销同一来源（via）的在线，无越权风险。
- 经网关的上下线也回源查身份，可恢复错误原地退避、不 ack。
- 规则运行时（`RuntimeDecoder`，`GatewayBinding.verifyStrict`）同样校验，不合格跳过计 `skipped{SUB_DEVICE_NOT_BOUND}`、不写死信；**经网关的下线不豁免**：规则状态没有 via 守护，只接受通过完整绑定校验的、或属性 `source` 为 `cascade` / `unbind` 的（server 自己写出；transport 构造 RawMessage 时只写固定的 `topic` / `gateway` / `gatewayProductKey`，设备无法设置属性）。否则同租户任一设备发 `up/sub/logout`、或删除网关后用任意子设备 Key 都能伪造下线进入规则。
- 规则事件 `DeviceEvent` 带 `via`（`direct` / `gateway:{gwDk}`，与在线状态同一取值）。离线处理器（V0.5-B，2026-12-15 合入时完成）记下设备当前的 via，忽略在线时 via 不同的下线（直连断开不代表经网关承载的设备离线，反之亦然），见「规则与告警」离线超时。

*在线来源与级联*
- 在线状态 hash 增加 `via`（`direct` / `gateway:{gwDk}`），规则见「在线状态」。网关 login / logout 的时间取 transport 接收时间，IP 为空。
- 网关掉线级联（`GatewayPresenceCascade`）：Redis set `conduit:gateway:keys`（`GatewayKeyRegistry`）记「代理过子设备的网关」，流水线在处理经校验的子设备 login / 属性的同一批内 SADD，删除网关时移除；直连断开每批一次 `SMISMEMBER`，**普通设备的断开从不碰 PostgreSQL**。是网关才经 `callAsSystem("gateway-cascade")` 一次跨租户查子设备（`tenant.system.GatewayChildrenMapper`），为每台写一条下线到其所属的流（属性 `gateway`、`source=cascade`，时间 = 网关断开事件时间），不预先按在线状态过滤；级联不要求断开生效（重新 login 的子设备 since 更晚、拒绝它）。
- 级联在本批属性写库并确认之后执行、不原地退避：查询或写出暂时失败的网关断开不确认、不进死信，由认领重投（重复下线是空操作），超过 5 次投递进 `MAX_DELIVERY_EXCEEDED`、级联丢失。网关 Key 集合在 Redis，与在线状态同一故障域，原地退避。
- 解绑 / 删除网关：提交后由 `SubDeviceUnboundEvent`（每次请求一条）一次 publish 写出全部子设备来源为旧网关的下线（`source=unbind`，时间取 server 当前时间），**尽力而为**：失败只记 WARN。网关重连不自动恢复子设备在线，等网关 login 或下一批数据复活。
- 停用 / 退役网关（终审 I2）：提交后同样发布 `SubDeviceUnboundEvent`（`gatewayDeleted = false`），为全部子设备写来源为该网关的 `source=unbind` 下线，**绑定保留**；之后经它的上报被绑定校验拒绝，经网关在线的子设备随之离线，直连在线的不受影响。

*下行路由*（`DownlinkRouter`）
- 指令（A1）与影子 RESEND / RECONNECT（A2）按在线状态选路：经网关在线时**复核**网关身份与子设备同租户、子设备仍绑定该网关、网关设备 ENABLED 且其租户 ACTIVE（身份缓存未命中经 `callAsSystem("downlink-route")` 回源），通过才写下行条目字段 `fullTopic` = 网关的 `down/sub/service|shadow`、报文末尾按文本追加 `deviceKey`（不重新序列化，数值原文不变）；复核不过或直连在线走原 topic（无会话即 `NO_SUBSCRIBER`）。路由在下发时刻确定，排队或认领重发期间切换接入方式按现有语义得到 `NO_SUBSCRIBER` / 结果未知。
- 流字段叫 `fullTopic`，不复用存后缀的 `topic`：旧 transport 不认识它，会发到子设备直连 topic、得到无害的 `NO_SUBSCRIBER`；直连条目字段集逐字节不变。transport 照它发布，发送报告仍按子设备 + 指令 id 回写。
- 影子 `get`（FORCE）按 get 的来源回复（经网关的 get 经该网关，来源取已校验的绑定）。发送报告语义不变：网关未订阅即 `NO_SUBSCRIBER`。
- 凭据轮换与 OTA：子设备当前经网关在线时 409 `SUB_DEVICE_VIA_GATEWAY`（离线检查之后判断），直连在线照常；批量 `ROTATE_SECRET` / `UPGRADE_FIRMWARE` 对这类设备 SKIPPED(`SUB_DEVICE_VIA_GATEWAY`)，不耗令牌（`BatchJobType.supportsGatewayRoute()` 穷举 switch），调用时才返回该 409 的同样记 SKIPPED。

*界面*
- 产品表单「节点类型」（有设备后只读）、产品列表与详情显示类型；网关设备详情「子设备」标签（`?tab=subdevices`，非网关产品回退）：列表、「绑定子设备」（列出未绑定任何网关的设备，按产品筛选、多选）、「解绑」；子设备信息卡「经网关 X 接入」（链接网关）、「经网关（无权查看）」（`hasGateway` 为 true 而网关不在调用者范围内）或「直连」，在线状态旁标「经网关」；设备列表「接入方式」列与筛选（同样区分无权查看）；导入模板加 `gatewayKey`；死信原因与 409 文案中文化。只读身份隐藏写操作。

*部署*
- Flyway V24 只含表结构（`product.node_type`、`device.gateway_device_id` + 组合外键与部分索引），V25 为演示数据。**版本跳过 V22 / V23（V0.5-B 已占用），合入 main 须先 V0.5-B 后 V0.4-D**，否则 Flyway 拒绝补跑低版本迁移。
- 升级先 server（认识新死信原因、`fullTopic` 可选）后 transport（开始识别 `up/sub/*` 与 `fullTopic`）；旧 transport 收到 `up/sub/*` 解析失败丢弃。
- 回滚（步骤见两个部署包 `UPGRADING.md`）：先解绑全部子设备 → **先回滚 transport** → 等上行与下行流排空（`pending` / `lag` 为 0）→ 再回滚 server；再次升级前用 `SCAN` + `HDEL` 删掉 `conduit:presence:*` 里的 `via` 字段（不得用 `KEYS`）。原因：旧 server 收到 `up/sub/shadow` 等经网关消息只按 deviceKey 认身份（不校验绑定）；旧版在线状态脚本不认识 `via`，会留下过时的 via，重新升级后被当作当前来源。
- 网关不需要新的 EMQX 配置；鉴权照常按设备（见「MQTT 鉴权」）。

*演示*
- V25（只在华东电力运维、存在即跳过、不覆盖人工绑定）：网关产品「配电房网关」与 `demo-gw-01` / `demo-gw-02`，「三相电表（华东）」按 Key 排序第 1～8 台绑 gw-01、第 9～16 台绑 gw-02、最后 4 台保持直连作对照（只绑未绑定的，不顺延）；演示产品数因此为 9、设备数 180。
- 模拟器（`SIM_GATEWAYS_ENABLED`，缺省 true）：网关连上即 login，每 60 秒把名下电表合成一批（带批次 id，`down/sub/ack` 才删、超时原样重发），处理经网关的指令与影子；被绑定的电表不再直连、不重置密钥；某台网关按重试策略仍连不上时记 WARN 跳过、不拖垮模拟器；`demo-gw-02` 每 10 分钟离线 2 分钟演示级联。网关自身不处理轮换与 OTA 协议（演示限制，见 `deploy/demo/README.md`）。
- 预期现象见 `deploy/demo/README.md`「网关与子设备演示」。

*已知限制*
- 子设备经网关时不支持 OTA 与在线轮换；不支持多级网关、自动注册子设备、经网关的事件上报、按拓扑圈选（记入 roadmap）。
- 一条批量报文拆成写入多条流，整组成功才确认；条目越多写入越久。网关来源的上下线时间为平台接收时间，不如 EMQX 事件精确；网关重连后子设备要等 login 才恢复在线。
- 解绑 / 删除网关写下线失败只记 WARN，子设备可能停留在「经旧网关在线」；网关断开事件重投超过最大投递次数时级联丢失。
- 网关第一次出现时子设备在线写入与网关 Key 登记之间有毫秒级窗口，窗口内同一网关在别的 worker 上断开不级联；先解绑全部子设备再删除的网关，其 Key 残留在集合里（被普通设备复用时每次断开多一次查询，结果正确）。
- 网关断开时即使已没有子设备也会查一次库、记一行 INFO；断连风暴时 INFO 与查询随网关断开数增长，未压测。
- 规则运行时会读到发给全部子设备的级联 / 解绑下线（含直连在线、不经该网关的），自检计数计入上下线次数；V0.5-B 的离线规则已按事件 `via` 判断（2026-12-15 合并时完成，见「server 校验」）：只有来源与设备当前来源相同的下线生效，没有状态时网关来源的下线忽略。
- login / logout 取平台接收时间：多个 transport 实例时，同一子设备在约 1 秒内反复 login / logout 的先后不保证（接入文档第 10 节已提示）。
- 影子 RESEND / RECONNECT 经网关路由取身份缓存的绑定，清缓存失败时最长 5 分钟过时；每次重发多一次在线状态读。
- e2e 只有一个网关场景（1 台网关 × 20 台子设备）；网关模拟器未对真实 EMQX 单独集成测试（由 e2e 与演示部署覆盖，2026-12-15 演示部署已对真实 EMQX 运行）；2026-12-15 全量 e2e 18/18、演示部署核对、直连回归压测（真实画像 2.5 万台守恒，入库 1,900 条/秒、p99 42 ms）均已执行（见测试报告）。

#### 界面与总览

**首页总览** `GET /api/v1/overview`
- 返回：产品数、属性数、设备数（启用 / 禁用 / 在线）、最近上报的 5 台设备、各产品设备数，以及最近 1 小时按 `reason` 分组的死信（最多 1 万条）。
- Redis 不可用时相关字段为 null，前端显示「—」。

**首页**（2026-12-28 改版，`2026-12-28-conduit-home-overview-design.md`；包 `dev.conduit.server.overview`）
- 租户首页另取 `/overview/status`（告警、需要关注的设备、站点）与 `/overview/activity`（近 24 小时上报、近 7 天告警）；平台首页取 `/platform/overview/status`。没有权限的块返回 null，由界面隐藏。
- **设备与在线状态取自共用快照 `Snapshots` / `TenantDevices`**：可见设备不超过 1,000 台时每次实时读；更多时在 server 启动后、登录与进出租户时提前在后台读，30 分钟内有人看的每 30 秒重读，没人看的每 5 分钟（只留最近用过的 20 份）；旧了先给旧的、同时后台重读，不让人等。产品列表、`/device-stats`、平台总览与租户列表的在线数也取自它（`TenantDevices.states`、`TenantStats`），设备数仍实时。逐台读 Redis hash 一律用 `RedisHashes.read`（每批 500 台一次脚本调用）。快照是整个租户的，取用时必须按可见范围过滤。新增按设备数统计的接口一律走它，不得每次请求逐台读 Redis。
- 上报条数 `conduit:stats:uplink:{tenantId}:{小时}`（保留 3 天）由流水线在确认后按批累加，是近似数，不能用于计费；`…:since` 之前的小时为 null，不是 0。计数失败不影响入库。
- 首页的「天」固定按北京时间。界面不出现「死信」「TPS」，用「异常数据」「入库速度」。

**平台吞吐**：`/api/v1/platform/overview` 的 `throughput` 字段。
- `ThroughputSampler` 自带守护线程，每 5 秒采样一次，算 60 秒窗口速率；不启用全局 `@EnableScheduling`。
- 口径（2026-12-03 起）：**全集群**。全部实例的明细放在同一个 hash `conduit:throughput:instances`（字段为 instanceId，值 `at|tps|ingestTotal|deadTotal`），每次采样用一个 Lua 脚本（`throughput-publish.lua`）原子地写本实例字段、续期 hash（30 秒）、汇总全部字段并更新峰值，一次往返；**不扫描键空间**（早先按前缀 `SCAN`，开销随设备数增长，已改掉）。`at` 取 Redis 服务端时钟，超过 30 秒未发布的字段由脚本剔除；正常停止时删除本实例字段。实例下线后其累计从合计中消失，合计可能回落。只有一个实例时速率与累计同原口径，峰值不同（见下条）。
- 峰值存 `conduit:throughput:peak`（Lua「大于才写」，每次续期 TTL 24 小时）：集群历史峰值，重启不再归零，全集群停机超过 24 小时才清零。
- Redis 任一步出错时退回本进程口径（峰值也退回本进程），WARN 每 10 分钟最多一条。
- 采样不足两次时为 `null`（显示「采样中」）；全部实例都未知时合计也为 `null`；真实零流量为 `0`。

**设备列表筛选** `GET /api/v1/devices`
- 参数：productKey、keyword、`online`、`status`（ENABLED / DISABLED / RETIRED，默认全部）、`reported`（RECENT / STALE / NEVER）、`createdFrom` / `createdTo`（毫秒，左闭右开）、`access`（DIRECT 没有网关，含网关自身 / GATEWAY 经网关，V0.4-D）。非法值返回 400。
- 范围（V0.6-A）：`projectCode` | `siteCode` | `assetCode` 至多一个（否则 400 `INVALID_FILTER`），`includeDescendants` 缺省 true、只对资产有意义；编码不存在或不可见 400 `ORGANIZATION_NOT_FOUND`（不区分）。资产后代在 Java 中展开（`AssetTree.subtree`），不用递归 CTE。
- `sort`：缺省按 id 倒序；`name` 按名称升序、Key 为次序（PostgreSQL 排序规则，不按拼音）；其他值 400 `INVALID_FILTER`。
- 视图带 `siteCode` / `siteName` / `assetCode` / `assetName`（批量取回：按页先查站点、再查资产，共两次查询，不逐行查）。
- `online` 与 `reported` 依赖 Redis，走内存过滤与分页：开销 O(设备数)，Redis 不可用时返回 503。
- 前端把已应用的筛选经 `router.replace` 同步到 query。

**资产工作台**（V0.6-A，`2026-12-15-conduit-v0.6a-assets-dashboards-design.md`）

*接口*
- 组织树 `GET /api/v1/organization/tree`：调用者可见的项目 → 站点 → 资产一次返回，节点带 `deviceCount`（含后代）与 `directDeviceCount`；计数只查 PostgreSQL（一次分组），只计有 `device.read` 的设备，含停用与退役。
- 可见节点超过 `conduit.organization.tree-max-nodes`（2000）返回 400 `TREE_TOO_LARGE`，界面退回搜索模式。
- 只绑定站点的用户看到所属项目的占位节点（`accessible:false`，只有编码与名称、无计数）；界面灰显、不可选，从不把它的编码当筛选参数。
- 设备统计 `GET /api/v1/device-stats`（不放在 `/devices/` 下：`stats` 是合法 deviceKey）：范围参数同设备列表，返回 total / enabled / disabled / retired / online / offline；超过 1,000 台时在线数取自共用快照（见「首页」），Redis 不可用时 online / offline 为 null；范围超过 `conduit.device-stats.max-devices`（200000）400 `SCOPE_TOO_LARGE`。
- 两个上限是只供测试调小的内部属性，不进部署包 `.env`。
- 告警列表 `GET /api/v1/alarms` 同样接受范围参数，按告警设备的**当前**归属过滤。
- 批量调整归属 `POST /api/v1/devices/assignment/batch` `{deviceKeys, siteCode, assetCode?}`：去重后 1～200 台（`TOO_MANY_DEVICES`），全有或全无，按设备 id 升序 `for update`；有设备不存在 / 无权 / 已退役时 400 `ASSIGNMENT_INVALID` 带 `errors`；死锁或锁等待超时 409 `ASSIGNMENT_CONFLICT`；请求体严格读取（`UNKNOWN_FIELD`）。
- 批量归属不做网关校验、不改 `gateway_device_id`：子设备与网关可以不在同一站点。一次一行 INFO（台数、目标、操作人），不列 Key。
- 多设备最新值 `POST /api/v1/telemetry/latest/batch`：`items` 1～200、每项属性 1～16；deviceKey 空白或超过 32 个字符 400 `INVALID_REQUEST`（只查长度，不套新建 Key 的格式）；先一条受范围过滤的 SQL 查设备，查不到（不存在、其他租户、无权）一律进 `missing`，再一次 pipeline 读 Redis。
- 物模型外的属性返回 Redis 原值、元数据为 null；无样本为 null；Redis 不可用 503 `LATEST_UNAVAILABLE`。按读请求处理：`read-only` 放行，shadow 下只读用户可调。

*范围机制*
- enforce 下经 `authorization.ScopeAccess`：`allows(permission, projectId, siteId)`（全租户要租户级）、`grants(scope, permission)`（持有该权限的项目 / 站点 id，供 SQL 过滤）、`withPermission(permission, …)`（临时换线程上下文的权限码让拦截器按它过滤）。`BatchAccess` 已改为委托。
- 范围编码由 `OrganizationScopeResolver` 用请求自身的权限码查询；`project` 表谓词会放行含授权站点的项目，因此项目级判断须再调 `ScopeAccess.allows`。

*界面*
- 菜单「资产」（`/assets`，`requires: 'assetRead'`）：左栏树（搜索、选中同步 `?node=`），右栏概览卡（设备数、在线、停用；有 `alarm.read` 时显示活跃告警）、节点设备表（单产品时可加最多 4 个数值列，存 `localStorage` 的 `conduit.assets.columns.<productKey>`）、勾选后「调整归属」（`device.manage`）。可见时每 30 秒刷新概览与数值。
- `OrgTreeSelect`：工作台、仪表盘范围、组件范围共用；树按会话身份缓存，登录、退出、代入时失效。

**仪表盘**（V0.6-A，同上 spec 第 5 节）

*存储与上限*
- 表 `dashboard`（V26）：受租户过滤，范围 `scope_project_id` / `scope_site_id` 至多一个（都空 = 全租户），名称租户内唯一，`layout` jsonb，`version` 乐观锁。
- 每租户 50 个（`TOO_MANY_DASHBOARDS`）、每个 30 个组件（`TOO_MANY_WIDGETS`）、布局 ≤ 256 KiB（按 `jsonb::text` 字节，`LAYOUT_TOO_LARGE`）。
- 删除被仪表盘或报表计划（V0.6-C）引用的项目 / 站点 409 `SCOPE_IN_USE`（「有 N 个仪表盘或报表计划以此为范围，请先修改或删除」）；组合外键不级联，只作兜底。

*布局*（`LayoutValidator`，纯函数）
- 只校验结构与格式，不校验设备、属性、组织对象是否存在或可见（取数时处理）；未知字段与类型 400 `INVALID_LAYOUT`（带 JSON 路径）。
- 网格 24 列、行高 32 px，`x + w ≤ 24`、`w` / `h` 2～24、`y` ≤ 199，不得重叠（`LAYOUT_OVERLAP`）；数值只收 JSON 整数 / 数字。
- 可选字段显式 null 与不给相同、存储时删除；`unit: ""` = 取物模型单位，`severities: []` = 全部级别；补齐缺省值后再判一次大小。
- 8 种组件：VALUE、GAUGE、LINE（1～8 条、最多两种单位，只由编辑器拦截）、BAR（1～20 台）、DEVICE_STATUS、DEVICE_TABLE（属性 0～6、`limit` 1～50）、ALARM_LIST（`limit` 1～20）、TEXT（≤ 2000 字，文本插值、不渲染 HTML）。

*接口*（`/api/v1/dashboards`）
- 列表（`keyword` 转义后字面匹配，`widgetCount` 在 SQL 中计算、不读 layout）、创建、详情、`PUT`（整体替换）、删除、`POST /{id}/copy`（缺省「原名 副本」，重名追加序号）。请求体顶层与 `scope` 严格读取。
- `PUT` 的 `scope` 必填，全租户须显式 `{"type":"TENANT"}`；`description` 省略即清除；版本不符 409 `DASHBOARD_VERSION_CONFLICT`（带当前 `version` 与 `updatedByName`）。
- 创建 / 修改 / 删除 / 复制各一行 INFO（id、名称、范围、组件数、操作人），不记 layout。

*权限与可见性*
- `dashboard.read`（全部内置角色）、`dashboard.manage`（OWNER、ADMIN、PROJECT_ADMIN）；只写 `PermissionCatalog`。
- 可见 = 在看板范围上持有 `dashboard.read`：全租户要租户级，项目要该项目或租户级，站点要该站点、其项目或租户级；只绑站点的用户看不到项目级与全租户看板。列表在 SQL 中按 `grants` 过滤，详情与写操作取出后调 `ScopeAccess.allows`，不满足 404。
- 修改范围要求新旧两端都有 `dashboard.manage`；复制要求源可读、目标范围可管理。shadow 下租户管理员可管理、只读用户只能看。
- **看得到看板 ≠ 看得到数据**：取数按查看者自己的设备权限；无权或已删除的设备显示「无权查看或已删除」，`missing` 与 404 不区分。

*取数与界面*
- `useDashboardData` 把 VALUE / GAUGE / BAR / DEVICE_TABLE 的最新值需求合并去重为尽量少的 `latest/batch`（按 200 项分片）；LINE 按设备调历史接口，每 `max(refresh, 1m)` 重查；只在页面可见时轮询，上一轮未返回不发下一轮。
- 缺测显示「—」，曲线缺口断线，不补零、不插值；查询失败显示「加载失败，重试」，单个组件失败不影响其他组件。
- 菜单「仪表盘」（`/dashboards`，`requires: 'dashboardRead'`）；查看页 `/dashboards/:id`，`?edit=1` 进编辑器（自写 CSS Grid 拖动缩放，不引入网格库；保存带进入编辑时的 `expectedVersion`，409 可重新加载或另存为副本）；`?range=` / `?refresh=` 临时覆盖设置。
- 大屏 `/dashboards/:id/screen`：请求全屏、强制深色（离开恢复）、按 1920 × 1080 等比缩放，时钟用浏览器本地时间。
- ECharts 按需加 `GaugeChart`、`BarChart`、`PieChart`、`LegendComponent`，不新增前端依赖。

*已知限制*（spec 第 11 节、`docs/backlog.md`）
- 在线数 O(设备数)、组织树无懒加载、多看板各自轮询无共享缓存、大屏时钟不按站点时区；告警按设备当前归属统计。

**CSV 导出**（V0.6-B，同上 spec 第 4 节；包 `dev.conduit.server.export`）

*共同规则*
- 同步流式写响应：`text/csv; charset=UTF-8`、UTF-8 带 BOM、CRLF、RFC 4180；以 `=` `+` `-` `@`、制表符、回车开头的单元格加单引号，**整格是纯数字的不加**（负数不变成文本）。文件名 `filename*=UTF-8''…`，形如 `设备-yyyyMMddHHmmss.csv`、`告警-…`、`历史-<deviceKey>-…`。
- 时间列 ISO-8601 带偏移，时区取参数 `tz`（缺省 Asia/Shanghai，非法 400 `INVALID_TIMEZONE`），界面传浏览器时区。缺测为空单元格，不写 0。
- 先计数，超上限 400 `EXPORT_TOO_LARGE`（带 `total`、`limit`），不截断。每个 server 同时最多 `max-concurrent` 个导出（信号量），满了 429 `EXPORT_BUSY`；每个导出占一个 Tomcat 线程。
- 全部错误在写出第一个字节之前返回；写出途中出错记 ERROR 并中断连接，不在 CSV 后追加 JSON（同 OTA 下载）。每次导出一行 INFO（类型、行数、耗时、操作人），不记内容。
- 权限与范围同对应列表 / 查询，三个路径都在网关显式登记为集合读入口（缺权限 403），只读模式允许。
- 三个路径的网关超时在三种部署形态都是 300 秒：web 镜像 nginx 单设 `proxy_read_timeout 300s`、`proxy_buffering off`；分布式部署的 HAProxy 另对同样三个路径 `http-request set-timeout server 300s`（`backend web` / `backend api`）与 `set-timeout client 300s`（`frontend web`）。分布式部署的 JDBC `socketTimeout=60` 仍是单条 SQL 的上限，导出的计数与每段查询各自不能超过 60 秒。
- 配置 `conduit.export.*`：`max-concurrent` 4、`max-rows` 50000、`max-history-rows` 200000；非正启动失败。

*三个接口*
- 设备 `GET /api/v1/device-exports`（`device.read`，不放在 `/devices/` 下以免与设备 Key 冲突）：参数同设备列表，上限 5 万行。按序取 id 后每 1,000 台一批带 join 查明细、读一次 Redis；第一批 Redis 失败时带 `online` / `reported` 筛选 503，否则 `X-Conduit-Partial: presence`、在线与最近上报两列留空。
- 告警 `GET /api/v1/alarms/export`（`alarm.read`）：参数同告警列表（含 `assignee`），上限 5 万行；按（开启时刻，id）倒序键集分页、每页 1,000 条，导出开始后新开的告警不出现。
- 历史 `GET /api/v1/telemetry/history/export`（`telemetry.history.read`）：`deviceKey`、1～8 个测点、`from` / `to` 必填（1 分钟～30 天）、`bucket` = `raw`（缺省）/ `1m` / `5m` / `15m` / `1h` / `1d`（其他 400 `INVALID_BUCKET`）。原始只出所请求测点至少一个有值的时刻，先 `count(*)`、超 20 万行 400，按毫秒时刻游标分段（每段 ≤ 5 万行）。聚合数值出平均 / 最小 / 最大、布尔与枚举出桶内最后值（枚举另附名称列），空桶照常一行空单元格；桶原点 1970、UTC 对齐（`1d` 按 UTC 日），桶数按 ⌈(to − 对齐后的 from) ÷ 桶宽⌉ 预判。数值写存储值的完整十进制（去末尾 0、不舍入）。InfluxDB 错误映射同历史查询，只在写出前返回。

*界面*
- 设备列表、告警中心「导出 CSV」按当前已应用的筛选导出，先用列表 `total` 预判上限；设备详情「历史」→「导出」弹框选粒度、测点与范围（默认当前曲线），聚合时显示预计行数（原始无法预估）。
- 经 axios 实例以 Blob 下载（令牌在请求头，不用 `window.open`），错误 Blob 解析为 JSON 后按错误码中文提示；导出中按钮禁用；部分列时提示「在线状态暂不可用，相关列为空」。

**报表计划**（V0.6-C，`2026-12-16-conduit-v0.6c-report-schedules-design.md`；包 `dev.conduit.server.report`）

*存储*
- Flyway V29 只含表结构：`report_schedule`、`report_schedule_recipient`、`report_run`，都带 `tenant_id`、受租户过滤、组合外键，不进 `TENANT_FREE_TABLES`；跨租户的入队、认领、清理 Mapper 在 `tenant.system.ReportScheduleSystemMapper`。
- 计划：范围 `scope_project_id` / `scope_site_id` 至多一个（都空 = 全租户），名称租户内唯一，`version` 乐观锁，`next_run_at` 启用时非空，`disabled_reason` 为自动停用原因（人工停用为空），负责人 `owner_user_id`（用户删除时置空）/ `owner_impersonated` / `owner_name`。
- 收件人行只引用 `app_user.id`（无租户组合键，同租户由应用保证），用户删除时级联删除。
- 运行：入队时冻结定义快照 `definition`（名称、类型、参数、范围 `{type, id, code, name}`、时区、频率）；内容 gzip 存 `content`（`bytea`，实体不映射，只有下载与发送专门读取），`size_bytes` 为未压缩字节；摘要 ≤ 8 KiB。删除计划级联删除全部运行与文件。
- 定时运行唯一键（计划，周期起点，周期终点）；同一计划最多一个 `PENDING` / `GENERATING` 的手动运行（部分唯一索引）。

*计划与周期*
- 三种类型：`ALARM_SUMMARY`（参数 `severities` 子集，空 = 全部）、`DEVICE_STATUS`（`{}`）、`TELEMETRY`（`{productKey, deviceKeys 1～20, properties 1～8}`，设备须属于该产品且在计划范围内，测点须在物模型中且非 TEXT）；类型创建后不可改。
- 字段：名称 1～64 码点、不含控制字符与 U+2028 / U+2029；说明 ≤ 256；频率 `DAILY` / `WEEKLY`（`weekday` 1～7 必填）/ `MONTHLY`（固定每月 1 日）；`sendTime` `HH:mm`；时区经 `ReportZones.parse`，只收地区 ID 与 `UTC` / `Etc/UTC`（缺省 Asia/Shanghai，固定偏移、`GMT`、其他 `Etc/*` 400 `INVALID_TIMEZONE`；导出的 `ExportSupport.zone` 不变）；用户收件人 0～20、另填邮箱 0～10（≤ 254）。每租户 50 个计划。
- 周期 = 触发时刻在计划时区中上一个完整周期，左闭右开、边界为本地 0 点：日报前一天，周报触发日所在周之前的周一～周日，月报上个自然月。标签：日 `2026-12-15`、周 `2026-12-07~2026-12-13`、月 `2026-11`。纯函数 `ReportCalendar`，夏令时跳过的触发时刻顺延、重复的取较早一次。
- 修改与启用：同一事务锁计划行，旧 `next_run_at` 已到期则先按旧定义补入队，再按新值重算。停用置空 `next_run_at`、不补入队：**停用期间错过的周期，重新启用后不补**。`PUT` 省略 `enabled` 保持原值。
- 立即运行：以现在为参照取最近一个完整周期，插入 `MANUAL` 运行，不占定时位；人工停用的计划也可运行；已有生成中的手动运行 409 `REPORT_RUN_IN_PROGRESS`（`READY` 不算）；没有负责人 409 `REPORT_OWNER_MISSING`；因负责人或范围失效自动停用（`OWNER_DISABLED` / `OWNER_NO_ACCESS` / `SCOPE_NOT_FOUND`）409 `REPORT_SCHEDULE_DISABLED`「计划已因负责人或范围失效停用，请编辑保存或重新启用」（负责人不变时必然再次跳过并 `version + 1`）；编辑保存把负责人改为保存者，这三种停用原因随之清除。插入后唤醒本实例的执行线程。

*执行*（`ReportScheduler`，SmartLifecycle 守护线程 `report-scheduler`，不用 `@EnableScheduling`；一轮依次为入队、清理、生成、发送，各步异常互不影响）
- 入队：每 `schedule-poll`（30 秒）经 `callAsSystemQuietly("report-schedule")` 一个事务，`for update skip locked` 锁到期计划（每次 ≤ 100），按数据库 `now()` 取 `lastTriggerAtOrBefore(now)` 的周期插入定时运行（`on conflict do nothing`），再推进 `next_run_at`。**错过的周期只补最近一个**。租户非 ACTIVE 只推进、不入队、不停用。规则无法解析（数据被直接改坏）自动停用 `INVALID_RULE`。有入队时一行 INFO。
- 生成认领：每 `run-poll`（5 秒）`claimGeneration`（CTE + `skip locked` + `returning`，每轮 ≤ 5 条，租约 `lease` 10 分钟，`next_attempt_at` 兼作令牌，应用时钟）。之后的写回、退避、释放都带令牌与源状态条件，0 行即已失去租约、丢弃结果；本批用时超过租约一半即释放其余行（生成中的退回 `PENDING`）。租约过期仍为 `GENERATING` 的行（上次生成中途进程退出）重新认领时 `attempts + 1`；再计一次就到 5 次的在认领前直接 `FAILED(GENERATION_ERROR)`（`failCrashedGenerations`），一条会拉崩进程的运行不会无限重认领。
- 每条在计划的租户上下文中：读计划 → 按快照编码重新解析范围（`ReportScopeResolver`）→ 负责人复核（`ReportRunIdentity`）→ 在负责人快照与类型的数据权限下生成（enforce；shadow 不设上下文），边写边 gzip、计未压缩字节。
- 生成器：告警汇总与设备状态复用 V0.6-B 导出器的 `writeRows`（列、行与交互导出完全相同），摘要在写行同一遍累计（告警按级别、按当前状态与前 10 台设备；设备总数 / 启用 / 停用 / 退役 / 在线 / 离线，Redis 不可用时在线两列为空、摘要注明，`PresenceMode.READ_OR_SKIP`）；遥测为长表 `时间, 设备Key, 设备名` + `HistoryCells` 列头，每台设备一条 `HistoryQueryBuilder.aggregateFrom`（以周期起点为原点的 1 小时桶，原点经绑定参数传入），日报 1 小时桶、周 / 月报在 Java 中按本地日归并（加权平均、极值、状态取最后值），每桶每台设备一行、空桶为空单元格不写 0，查不到的设备跳过并写进摘要。
- 超限：告警 / 设备超过 `conduit.export.max-rows`（5 万）、遥测超过 `max-history-rows`（20 万），或写出途中未压缩超过 `max-content-bytes`（20 MiB）→ 丢弃内容、`READY` + `TOO_LARGE`；发送阶段发一封无附件的说明邮件后记 `FAILED(TOO_LARGE)`。
- 失败分类（`ReportFailures`）：异常链上第一个 `ApiException` 为 400 / 500 → 直接 `FAILED(QUERY_ERROR)`；快照或参数损坏（生成与发送阶段都是）→ 直接 `FAILED(GENERATION_ERROR)`；非致命 `Error`（如 `StackOverflowError`、`LinkageError`）→ 直接 `FAILED(GENERATION_ERROR)`，不重试；其余（503、IO、超时、未预期的运行时异常）退避 1 / 2 / 4 / 8 分钟，第 5 次 `FAILED`（生成 `GENERATION_ERROR`，发送 `SEND_ERROR`）。`last_error` 只记异常类型与去掉地址的说明，WARN 每分钟最多一条。
- 发送：只在有 `ReportMailChannel` Bean 时 `claimSend`（每轮 ≤ 5 条，租约 5 分钟，状态保持 `READY`）；收件人在发送时计算；未压缩 ≤ `max-attachment-bytes`（10 MiB）作附件，更大只在正文提示下载；成功 `SENT`，无收件人 `SENT` + `NO_RECIPIENTS`（文件照常可下载）；重试耗尽的 `FAILED(SEND_ERROR)` 内容保留、可下载（有文件 = `generated_at` 非空且不是 `TOO_LARGE`，不看状态）。SMTP 部分收件人永久拒收时整次重试，其余收件人可能重复收到（至多 5 封，backlog）。**邮件至少一次**。`created_at` 超过 `send-max-age`（48 小时）仍未发的不再发送：有内容 `SKIPPED(MAIL_EXPIRED)`，超限通知 `FAILED(TOO_LARGE)`。
- 没有 SMTP：照常入队与生成，运行停在 `READY`（待发送），文件可下载，详情页提示「邮件通道未配置」。
- 保留：运行记录与内容保留 `retention`（90 天，按 `created_at`，不分状态），各实例启动后首轮、之后每 24 小时分批删除（每批 1,000 行），有删除时一行 INFO。
- 配置 `conduit.report.*`：`schedule-poll` 30s、`run-poll` 5s、`lease` 10m、`retention` 90d、`max-content-bytes` 20MB、`max-attachment-bytes` 10MB、`send-max-age` 48h、`executor.enabled` true；非正或附件上限大于内容上限启动失败。每轮认领 5 条、发送租约 5 分钟、5 次上限与退避为代码常量。只供测试调小，不进部署包 `.env`。

*负责人与收件人*
- 负责人 = 创建人，修改与启用后改为该操作人；代入时为该平台管理员（`owner_impersonated`，只要仍是启用的平台管理员、租户仍启用）。
- 每次生成前复核：负责人为空 / 停用 / 不属于该租户（代入时已不是平台管理员）→ `SKIPPED(OWNER_DISABLED)`，计划自动停用；enforce 下负责人在计划范围上已无 `report.manage` 或类型的数据权限（`alarm.read` / `device.read` / `telemetry.history.read`）、或看不到范围，shadow 下已不是租户管理员 → `SKIPPED(OWNER_NO_ACCESS)`，自动停用；范围对象已删除或改了编码 → `FAILED(SCOPE_NOT_FOUND)`，自动停用；租户非 ACTIVE → `SKIPPED(TENANT_DISABLED)`，不停用。自动停用与运行终态同一事务，只在负责人仍是复核时那位时生效（`owner_user_id is not distinct from` 复核值，0 行即跳过，不撤销他人刚做的启用），一行 INFO（计划 id、名称、类型、原因）。
- 复核用 `ScopeAccess.holds`（直接遍历授权、不看只读模式）：**只读授权模式下报表照常生成发送**；`holds` 不得用于请求路径的写判断。
- 收件人在发送时过滤（`ReportRecipients`，每轮每租户一个 `UserScopes`）：账号启用且属于该租户、租户启用、邮箱非空，且在计划范围上持有该类型的数据权限（`UserScopes.allowedAtScope`；enforce 下全租户范围要求租户级持有，shadow 下 `.read` 一律可读）；**不看 `alarm_email_enabled`**、不需要 `report.read`；另填邮箱追加在后；按小写去重保留首次写法。租户停用时没有任何收件人（含另填邮箱）。

*权限与接口*
- 新权限点 `report.read`（全部内置角色）、`report.manage`（TENANT_OWNER、TENANT_ADMIN、PROJECT_ADMIN）；只写 `PermissionCatalog`。可见性同仪表盘（范围上持有 `report.read`）；写操作要求范围上的 `report.manage` **且**类型的数据权限，修改范围要求新旧两端都满足；下载要求计划当前范围上的 `report.read` **且**运行快照范围（`definition.scope`）上快照类型的数据权限（`ReportAccess.canDownloadRun`：计划范围改窄后，窄范围用户不能下载以前宽范围的文件；快照读不出范围或站点已删按全租户要求），运行列表的 `canDownload` 逐行同此。范围外或无权 404。网关把 `/api/v1/report-runs` 及其下路径按前缀登记为 `report.read`，资源 404 仍按数字 id。
- `/api/v1/report-schedules`：`GET`（分页缺省 10，`keyword` 字面匹配、`type`、`enabled`；视图带 `lastRun`（每页一次 `distinct on`）与 `permissions {manage, download}`）、`POST`（201）、`GET|PUT|DELETE /{id}`（`PUT` 整体替换，`expectedVersion` 与 `scope` 必填、`description` 省略即清除；`DELETE` 204）、`POST /{id}/enable|disable`、`POST /{id}/run`（202，返回运行视图）、`GET /{id}/runs`（缺省 10 条，顶层 `channelConfigured`）、`GET /recipients?type&scopeType&scopeCode&keyword`（最多 50 个；网关按写请求处理，只读模式 403，shadow 只给租户管理员）。请求体顶层、`scope`、`params` 严格读取（`UNKNOWN_FIELD`）；范围请求形状同仪表盘 `{type, projectCode | siteCode}`。
- 校验顺序：严格读取 → 字段 400（`INVALID_REQUEST` 带 `path`，含改类型、`INVALID_TIMEZONE`、`INVALID_EMAIL`、`TOO_MANY_RECIPIENTS`）→ 范围 404 `SCOPE_NOT_FOUND` → 参数 400 `INVALID_REPORT_PARAMS`（带 `path`）→ 收件人 400 `RECIPIENT_NOT_FOUND`（带 `username`）→ 版本 409 `REPORT_VERSION_CONFLICT`（带 `version`、`updatedByName`）→ 名称 409 `REPORT_NAME_EXISTS` → 数量 409 `TOO_MANY_SCHEDULES`（创建先锁租户行再计数）。
- 下载 `GET /api/v1/report-runs/{id}/file`：响应头同导出，文件名 `<名称>-<周期标签>.csv`（`\ / : * ? " < > |` 与控制字符换成 `_`），服务端解压后流式写出；没有文件 409 `REPORT_FILE_UNAVAILABLE`；中途内容损坏记 ERROR 并中断连接。每次下载一行 INFO。
- 计划增删改、启停、自动停用、立即运行、生成、发送各一行 INFO（id、名称、类型、操作人、行数、字节、收件人个数），不记内容、摘要、收件人地址与参数。

*邮件*
- `ReportMailChannel`，首个实现 `SmtpReportChannel`：只在配置了 `spring.mail.host` 时注册，复用 `spring.mail.*` 与 `conduit.notification.email.from`；多部分邮件，正文纯文本 UTF-8，附件 `text/csv; charset=UTF-8`（与下载内容相同，含 BOM）；每个收件人一封、一次提交，部分失败整次重试。
- 主题 `[报表] <名称> · <周期标签>`（经 `MailText.oneLine` 去控制字符）；正文为名称、类型、范围、周期（计划时区起止与时区名）、生成时刻、行数与摘要，设备状态注明「生成时刻的快照」；`conduit.notification.public-url` 非空时附 `<url>/reports/<计划 id>`。中文附件名经 RFC 2231 编码（Mailpit 回读确认）。

*界面*
- 菜单「报表」（`/reports`，`requires: 'reportRead'`，「仪表盘」之后）；详情 `/reports/:id`，面包屑「概览 / 报表 / <名称>」。
- 列表：关键字 / 类型 / 启用筛选同步 query；列含频率文案、下次运行、上次运行状态与原因、启用开关；停用原因以开关下方的行内文字显示（不用悬停提示）；只读身份开关换成只读标签。
- 编辑对话框 `ReportScheduleDialog`：类型编辑时只读；范围用 `OrgTreeSelect`（全租户 / 项目 / 站点，全租户只给租户级 `report.manage`），选站点时预填站点时区；参数区按类型切换（遥测产品 → 设备远程搜索 → 非 TEXT 测点，上限 20 / 8；改范围后逐台按新范围复查已选设备，范围外的移除并提示）；另填邮箱前端正则与服务端一致；收件人候选标「未填邮箱，收不到」，另填邮箱旁注外发；修改不带 `enabled`；409 版本冲突提示并重新加载。
- 详情：定义卡片与头部操作（编辑、启用 / 停用、立即运行、删除，确认框分别写明以你的权限生成、发给全部收件人、文件一并删除）；运行记录每页 10 条，状态中文（等待生成 / 生成中 / 待发送 / 已发送 / 失败 / 已跳过）、「下载」只按服务端 `canDownload` 显示（已含有文件与权限判断）；有未结束的运行且页面可见时每 5 秒刷新（`READY` 只在邮件通道已配置时算未结束，UI 侧规则）；`channelConfigured = false` 时提示「邮件通道未配置，报表只生成、不发送」。

*部署*
- Flyway V29 表结构、V30 演示；只改 server 与 web，server 与 web 一起升级；不新增部署变量（SMTP 复用 `spring.mail.*`，链接复用 `CONDUIT_PUBLIC_URL`），nginx 与 HAProxy 不改。没有 SMTP 时报表只生成不发送。
- 滚动升级期间旧 server 不认识新表、不执行报表；旧 server 删除被报表引用的项目 / 站点时撞外键返回通用错误。回滚到 V29 之前：三张表与数据留在库中不再使用；自定义角色的 `report.*` 权限行留在库中，旧版编辑这类角色会 400，须先删这些行或重新升级。步骤见各部署包的 `UPGRADING.md`。

*演示*
- V30（只在演示租户、按（租户，名称）存在即跳过）：华东电力运维「每日告警汇总」、西北新能源「光伏逆变器周报」（逆变器按 Key 前 20 台启用设备，测点 `pac`、`eday`；产品、测点或启用设备缺失时整条跳过）、华南水务「每日设备状态」；时区 Asia/Shanghai，收件人为该租户启用且有邮箱的用户（前 20）与另填 `<租户编码>-report@demo.conduit.local`。三条一律停用、`NO_OWNER`、`next_run_at` 为空，由「启用」确定负责人并在 Java 中算下次运行。步骤见 `deploy/demo/README.md`「报表计划演示」。

*已知限制*（spec 第 15.2 节、`docs/backlog.md`）
- 错过的周期只补最近一个、没有补跑指定周期；设备状态是生成时刻快照；InfluxDB 保留 30 天，31 天月份的月报第 1 天为空；半小时夏令时时区（如 Australia/Lord_Howe）日界可能落在小时桶中间。
- 每实例单线程顺序生成；内容存 PostgreSQL（上限情形每租户约 18 GB），对象存储留到 V0.8；邮件至少一次，认领按应用时钟，多实例须时钟同步；附件超过 10 MiB 需登录下载。
- 列表视图按行查站点所属项目（O(行数)）；并发删除范围或收件人时返回 500（同仪表盘）；遥测产品下拉只取前 100 个产品；编辑对话框缓存站点 / 产品数据。

**前端框架**

*侧栏*
- 分组侧栏按身份给出菜单；可收成图标，宽度 < 820px 自动收起；有浅色、深色两种风格。
- 分组为概览、组织管理、设备管理、告警、开放集成（数据推送、API 密钥 / 平台密钥、接入中心）、系统管理；新页面先放进已有分组，不轻易加组。分组可点标题折叠（缺省全部展开），记在 `conduit.ui` 的 `foldedGroups`（按分组 key，改 key 会丢掉用户的选择）；当前页面所在的分组折叠时标题高亮，「告警」折叠时待处理徽标移到标题上。
- 菜单放不下时用 `el-scrollbar` 滚动，滚动条悬停才显示。

*顶栏*
- 包含面包屑、外观设置、语言菜单（中文 / English，见「国际化」）、租户名、用户菜单。
- 代入租户时固定显示提示条；需改密码时弹出不可关闭的对话框。

*路由*
- `meta.scope` / `meta.requires` 由守卫统一处理。
- 浏览器标题为「<页面或对象名> · Conduit」；`ROUTE_META` 的标题与面包屑为词条键，渲染时按当前语言翻译。`/` 重定向到 `/home`，未知地址显示 404。

*主题与偏好*
- 主题：浅色 / 深色 / 跟随系统，深色基于 Element Plus 暗色变量。
- 偏好存 `localStorage` 的 `conduit.ui`（含界面语言 `locale`），读写失败时用默认值。ECharts 随主题与语言重建。

*设备详情*
- 信息卡 + 指标卡片：前 8 个数值测点画 1 小时迷你趋势线。
- 点击卡片进入 `?tab=history&props=<标识>`。
- 「控制」标签 `?tab=control` 下发指令，见「设备指令」；「影子」`?tab=shadow`；「凭据」`?tab=credential` 管理密钥（在线轮换、重置），见「设备开通与凭据」；「固件」`?tab=firmware` 升级固件，见「OTA 固件升级」。
- 头部「更多 → 退役」；退役设备常驻提示条并隐藏全部写操作。

*外壳与品牌*
- 应用外壳恰好一屏高，只有主区滚动；表格行高约 44px，1080p 屏下 10 行列表无需滚动。
- 品牌标志为 `ConduitLogo`（字母 C 信号），favicon 为 `public/favicon.svg`。

#### 开放 API

**开放 API**（V0.7-A，`2026-12-23-conduit-v0.7a-open-api-design.md`；包 `dev.conduit.server.apikey`；接入说明 `docs/guides/zh/open-api.md`）

*密钥*
- 密钥挂在租户用户名下（不做独立应用账号；需要不随人员变动的集成时由管理员建专用「集成账号」用户），权限 = **用户当前权限 ∩ 访问级别 ∩ 开放清单**；两档访问级别 `FULL`（同用户权限）/ `READ_ONLY`。
- 文本 `cdk_<keyId>_<secret>`：`keyId` 12 位 `[a-z2-7]`（60 位随机），`secret` 32 字节随机数 base64url 无填充（43 位），`SecureRandom`；库里只存 `key_id` 与 `secret_hash` = 小写 hex(SHA-256(secret))，常量时间比较；`key_id` 撞唯一约束最多重试 3 次。完整文本只在创建响应出现一次。
- 表 `api_key`、`api_call_log`（Flyway V31，只含表结构，都带 `tenant_id`、受租户过滤，不进 `TENANT_FREE_TABLES`）：密钥不物理删除（吊销 = `REVOKED`），随用户 / 租户删除级联，调用记录随密钥级联。
- 上限：每用户 10 把、每租户 200 把未吊销（含已过期未吊销），409 `TOO_MANY_API_KEYS`，先锁租户行再计数；名称 1～64 码点、无控制字符、本人未吊销的密钥中唯一（409 `API_KEY_NAME_EXISTS`，只由应用在租户行锁内保证）；`rateLimit` 缺省 `min(20, 上限)`、取值 1～`min(1000, conduit.api.tenant-rate-limit)`；`expiresInDays` ∈ {30, 90, 365, 730}，省略为 365，显式 null 为不过期；违例 400 `INVALID_REQUEST`（带 `path`），请求体严格读取（`UNKNOWN_FIELD`）。

*认证*（`ApiKeyAuthFilter`，不注册为 Bean，由 `SecurityConfig` 构造挂进 Security 链）
- 过滤器顺序：`ApiKeyAuthFilter → JwtAuthFilter → PasswordChangeGateFilter → ImpersonationLogFilter → PermissionGateFilter → 路径矩阵`。只处理 `/api/v1/**` 且 `Authorization` 以 `Bearer cdk_` 开头的请求，**完全跳过 `/api/v1/ota/download/**`**（升级令牌也是 Bearer + base64url）；`JwtAuthFilter` 对 `Bearer cdk_` 一律跳过，其他路径上的 `cdk_` 值按未认证处理。路径变形（`..`、编码的分隔符、分号）由 Spring Security 防火墙在过滤链之前 400。
- 校验（`ApiKeyAuthenticator`，每请求一次 SQL，不缓存，认证例外用 `JdbcTemplate`，另要求 `k.tenant_id = u.tenant_id`）：格式 → 存在 → `ACTIVE` → 未过期（数据库时间）→ 用户启用 → 租户启用 → secret 哈希相等；任一不满足 401 `API_KEY_INVALID`「API 密钥无效、已吊销或已过期」，原因只进指标 `conduit.api.auth{result}`（`ok` / `malformed` / `not_found` / `revoked` / `expired` / `user_disabled` / `tenant_disabled` / `bad_secret`），每原因 WARN 每分钟最多一条，只记清洗过的 keyId 与 IP。回源出错（数据库不可用）503 `API_KEY_AUTH_UNAVAILABLE`「认证服务暂时不可用，请稍后重试」（WARN 每分钟一条），不审计。
- 通过后以用户身份（`ROLE_<角色>`、绑定租户、无会话 id 与代入、改密码标记与授权版本取库中值）继续：被要求改密码的用户 403 `PASSWORD_CHANGE_REQUIRED`；shadow 路径矩阵、enforce 权限网关与 SQL 范围照常。最后使用时间与 IP 在开放清单、访问级别与限流都通过之后同步更新：认证查询已读出 `last_used_at` 是否在 60 秒内（数据库时间），是则不发 UPDATE，带条件的 UPDATE 只作多实例兜底，失败只 WARN。绑定租户之后的每一步都在 `try` 内，`finally` 中审计异常只记 WARN、不掩盖业务异常，`TenantContext` 无条件清理。
- 业务之前依次：开放清单（403 `API_KEY_PATH_NOT_ALLOWED`，`/api/v1/openapi.json` 单独放行）→ 访问级别（只读密钥对写请求 403 `API_KEY_READ_ONLY`，读写判定共用 `PermissionGateFilter.isRead`，另允许 `POST /api/v1/batch-jobs/preview`；导入预览 `dryRun=true` 按写处理；带只读密钥的 `OPTIONS` 按写 403）→ 限流。两种 403 不消耗限流额度。指标 `conduit.api.requests{result=ok|rate_limited|forbidden}`（forbidden = 清单外或只读拒绝）。

*开放清单*（`OpenApiCatalog`，认证、文档、测试共用）
- `/api/v1/` 之后等于或以「前缀 + `/`」开头：`products`、`codecs`、`devices`、`device-imports`、`device-stats`、`device-exports`、`telemetry`、`alarms`、`alarm-rules`、`batch-jobs`、`organization`、`customers`、`projects`、`sites`、`assets`、`dashboards`、`report-schedules`、`report-runs`、`overview`；排除 `projects/{code}/members` 及其下。身份、权限、密钥与平台接口（`auth`、`me`、`api-keys`、`platform`、`users`、`roles`、`authorization`、`invitations`）不开放，防泄露的密钥自我扩权或续命。

*限流*（`RedisApiKeyRateLimiter`）
- 按密钥 `rate_limit` 与按租户 `conduit.api.tenant-rate-limit`（缺省 200，部署变量 `CONDUIT_API_TENANT_RATE_LIMIT`）每秒固定窗口：一段 Lua（参数为两个键前缀与密钥上限）先对 `conduit:api:rl:k:{keyId}:{秒}` `INCR`，**只有密钥计数不超过它自己的上限时才对 `conduit:api:rl:t:{tenantId}:{秒}` `INCR`**（一把密钥狂刷时它自己的 429 不占租户额度，同租户其他密钥不被饿死；租户之间互不影响），首次 `EXPIRE 2`，秒取 Redis `TIME`，一次往返。**键名在 Lua 内拼出、不在 KEYS 中，只适用于非 Cluster 的 Redis**（三种部署形态含哨兵都满足；将来上 Redis Cluster 须改成 hash tag 或客户端传键）。
- 超限 429 `RATE_LIMITED`「请求过于频繁」+ `Retry-After: 1`，被拒也计入密钥计数；响应头 `X-RateLimit-Limit` / `X-RateLimit-Remaining`（≥ 0，429 时为 0）。Redis 出错或脚本返回意外结果（任何运行时异常）放行、不带限流头，计 `conduit.api.ratelimit.errors`、WARN 每分钟一条。秒边界可短时 2 倍。限流在认证之后，**挡不住带密钥（含无效密钥）的洪水对 PostgreSQL 的认证查询**（已知限制）。

*调用审计*（`ApiAuditQueue` + `ApiAuditWriter`）
- 认证通过的每个请求（含 403、429，异常逃出时状态记 500）在 `finally` 中入有界队列（`queue-capacity` 10000，满了丢弃计 `conduit.api.audit.dropped`）：方法、路径（`getRequestURI()`，控制字符换 `_`，截断 256）、状态、耗时、IP（`getRemoteAddr()`，不解析转发头）、调用时刻（应用时钟）；**不记查询串、请求体、响应体与头**；401 / 503 不审计。
- 守护线程 `api-audit-writer`（SmartLifecycle）每 `flush-interval` 1 秒或攒满 `batch-size` 500 条 `JdbcTemplate.batchUpdate`（`insert … select … where exists (api_key)`，密钥刚被删只跳过那一行），失败整批重试 3 次（间隔 1 秒）后丢弃计数；停止时排空最多 5 秒；保留 `retention` 30 天，启动后首轮及每 24 小时每批删 5000 行。尽力而为，崩溃丢最多一批。仪表 `conduit.api.audit.queue`。

*管理接口与权限*
- `/api/v1/me/api-keys`（本人，JWT）：`GET`（缺省 10 条）、`POST`（201，`{key, token}`）、`POST /{id}/revoke`（已吊销 409 `API_KEY_REVOKED`，非本人 404）、`GET /{id}/calls`（缺省 20 条，`status` = `2xx` / `4xx` / `5xx`）；不需要权限点，只读成员也能建；平台管理员与代入身份在这组接口上一律 403 `API_KEY_NOT_ALLOWED`「平台管理员与代入身份不能创建 API 密钥」。
- `/api/v1/api-keys`（本租户全部）：`GET`（`keyword` 名称或 keyId 字面匹配、`status` = `ACTIVE` / `REVOKED`（其他 400）、`username`（不存在为空页），视图带所属用户）、`POST /{id}/revoke`、`GET /{id}/calls`；不能替他人创建。新权限点 `apikey.manage`（随全部权限给 TENANT_OWNER、TENANT_ADMIN），网关登记并加入 `tenantOnly`（单个密钥越权 404、集合 403），shadow 下 `SecurityConfig` 含 GET 只许租户管理员。代入的平台管理员按权限照常可用（可吊销泄露密钥，`revokedByName` 为其用户名），界面对代入身份不显示该页。
- 视图两处同形，从不含 secret 或哈希；列表响应顶层 `maxRateLimit` 供界面限制输入。创建 / 吊销各一行 INFO（keyId、名称、访问级别、操作人）；日志绝不记 token、secret、哈希、`Authorization` 头。

*OpenAPI 文档*（`OpenApiConfig`）
- springdoc `springdoc-openapi-starter-webmvc-api`（不含 UI），`springdoc.api-docs.path=/api/v1/openapi.json`，不分组；`OpenApiCustomizer` 用 `OpenApiCatalog.allows` 删除清单外的路径并清理不再引用的 Tag 与数据结构（`/v3/api-docs` 不存在，没有可取到未过滤全集的地址）。标题「Conduit IoT 开放 API」，版本取 `build-info`（取不到为 `v1`），`servers` 固定 `/`，全局 HTTP Bearer（`cdk_…`）。开放清单内控制器加 `@Tag`，`@Operation` 摘要可选；以 `JsonNode` 严格读取的请求体在文档中是空结构（backlog）。
- 任何已认证身份可下载（含平台管理员与密钥，密钥访问同样限流、审计），未认证 401；权限网关跳过该路径。springdoc 自带的 `/api/v1/openapi.json.yaml` 内容同样经过过滤，但不享受单独放行：shadow 下租户用户 JWT 可取，密钥 403 `API_KEY_PATH_NOT_ALLOWED`，平台管理员 403，enforce 下权限网关失败关闭 403 `FORBIDDEN`。

*错误码*（终审修复，所有者要求每个错误都带稳定的 `code`）
- 权限网关拒绝的 problem：异常自带的码透传，否则 403 `FORBIDDEN`、404 `NOT_FOUND`（`PermissionGateFilter.problemCode`）；Spring Security 未认证 401 `UNAUTHENTICATED`「未认证或登录已过期」、拒绝 403 `FORBIDDEN`「无权限」。对 JWT 用户是新增字段，中文 `detail` 不变。国际化 A 起业务层错误也一律带码、`detail` 随 `Accept-Language`（见「国际化」）。前端 `apiKeyErrorMessage` 有码时直接显示后端 `detail`（`INVALID_REQUEST` 带已知字段 `path` 且 `detail` 未含字段名时加字段名前缀），无响应体时按状态码取词条兜底。

*界面*
- 「开放集成 → API 密钥」（`/api-keys`，`requires: 'apiKeys'`：所有租户用户，平台管理员与代入身份不显示也不能进入），标签「我的密钥」/「全部密钥」（租户级 `apikey.manage`，与 query `tab` 双向同步，前进 / 后退切换标签，无权时去掉残留的 `?tab=all`）；创建对话框（访问级别说明、限流上限取 `maxRateLimit`、有效期含不过期）、结果视图只显示一次完整密钥并在关闭前确认、吊销确认、调用记录抽屉（分页 20）、「下载 OpenAPI 文档」（axios Blob，`conduit-openapi.json`）与「接入说明」（curl 示例）。错误经 `apiKeyErrorMessage`：有码时显示后端 `detail`（`INVALID_REQUEST` 带已知字段 `path` 且 `detail` 未含字段名时加字段名前缀），无码时按状态码取词条兜底，不展示无码响应的 `detail`。页头另有「接入说明」（接入中心「系统接入」标签）与「在线文档」（「接口文档」标签），原 curl 示例按钮改名「调用示例」。
- 「开放集成 → 接入中心」（`/access`，2026-12-23 补充，`2026-12-23-conduit-v0.7a-access-center-design.md`；两份说明随界面语言，见「国际化 B」）：不设 `scope` / `requires`，平台管理员、租户用户、代入身份都显示（总在「系统管理」末尾，图标 `Guide`）；四个标签与 query `tab` 双向同步（`quick` 缺省不写入、`device`、`api`、`docs`，非法值回落快速开始）。快速开始为设备接入五步与系统接入三步，跳到页面的按钮按 `accessRedirect` 与 `canRead` 显示。设备接入 / 系统接入以 Vite `?raw` 在构建时导入 `docs/guides/zh/device-integration.md` / `docs/guides/zh/open-api.md`（界面与仓库是同一份文档，两份文档面向外部读者措辞，不写仓库路径、类名、部署变量与内部组件名），`markdown-it` 15.2.1 渲染（`html: false`、`linkify: false`、`typographer: false`）；链接按 `utils/docLinks.rewriteDocLink` 改写：两份文档互链（含锚点）跳标签并滚动、`../../images/reliable-uplink.svg` 用打包资源、http(s) 新窗口 `noopener noreferrer`、其余相对链接（spec、测试报告、`authorization.md` 等）为纯文本；h2 / h3 锚点与 GitHub 规则一致（同名追加 -1、-2，且不与已有 id 撞车，`createSlugger`），页内滚动（2026-12-24 所有者确认）：页头与标签栏固定，只有当前标签的内容区（`components/access/ScrollArea.vue`）滚动，下滚 150px 后出现「回到顶部」；宽屏（≥ 1200px）右侧目录列始终可见、列 h2 并高亮当前章节，窄屏隐藏；跳转锚点带 nonce，先等 query 切换完成、文档所在标签可见后才滚动，同一锚点再次跳转会再滚动。`vite.config.ts` 在缺省之外只放开 `docs/` 的读取；web 镜像源码构建同时复制这两份文档与示意图。旧地址 `/api-docs` 重定向到 `/access?tab=docs`。接入中心为独立懒加载 chunk（含 markdown-it 与两份文档），swagger-ui 另在自己的 chunk。
- 接入中心「接口文档」标签（`components/access/ApiDocsPanel.vue`，原 2026-12-23 内置接口文档页 `2026-12-23-conduit-v0.7a-api-docs-page-design.md` 并入）：经 axios 取 `/api/v1/openapi.json`，动态加载 `swagger-ui-dist` 5.36.0（ES 打包产物与样式，独立 chunk，不进主包）以 `spec` 渲染（不传 `url`，`deepLinking` / `tryItOutEnabled` / `persistAuthorization` / `showMutatedRequest` 关闭、全部折叠；后者使试调后的 curl 片段不含注入的登录令牌）；`requestInterceptor`（`utils/swaggerAuth.withLoginToken`）在请求没有 `Authorization` 时补当前登录令牌、不覆盖 Authorize 里填的 `cdk_…` 密钥，没有 `Accept-Language` 时补当前界面语言（国际化 A），令牌只在内存、卸载时清空渲染节点；试调经 fetch 不经 axios，401 不自动续期（说明文字提示刷新页面）。文档加载失败按 `apiKeyErrorMessage`、组件加载失败「接口文档组件加载失败，请刷新页面重试」，均可重试；渲染区固定白底（swagger-ui 只有浅色样式，CSS 变量规则的唯一例外），隐藏 Servers 下拉。纯前端，后端不变。
- 平台管理员菜单「租户」同期更名为「租户管理」。

*平台密钥*（V0.7-A 补充，`2026-12-24-conduit-v0.7a-platform-api-keys-design.md`；使用说明 `docs/guides/zh/platform-api.md`）
- 只有平台管理员本人能创建（代入不行），文本 `cdp_<keyId>_<secret>`，格式与存储规则同租户密钥；独立表 `platform_api_key` / `platform_api_call_log`（Flyway V33，没有租户）。`expiresInDays` ∈ {7, 30, 60, 90}，省略 30，null 为 400，库约束兜底 90 天；`rateLimit` 1～50，缺省 10；全平台 20 把有效密钥、有效密钥中名称唯一，**已过期的不占数量与名称**，创建以事务级咨询锁串行化。
- `ApiKeyAuthFilter` 按前缀选 `ApiKeyScheme`（租户 `TenantApiKeyScheme` / 平台 `PlatformApiKeyAuthenticator`），限流、审计、错误码共用。校验每请求回源：格式 → 存在 → 未吊销 → 未过期 → 创建人启用 → 创建人仍是没有租户的平台管理员 → secret。身份为创建人，**不绑定租户**；`JwtAuthFilter` 同样跳过 `Bearer cdp_`。
- 范围 `PlatformApiCatalog`：按**方法 + 路径**逐个登记，只有总览、租户列表 / 新建 / 改名、规则运行时状态、总线扩容、数据重放三个，加两份接口文档。**不开放**：停用 / 启用 / 删除 / 进入租户、重置租户管理员密码（重置后可登录该租户，等于绕过不能进入租户）、租户用户名单（个人信息）、单台设备自检计数、平台密钥管理。新增平台接口必须在 `PlatformApiKeyIT.CLOSED` 或登记表中归类，否则测试失败。两类密钥互相越界都是 403 `API_KEY_PATH_NOT_ALLOWED`。
- 限流键 `conduit:api:rl:pk:{keyId}:{秒}` 与合计 `conduit:api:rl:p:{秒}`（`conduit.api.platform-rate-limit` 100）；通过过滤器的写请求结束时另记一行 INFO（keyId、方法、路径、状态码、创建人）；指标 `conduit.api.platform.auth{result}` / `conduit.api.platform.requests{result}`，租户密钥的指标不变。
- 管理接口 `/api/v1/platform/api-keys`（`GET`、`POST`、`POST /{id}/revoke`、`GET /{id}/calls`）：所有平台管理员共同管理全部密钥。
- 平台接口文档 `GET /api/v1/openapi.json/platform`（springdoc 分组 `platform`），只给平台管理员与平台密钥；springdoc 自动开的其他分组地址与 YAML 变体（`openapi.json.yaml/platform`）在 `SecurityConfig` 一律 `denyAll`，否则会落到通用 GET 规则、让租户用户取到平台文档。租户接口文档不变。
- 界面 `/platform-api-keys`（`scope: 'platform'`），创建对话框与调用记录抽屉和租户页共用（`platform` / `source="platform"`）；接入中心「接口文档」对平台管理员多「平台接口 / 租户接口」切换，缺省平台接口。
- 演示 `deploy/demo/platform-api-demo.py`（不改任何租户与总线）。只改 server 与 web、一起升级，全部 server 升级完成前不要发放；回滚后密钥失效、表留在库中。

*配置与部署*
- `conduit.api.*`：`tenant-rate-limit` 200（`${CONDUIT_API_TENANT_RATE_LIMIT:200}`，三个部署包 `.env` 示例）、`default-rate-limit` 20、`platform-rate-limit` 100、`audit.queue-capacity` 10000、`audit.flush-interval` 1s、`audit.batch-size` 500、`audit.retention` 30d；非正启动失败，除第一项外只供测试调小。
- 只改 server 与 web，server 与 web 一起升级；nginx 已透传 `Authorization`，HAProxy 不改。滚动升级期间旧 server 把 `Bearer cdk_…` 当 JWT 401，全部 server 升级完成前不要发放密钥。之后调小 `CONDUIT_API_TENANT_RATE_LIMIT` 不改写已有密钥存的 `rate_limit`（租户上限照常生效，单把密钥实际不超过租户上限）。回滚到 V31 之前：两张表留在库中、已发放的密钥失效；自定义角色里的 `apikey.manage` 行会让旧版编辑该角色 400，须先删（见各部署包的 `UPGRADING.md`）。**公网暴露须在入口配 TLS**（密钥经请求头明文传输，不做签名）。
- 演示：无种子（密钥明文不能入库），`deploy/demo/api-demo.py` 现建只读密钥演示读接口、403、429 与调用记录（`deploy/demo/README.md`「开放 API 演示」）。

*已知限制*
- 固定窗口秒边界 2 倍，租户合计不区分接口轻重；审计尽力而为；来源 IP 经代理时是代理地址、没有 IP 白名单；每请求一次 PostgreSQL 校验未压测，限流挡不住带（无效）密钥的洪水对数据库的查询；文档摘要不全、严格读取的请求体为空结构；没有签名、幂等键、OAuth2、细粒度作用域（roadmap V0.7 / `docs/backlog.md`）；集成账号出现在指派候选人等用户列表中。

#### 数据推送

**事件推送**（V0.7-B 第一批，`2026-12-24-conduit-v0.7b-webhooks-design.md`；包 `dev.conduit.server.webhook`；接收说明 `docs/guides/zh/open-api.md` 第 11 节）
- 界面名「数据推送」（`/push`），接口 `/api/v1/webhooks`，权限点 `push.manage`（租户级，读写同码；进入租户的平台管理员可用，不在 API 密钥开放清单）。每租户 10 个。
- **待发记录由数据库触发器写**（V35，`alarm_event` 每插入一行）：时间线有四处写入，用触发器才一处不漏且与告警同事务。新增时间线事件类型时要同时看触发器是否该推；触发器与上下线写入都对推送行 `for key share`，删除推送先停用再分批删记录，否则并发删除会让告警回滚。上下线由规则运行时处理器 `push.presence` 写（不经入库流水线）；状态变化才推，规则引擎关闭的实例上没有。
- 发送器 `WebhookDispatcher`：`skip locked` 认领，`next_attempt_at` 兼作租约令牌；每台 server 每个推送同时 4 个请求、每租户 4 个推送、合计 32 个推送，慢的地址只占住自己。同一条告警（设备）按先后，前一条没定不发后一条。至少一次，按 `id` 去重，重试正文不变。
- 失败按 10 秒、30 秒、1、5、15、30 分钟、之后每小时重试到事件后 72 小时。连续失败 10 次为异常，只取最久没试过的一条每 1～30 分钟试探，恢复即补发。单条试满 10 次而推送当时不是异常、连续失败未到门槛（期间有别的成功过）才记失败，整体宕机时不按次数放弃；恢复时把已试次数压到 7，至少再试 3 次。积压上限 1 万条，放弃最早的。记录保留 30 天。
- 签名 `v1=` HMAC-SHA256（时间戳 + "." + 正文）；密钥与 `Authorization` 以 `CONDUIT_JWT_SECRET` 派生的密钥加密存库，**换掉它后须逐个重新生成**；重新生成后 24 小时双签名；换目标主机必须重填 `Authorization`。
- **出站地址在建立连接时检查**（防 DNS 重绑定）：缺省只允许公网 https，`CONDUIT_PUSH_ALLOWED_NETWORKS` 放行内网网段，本机与链路本地地址永远禁止；不跟随重定向、不走系统代理。后续任何由租户填写地址的出站功能都必须用 `NetworkRules` / `WebhookHttpClient`。
- 配置 `conduit.push.*`：`allowed-networks` 空、`poll` 2s、`connect-timeout` 3s、`request-timeout` 10s、`retention` 30d、`dispatcher-enabled` true。演示 `deploy/demo/webhook-demo.py`，无预置数据。
- 已知限制：推送异常不发邮件、只在页面显示（所有者定）；不同告警之间不保证先后；三台 server 出口 IP 不同；规则引擎关闭时没有上下线推送。

**数据转发**（V0.7-B 第二批，`2026-12-25-conduit-v0.7b-data-forwarding-design.md`；包 `dev.conduit.server.forward`，发送方式在 `forward.sender`；接收说明 `docs/guides/zh/open-api.md` 第 12 节）
- 数据推送页的「数据转发」标签（`/push?tab=data`），接口 `/api/v1/data-forwards`，权限同事件推送（`push.manage`）。每租户 5 个；方式 HTTP / KAFKA / MQTT 创建后不可改；筛选为一个或全部产品、其中的测点、项目 / 站点。
- **取数随规则运行时的存档提交**：`CheckpointTap`（实现 `ForwardTap`）收下每条属性事件，攒下的批次与存档（含交接）同一事务写入，因此换主与重放不漏写、不重写。送达延迟约 5～10 秒。写入语句必须带 `for key share` 并在转发已删除、停用时一行不写，**不得因业务原因让存档失败**（会拖住同一条流上的告警）；读不到设备归属时抛出、从存档重放。每批最多 500 条、1 MB；单流攒满 8 MB 或本实例合计 64 MB 提前存档。
- 正文为每行一条 JSON 的 gzip，发送时原文转出、不重新序列化。所选测点一个都没有的数据不发，缺测的测点不出现。遥测重放不触发转发；规则引擎关闭的部署没有数据转发。
- 发送器 `ForwardDispatcher`：重试、异常与试探同事件推送，**不保证先后**；每个转发同时 4 批，每租户 4 个转发，每台 server 16 个。**用平台线程**：Kafka 客户端在监视器里等待，会钉住虚拟线程的载体线程、拖住入库。
- 空间上限 `CONDUIT_FORWARD_MAX_BACKLOG`（每个转发，缺省 1 GB，待发与失败合计）：超出时先清最早的失败数据，再丢最早的积压；每批另计 600 字节的行与索引开销。送达后清空数据、记录留 3 天；失败的连同数据留 30 天、可重新发送，数据清理后记录再留 3 天；停用即清空积压。积压满 64 批时每分钟把从没发送过的小批合并（发送过的不动：同一编号的内容不能变），收尾与合并在单独线程上。
- Kafka：`GuardedKafkaProducer` 放在 `org.apache.kafka.clients.producer` 包，用内部接口替换域名解析，使对方告知的服务器地址在连接前也经 `resolvePermitted` 检查；同时限制单个应答 8 MB（登录阶段由 `LimitedSaslChannelBuilder` 检查）与 SCRAM 迭代 100 万次：客户端按对方给的长度直接分配内存，地址误填成网站时 `HTTP` 会被当成 1.2 GB，整个 server 内存耗尽退出。生产者在后台线程关闭。**升级 kafka-clients 后必须通过 `KafkaForwardSenderTest`**。只由固定几项设置拼配置，不接受自由参数。MQTT 为 3.1.1、QoS 1、随机 clientId，主题可用 `{deviceKey}`、`{productKey}`。
- 换目标或关闭 TLS 必须重填已保存的凭据。`conduit.forward.*`：`max-backlog` 1GB、`poll` 2s、`sent-retention` 3d、`failed-retention` 30d、`dispatcher-enabled` true。演示 `deploy/demo/forward-demo.py`。
- 实测 2.5 万台真实画像全部转发（2026-12-25）：入库守恒、p99 44 ms（关转发 42 ms），server CPU 0.85 核（关 0.57），全部一次送达、无重复，延迟中位 3.9 秒。
- 已知限制：设备很多时积压撑不满 72 小时；不支持自签证书、双向 TLS、Kafka OAuth / Kerberos；设备改名后最长约 6 分钟仍带旧名。RabbitMQ 等有客户需要再加（只需实现 `ForwardSender`），不做直写客户数据库（所有者定）。

#### 配置迁移

**配置迁移**（V0.7-C，2026-12-25 由「配置导入导出」改名，界面与文档一律用新名、接口路径不变；`2026-12-25-conduit-v0.7c-config-transfer-design.md`；包 `dev.conduit.server.transfer`；接口说明 `docs/guides/zh/open-api.md` 第 13 节）
- 「系统管理 → 配置迁移」（`/config-transfer`），接口 `GET /api/v1/config-export`、`POST /api/v1/config-import/preview`、`POST /api/v1/config-import`；权限点 `config.transfer`（租户级，项目管理员不开放，所有者定），另须有所选内容各自的权限。API 密钥可用、但不能带角色（防扩权），只读密钥可导出与预览。
- 一个 JSON 文件（`conduit-config`，版本 6，能读旧版本）：组织、自定义角色、产品（含物模型与服务）、告警规则、仪表盘、报表计划；对象之间只用编码、产品 Key、名称引用，**不含设备、用户、密钥、邮箱与收件人**。新增可配置的业务对象时考虑是否加进来；改结构要加大版本并能读旧版本。
- **预览与导入是同一段代码**：一个租户事务里真做一遍，每项一个保存点，预览最后撤销；导入须带预览的摘要，不同则 409 `CONFIG_PREVIEW_STALE`。逐项调用业务服务，不直接写表。保存点退回后要清 MyBatis 一级缓存；事务内物模型经 `ThingModelCache.withLookup` 直读，提交后再清缓存。
- 只新建和更新、从不删除。对应方式：编码；产品先 Key 后名称；规则按产品 + 名称；仪表盘与报表按名称。产品 Key 全平台唯一，被占用时生成新的并替换规则、仪表盘、报表里的引用。
- 新规则缺省停用、新报表一律停用；覆盖时保留目标里的启停状态、告警邮箱与收件人。
- 每台 server 同时最多 2 个预览或导入（429 `CONFIG_IMPORT_BUSY`，每个都占一个数据库连接到做完）。**租户与产品行锁（`TenantMapper` / `ProductMapper.lockById` 等）一律用 `for no key update`**：导入会持有十几秒，用 `for update` 会挡住该租户带外键的插入（告警等），进而让规则流续租超时、整台 server 丢流。
- 上限 10 MB、3,000 项；nginx 与 HAProxy 对导入路径放宽到 300 秒。没有 Flyway 迁移；演示 `deploy/demo/config-demo.py`。

#### 国际化

**国际化 A：界面与报错**（`2026-12-23-conduit-i18n-a-ui-errors-design.md`；后端 `dev.conduit.server.web` 与 `config.I18nConfig`，前端 `src/i18n`、`src/locales`；术语表 `docs/reference/i18n-glossary.md`）

*语言与解析*
- 只有 `zh-CN`（缺省）与 `en`。后端只看请求头 `Accept-Language`（`ConduitLocaleResolver`，Bean 名 `localeResolver`）：权重最高的首选条目主语言为 `en`（`en`、`en-US`、`en-GB;q=0.8` 为首选）取英文，其余一切（缺失、`zh-TW`、`fr`、`*`、格式错误）取中文。直接解析请求头、不用 `request.getLocales()`（后者缺省值随部署主机语言变化）；不读账号保存的语言。不带该头的调用方（含现有脚本）得到中文，与之前一致。
- 后台任务（邮件、报表）按相关账号的语言，见下文「国际化 B」。

*错误目录*
- 每个接口错误都带 `code`（problem 属性恒写入）；`detail` 由 `ErrorMessages` 按请求语言从 `i18n/messages_zh_CN.properties` / `messages_en.properties`（UTF-8，`ResourceBundleMessageSource`，不回落系统语言、始终按 MessageFormat 处理）生成。
- `ApiException` 不再接受文字，只带码、目录键与参数：`of(status, code)`、`of(status, code, variant, args…)` 与按状态的便捷方法 `badRequest` / `notFound` / `conflict` / `forbidden` / `unauthorized` / `unavailable`（「码」与「码 + 变体 + 参数」两种重载）；`recode(source, status, code)` 换码时沿用原异常的键与参数（批量任务把单台调用的错误换成 `INVALID_PAYLOAD`）；`badRequestJoined(code, messages)` 把多条校验说明逐条本地化后以「；」/ `; ` 连接。`with(key, value)` 附加属性不变。`getMessage()` 为「码 键 参数」（供日志），不含本地化文字。
- 目录键：`error.<CODE>`（单句）或 `error.<CODE>.<变体>`（同码多句，变体小驼峰英文，如 `error.INVALID_REQUEST.bodyEmpty`）；逐行 / 逐项说明 `message.<区域>.<变体>`；Bean Validation `validation.<名称>`（注解写 `{validation.xxx}`，`LocalValidatorFactoryBean` 走同一 `MessageSource`；**内建约束 `@NotBlank` / `@Min` / `@Max` / `@Size` / `@Pattern` 等也必须写目录键**，否则文字来自 Hibernate 自带消息包、按 JVM 缺省语言回落，英文请求可能拿到中文，源码扫描测试 `MessageKeyUsageTest` 拦截）。参数 `{0}`、`{1}`，只放原始值（数字、Key、编码、用户录入的名称、标识符）；需翻译的片段写进句子或拆成变体。数字参数按 `String.valueOf` 输出（不加千分位），集合参数中文以「、」、英文以 `, ` 连接；文本中的单引号一律写成 `''`。
- 现有错误码一律保留原名；原本没有码的抛出点按语义新建 `<资源>_<原因>`（如 `SITE_NOT_FOUND`），通用「资源不存在」用 `NOT_FOUND`。enforce 下「范围外」与「不存在」用同一个码与同一句文字，不可借码探测资源是否存在。中文目录文字与迁移前的 `detail` 逐字相同（含动态部分）；英文用词以术语表为准、不含中文。
- 状态默认码：`BAD_REQUEST`、`UNAUTHENTICATED`、`FORBIDDEN`、`NOT_FOUND`、`CONFLICT`、`TOO_MANY_REQUESTS`、`SERVICE_UNAVAILABLE`、`INTERNAL_ERROR`，另有 `METHOD_NOT_ALLOWED`（405）、`NOT_ACCEPTABLE`（406）、`PAYLOAD_TOO_LARGE`（413）、`UNSUPPORTED_MEDIA_TYPE`（415），其他状态为 `HTTP_<状态码>`（文字取 `error.HTTP_ERROR`）。
- 缺键：`detail` 为码本身并记 WARN（同一码每小时最多一条），不抛异常。

*全局处理与过滤器层*
- `GlobalExceptionHandler`：业务异常按自带的状态、码、参数；请求体 Bean Validation 失败、请求体不可读 / 字段类型不符、缺查询参数、参数类型不符、方法校验 `ConstraintViolationException`（原为 500）统一 400 `INVALID_REQUEST`（带字段 `path`，现有严格读取器的 `UNKNOWN_FIELD` 不变）；其余 Spring MVC 标准异常（405、未映射路径 404、415 等）补状态默认码并换成目录文字；数据库约束冲突 409 `CONFLICT`（「操作与现有数据冲突」，唯一键「资源已存在」）；兜底 500 `INTERNAL_ERROR`（不暴露异常文本），但 Spring Security 异常、流式写出中途放弃与已提交的响应原样重抛。全部响应显式设内容类型 `application/problem+json;charset=UTF-8`（不随 `Accept` 协商；不设时 Spring 协商出不带 charset 的 `application/problem+json`）。
- 过滤器层不经 MVC：Spring Security 入口点与拒绝处理、`PasswordChangeGateFilter`、`PermissionGateFilter`、`ApiKeyAuthFilter` 一律经 `ProblemWriter`（按请求解析语言，取代 `SecurityConfig.writeProblem`）。problem 内容类型同为 `application/problem+json;charset=UTF-8`。
- MVC 之外（Servlet 容器转 `/error`、过滤器里意外抛出的异常）由 `ProblemErrorController` 输出同样形状的 problem（国际化 B）。
- 逐行 / 逐项说明：批量导入行错误 `RowError.message`、物模型导入 `ItemErrorsException` 的逐项 `message` 是 `LocalizedMessage`（键 + 参数），由 `LocalizedMessageModule` 在 Jackson 序列化时按请求语言本地化（请求之外缺省中文），JSON 形状不变；预览（200）与错误（400）同一机制。逐项 `reason` 码不变。
- 批量任务按码分支的逻辑（`BatchJobRound.payloadReason` / `rejectedByCall`、`BatchJobService` 的 `INVALID_PAYLOAD` 换码）只认基线已有的码集合 `LEGACY_REASON_CODES`，新码不改变明细原因与接口错误码（源码扫描测试冻结）。

*前端*
- `vue-i18n` 精确版本 `11.5.3`，`legacy: false`。词条 `src/locales/zh-CN.ts`（类型基准）与 `en.ts`（必须满足同一类型，编译期发现缺键），按模块分组（`common`、`errors`、`route`、`breadcrumb`、`menu` 与各业务模块），插值 `{name}`，复数用 vue-i18n 语法。非组件模块在调用时经 `t` 取文字，不得在模块顶层求值缓存（导入时求值会冻结语言）；枚举标签表用 `lazyLabels`。
- `setLocale(locale)` 一次完成：vue-i18n 当前语言、`<html lang>`、Element Plus 语言包（`el-config-provider` 与应用级提供，编程式消息框也跟随）、全部 Axios 实例的 `Accept-Language`、本机偏好 `conduit.ui` 的 `locale` 字段。ECharts 用内置 `ZH` / `EN`（`utils/echarts` 的 `chartLocale()`），语言变化时与主题一样重建；日期、数字、相对时间用 `Intl` + 当前语言（`intlLocale()`），不再写死 `'zh-CN'`。
- 语言入口：顶栏「外观设置」旁与登录页右上角的 `LanguageMenu`（「中文」「English」用自称、不翻译，`src/i18n/languages.ts`），个人设置中可改（与顶栏一样立即生效、单独保存，不随对话框「保存」提交）。切换立即生效、不刷新；已登录时同时 `PUT /api/v1/me {locale}`，失败提示「语言偏好保存失败」并保持已切换的语言（`useLanguageSwitch`）。启动按本机偏好；每次签发会话（登录、用 refresh Cookie 恢复、进入 / 退出租户、改密码）后账号 `locale` 非空即切换并写本机偏好，为空沿用本机，本人登录前在登录页选过的（`chosenLocale`，只在内存）存到账号，不得用本机偏好推断（共用浏览器）；后台续期不改语言。
- 错误展示：有 `code` 的响应直接显示后端 `detail`（`api/errors.ts` 的 `problemMessage`）；没有响应、无响应体等取词条 `errors.*` 兜底；懒加载页面的 chunk 取不到时 `router.onError` 提示 `errors.chunkLoad`（`router/chunkError.ts`）。各模块的错误函数一条规则：显示后端 `detail`，前端文字只用于后端 `detail` 不含的上下文补充——`alarmErrorMessage` 即 `problemMessage`（不再按码另给文字），`apiKeyErrorMessage` 只在 `INVALID_REQUEST` 带已知 `path` 且 `detail` 未含字段名时加字段名前缀。
- 确认框一律用 `utils/confirm.ts` 的 `confirmAction`（编程式 `ElMessageBox.confirm` 不在 `el-config-provider` 内，由它按当前语言补按钮文字；英文为「OK」/「Cancel」）。
- 测试：vitest 全局 setup 固定 `zh-CN`，主要页面另有英文渲染用例。

*守护测试*
- 前端 `noHardcodedChinese.spec.ts`：`src` 下非测试的 `.vue` / `.ts` 去掉注释后不得含中文（中日韩表意文字含扩展 A 区、全角标点、全角字符），并禁止直接调用 `ElMessageBox.confirm`；永久豁免 `src/locales/zh-CN.ts`、`src/i18n/languages.ts`，测试文件（`*.spec.ts`、`*TestData.ts`、`src/test/**`）不检查；待迁移清单已清空且不得加回。`locales.spec.ts`：两份词条键路径相同、无空值、英文无中文、同键占位符相同。
- 后端 `ApiExceptionUsageTest`（全部抛出点带码、不直接构造、码不含中文、每个字面码有目录文字、旧文字型工厂已删除）、`MessageKeyUsageTest`（字面量 `"error.…"` / `"message.…"` / `"mail.…"` / `"csv.…"` / `"summary.…"`、前缀 + 变体拼出的 `message.thingModel` / `serviceParam` / `paramValue` / `desiredValue` 键、`problems.write` 与 `messages.problem` 的字面码、`{validation.…}` 都在两份目录中；内建约束注解必须带 `{validation.…}`）与 `MessageCatalogTest`（两份目录键一致、无空值、英文无中文、占位符一致、单引号转义、数字不加千分位、列表按语言连接）。

*英文界面下仍为中文的部分*
- 用户录入的数据、演示数据名称、设备上报的文字不翻译；`GET /codecs` 的 `displayName` 仍为中文（界面按名称翻译）；日志、注释与不返回调用方的异常信息保持中文。

*部署*
- Flyway V32 只加 `app_user.locale`（无演示数据）；只改 server 与 web，一起升级；回滚到 V32 之前列留在库中不再使用（见两个部署包的 `UPGRADING.md`）。transport、EMQX、拓扑不变；`callAsSystemQuietly` 使用者仍是九处。

*已知限制*
- 后端只按 `Accept-Language` 选语言；英文文案由开发方翻译，待所有者审校；英文下部分表单标签与列宽可能偏窄（终审已加宽告警状态列与筛选、告警规则 / 产品 / 固件上传表单标签、通知事件列、产品设备数列，其余待演示验收时逐页核对）。

**国际化 B：告警说明、邮件、CSV、报表与接入文档**（`2026-12-24-conduit-i18n-b-content-design.md`）

*语言从哪来*（所有者定：一律跟随界面语言，**不另设语言选项**）
- 页面、接口、CSV 导出：本次请求的 `Accept-Language`。告警与指派邮件：收件人账号的 `locale`；规则「另填邮箱」取规则创建人的（`created_by_name` 按用户名查，只认本租户用户与平台管理员）。报表的附件、摘要、邮件：负责人的，生成时取一次、记在 `report_run.locale`，之后负责人改语言不影响已生成的运行。邀请邮件：邀请人当次请求的语言。没选过或账号已删除为中文。
- 取文字用 `web.Texts`：`current()`（请求线程，流式导出先取出再写）、`of(locale)`（后台），得到 `Localized`（`get(key, args)`、`list(key)` 以 `|` 分隔的列头、`stored(text)`）。目录键前缀 `mail.` / `csv.` / `summary.` / `message.`。

*库里已存的中文*（`web.StoredText`）
- 系统写的告警说明、恢复原因、触发值与恢复值、时间线 `message`、批量后缀「（批量 #id）」、重放与报表的失败原因**照旧存中文**，显示时按固定句式识别、拆出参数再按语言成句；新旧数据同一条路，不另存码、不改写旧数据。识别后按中文成句必须与原文逐字相同，否则显示原文。
- 接口视图在字段上标 `@JsonSerialize(using = StoredTextSerializer.class)`；邮件与 CSV 调 `Localized.stored`。**人写的备注与评论（`note`）从不识别**。
- **中文句式就是存储格式**：改处理器写库的文字或目录里的 `message.alarm.*`，必须保留旧句式的识别；`StoredTextTest` 的样本只增不改。
- V34：`alarm.recover_reason` 加宽到 256（截断的句子认不出来），`report_run` 加 `locale`。

*发送与输出*
- 告警邮件先按语言分组、每种语言成文一次；每组都会尝试，某组失败整行只记一次失败并重试，已发出的组会再收到一次（邮件至少一次）。同一地址既是用户又被另填时按用户的语言发一封。合并、退避、租约不变。
- CSV 两种语言列数与顺序相同；不带 `Accept-Language` 的脚本得到的列名与之前逐字相同。浏览器内生成的密钥 CSV 与导入模板的文件名、示例按界面语言。
- 仪表盘副本名、新租户的默认项目与站点名按创建时的请求语言，已有的不改。
- `/error`（Servlet 容器转发的错误）由 `ProblemErrorController` 输出带 `code`、按语言的 problem，不含异常内容；**响应已提交时不写任何内容**（否则 JSON 接在 CSV / 固件后面，残缺文件会被当成下载成功）。
- 切换界面语言时，分页表格与告警详情重新取数（其中的系统说明由服务端按语言给出）。
- 守护测试 `NoHardcodedChineseTest`：主代码的中文字面量只允许出现在登记的文件中（各附理由），新文字一律进目录。

*接口文档与接入说明*
- 两份 OpenAPI 文档的标题、介绍、服务器说明与分组名按请求语言（`OpenApiConfig.localize`，键 `openapi.*`；springdoc 按 `Locale` 各缓存一份）。`@Tag` 在代码里写中文名，新增分组须同时在 `TAGS` 与两份目录登记，否则英文文档测试失败。逐个接口的说明仍缺（中文也没有）。
- 对外的接入说明在 `docs/guides/`，中文 `zh/`、英文 `en/`，文件名相同，接入中心按界面语言显示；`platform-api.md` 没有英文版。**改一份必须同步改另一份**：`docsParity.spec.ts` 比对章节、表格行、列表项、代码块与链接，英文版不得含中文。

#### 日志与部署

**日志**
- Java 服务写文件日志，目录为 `CONDUIT_LOG_DIR`（默认 `logs`），每个服务一个 `<服务名>.log`。
- 按天与大小滚动：单文件 50MB、保留 14 天、总量 1GB。
- simulator 使用 logback-classic。测试写 `target/test-logs`；e2e 只输出到控制台。
- Docker 中共用卷 `conduit-logs`，第二个 transport 写入其 `transport-2` 子目录。

**部署形态**（四种，同一代码与镜像；会话上限统一，见「transport 微批与会话监控」）

![Conduit 分布式部署：三台主机、VIP、EMQX 集群、Patroni 与 Redis 哨兵](docs/images/distributed-deployment.svg)

| 形态 | 机器 | 组成 | 适用 | 状态 |
|---|---|---|---|---|
| 独立部署（`deploy/standalone`） | 1 台 | 全部组件同机：EMQX、PostgreSQL、Redis、InfluxDB、server、两个 transport（同时工作）、web | 演示、小规模私有部署 | 已实现，已压测 |
| 拆分部署（`deploy/split`） | 2 台 | EMQX 一台；其余全部在应用主机 | 单套环境需要更多设备连接时 | 已实现，已压测 |
| 分布式部署（`deploy/distributed`） | 3 台 | 每台同一份编排：keepalived + HAProxy（VIP 入口）、EMQX 集群、transport、server、web、etcd + Patroni PostgreSQL、Redis + 哨兵；InfluxDB 与演示服务只在节点 1 | 高可用与水平扩展的第一步（V0.8 Compose 版） | 已实现（Compose 版），2026-12-25 故障演练通过，未测吞吐 |
| Kubernetes 部署（`deploy/helm`） | ≥ 1 台 | 一条 `helm install`：web / server / transport 各多副本，EMQX、PostgreSQL、Redis、InfluxDB 各一份（可换外部服务） | 已有集群，或要方便地扩容、不中断升级；**不是数据高可用** | 已实现（V0.8-C），2026-12-25 两节点 k3s 演练通过，未测容量 |

- 独立部署：EMQX 与后端争用同一台机器的 CPU，压力测试的拐点就在这里。
- 拆分部署：鉴权回调变成跨机的同步调用，网络抖动会直接影响设备建连；两边的 `deploy/` 须在同一绝对路径。
- 独立与拆分部署的共同限制：都只有一个 EMQX 节点，没有高可用；EMQX 开源版没有 vhost，一个 EMQX 只服务一套环境。
- 分布式部署：任一台失效时除 InfluxDB（节点 1 单点，2026-12-03 所有者决定不做高可用）外无需人工操作；同时失效两台不保证可用（etcd、哨兵、EMQX 需多数派）。2026-12-25 三节点各一次正常停止与断电演练通过（`docs/test-reports/2026-12-25-distributed-drill.md`）；**吞吐对比未做**，容量不得沿用前两种的数字。前提见 1.4「多实例前提」，详见 `deploy/distributed/README.md` 与 `2026-12-03-conduit-distributed-deployment-design.md`。
- 容量见下文「容量结论」：单机无损 15,000 条/秒；拆分部署 1,000 台时可靠 5,000 条/秒、真实画像 2.5 万台无损。均为本地 VM 数字。

**部署包**

*通用*
- 项目名均为 `conduit`（split 的 EMQX 主机为 `conduit-emqx`），数据卷同名，同一宿主机上各包二选一。
- `deploy/dev`：PostgreSQL、Redis（AOF `appendfsync always`）、InfluxDB、InfluxDB Explorer、EMQX 5.10.5。
  - EMQX 配置模板只读挂载，以 `sed` 渲染。
  - `CONDUIT_AUTH_URL` 必填。
  - `CONDUIT_EMQX_API_KEY` / `_SECRET` 必填：EMQX REST API 只认 API key，不认控制台账号。

*`deploy/standalone`*
- 以 `extends` 引用 dev 的服务；其 `.env` 含 dev 的全部必填变量，`CONDUIT_AUTH_URL=http://conduit-server:8080`。
- 应用服务：conduit-server、两个同时工作的 transport（服务名 `conduit-transport` / `conduit-transport-2`，YAML 锚点复用，共享身份池 `TRANSPORT_POOL_SIZE`）、conduit-web、模拟器、Mailpit。
- OTA（V0.4-C）：`.env` 的 `CONDUIT_OTA_DOWNLOAD_BASE_URL` 为设备能访问的 web 入口，编排不兜底：未设置时单台与批量升级都 503 `OTA_NOT_CONFIGURED`；模拟器 `SIM_OTA_URL_BASE=http://conduit-web` 在容器网络内下载、`SIM_FIRMWARE_VERSION` 为初始版本。
- Java 服务设容器内存上限：server 1500m、transport 512m、simulator 384m；InfluxDB 4g（`INFLUX_MEM_LIMIT`，dev 编排缺省仍为 2g）。InfluxDB 写缓冲超过内存上限一半即强制快照、期间写入超时，2g 时 2.5 万台断网补传积压 60～90 万条并丢数（2026-12-02 实测）。

*镜像*
- 构建上下文为仓库根目录：`java.Dockerfile`（`eclipse-temurin:21.0.6_7-jre`）与 `web.Dockerfile`（`nginx:1.27.4-alpine`）。
- Java 服务一律带 `-XX:+UseG1GC`：容器内存上限低于 1792MB 时 JVM 默认选 SerialGC，8,000 条/秒下 server Full GC 单次最长 7.2 秒（2026-12-02 实测）。最大堆取容器上限的 60%（`MaxRAMPercentage=60`）：G1 的堆外开销更大，75% 时 server 与 transport 压测中反复触达内存上限。
- server 与 transport 启用 Lettuce 连接池（`commons-pool2`，server 16、transport 8）：带 BLOCK 的 `XREADGROUP` 用专用连接，无池时每次新建、关闭一条 Redis 连接。
- Java 服务一律带 `-XX:+ExitOnOutOfMemoryError`：OOM 后进程状态不可信，直接退出，由 `restart: unless-stopped`（模拟器为 `on-failure`）拉起。
- `BUILD_FROM=prebuilt|source` 选择预编译产物或源码构建。
- web 镜像的 API 上游由 `CONDUIT_API_UPSTREAM` 经 nginx 官方 templates 机制渲染（`conduit-ui/nginx/`，两种入口共用 `locations.inc.template`，新增路径只改这一处，`NGINX_ENVSUBST_FILTER=^CONDUIT_`），缺省 `http://conduit-server:8080`；分布式部署指向 VIP。
- Docker 宿主机无外网时：开发机执行 `deploy/package.sh`，从干净检出编译，打包为 `target/conduit-standalone-<短提交>.tar.gz`。

*`deploy/split`*
- EMQX 主机：`split/emqx`，extends dev 的 emqx。连接队列与报文上限取最大值；会话三项有上限（窗口 1024、队列 5 万、开启强杀）。不得改回「队列不限 + 关强杀」：过载时积压会耗尽整机内存，EMQX 被系统杀掉、积压全丢（2026-11-12 实测）。
- 应用主机：`split/app`，逐个 extends standalone 的服务；`EMQX_REMOTE_HOST` 指向 EMQX 主机，`depends_on: !override`（需 Compose ≥ 2.24.4）。
- 两边的 `deploy/` 须在同一绝对路径。
- 鉴权回调是 EMQX → 应用主机的同步调用。EMQX 开源版没有 vhost，一台 EMQX 只对应一套环境。

*`deploy/distributed`*（2026-12-03，`2026-12-03-conduit-distributed-deployment-design.md`）
- 项目名 `conduit-dist`，三台同一份编排，`.env` 只有本节点三项（`NODE_ID` / `NODE_ADDR` / `NODE_PRIORITY`）不同；节点 1 加 `--profile node1` 运行 InfluxDB、Mailpit、模拟器、看板。
- 基础组件用 host 网络（etcd、Patroni PostgreSQL、Redis、哨兵、EMQX、HAProxy、keepalived），应用三件用桥接网络；server / transport / web extends standalone，EMQX extends dev（会话上限与 zone `transport` 原样继承）。
- 入口：keepalived VRRP 单播争 VIP（抢占模式，高优先级节点恢复后抢回 VIP），HAProxy 把 MQTT（leastconn）、Web、API 分发到三台；server 健康检查用 `/actuator/health/liveness`（不含 Redis 与数据库）。EMQX 鉴权回调与 web 的 API 上游都经 VIP。
- EMQX：静态发现三节点，节点名 `emqx@<节点地址>`；集群端口 4370（Erlang 分布式）与 5369（RPC）固定，只能对三台开放。**EMQX 5.9 起没有商业许可不能组集群**（节点报 `SINGLE_NODE_LICENSE` 退出，2026-12-25 实测；因此本包缺省用开源的 `emqx/emqx:5.8.9`（2026-12-25 所有者决定），其他部署包仍为 5.10.5，不要改成一致。四种部署的 API 密钥都是管理员角色，见「断开设备」。
- EMQX 断电相关两项只在分布式部署设置，不得改回：`dist_net_ticktime` 15 秒（缺省 2 分钟才发现断电）；共享订阅分发 `local`（`round_robin` 会把约四分之一的上报分给已断电节点的残留订阅，不带 `id` 的持续丢失）。
- PostgreSQL：Patroni 4.1.5 + etcd 3.5，同步复制（非 strict）；pg_rewind 沿用超级用户，`remove_data_directory_on_rewind_failure` / `_on_diverged_timelines` 开启，旧主库恢复后自动 rewind 或重新克隆加入。应用用 JDBC 多主机地址 `targetServerType=primary`，并带 `connectTimeout=3&socketTimeout=60&tcpKeepAlive=true`（`socketTimeout` 也作用于启动时的 Flyway，大迁移前需临时调大）。
- Redis：一主两从、三哨兵 quorum 2，`min-replicas-to-write 1`（无可用从库时拒绝一切写入）、`appendfsync always`、复制积压 512mb、从库输出缓冲 `1gb 512mb 120`；应用经哨兵连接，`CONDUIT_BUS_REPLICA_ACKS=1`、`CONDUIT_REDIS_DEAD_PEER_TIMEOUT=10s`、连接超时 3s。Redis、哨兵、etcd 无口令无 TLS，安全依赖主机防火墙（放行清单见包 README）。
- OTA（V0.4-C）：`CONDUIT_OTA_DOWNLOAD_BASE_URL` 应设为 VIP 上的 web 端口（`http://<VIP>:<DIST_WEB_PORT>`），任一台 server 都能从 PostgreSQL 读出固件；编排不兜底，未设置时不能升级（503 `OTA_NOT_CONFIGURED`）。
- 状态脚本 `check.py`（只读）、静态校验 `tests/render-configs.sh`。

*`deploy/helm`*（V0.8-C，`2026-12-25-conduit-v0.8c-kubernetes-design.md`；手册在其 README）

![Conduit 的 Kubernetes 部署：应用多副本分散在各机器，数据服务各一份](docs/images/kubernetes-deployment.svg)

- 标准 Helm 写法，在 k3s 上验证。业务代码不为它做改动。四个数据服务各一个 StatefulSet、单份；多副本以后单独做（所有者定）。
- 口令只放在 `create-secret.sh` 建的 Secret 里，部署包只引用（`existingSecret` 必填）；四个数据服务都可 `enabled: false` 改填 `external`。
- 几处不能改回：
  - 除 web 外 `enableServiceLinks: false`：名为 `…-emqx` 的服务会注入 `EMQX_PORT=tcp://…` 一类变量，被 EMQX 与 transport 当成自己的配置。web 反过来靠注入的 `…_SERVER_SERVICE_HOST` 找 server，因为镜像里的 nginx 解析地址是 Docker 的。
  - EMQX 的 `startupProbe` 等 transport 订阅上才算启动（最多 2 分钟），内部服务 `publishNotReadyAddresses`：否则设备重连后立刻补发，没有订阅者就被 EMQX 确认后丢弃，不带 `id` 的会丢（实测；Compose 部署仍有这个限制）。
  - 分散规则带 `matchLabelKeys: [pod-template-hash]`：不带时滚动升级会把旧 Pod 算进去，新 Pod 全挤到一台。
  - transport 的存活检查只看端口：EMQX 或 Redis 故障时健康检查也是 DOWN，重启它没有用。
- `files/` 是 `dev/emqx`、`backup` 与 `monitoring` 的副本（Helm 读不到包外的文件），改源文件后执行 `sync-files.sh`；`tests/render.sh` 会比较。
- 突然断电的机器约 50 秒才被判定失联，期间约一半网页与接口请求失败；上报不丢。

*容器名（`container_name`）*
- 单实例服务不带 `-1` 后缀：`conduit-postgres`、`conduit-redis`、`conduit-influxdb`、`conduit-emqx`、`conduit-server`、`conduit-web`、`conduit-simulator`、`conduit-mailpit`、`conduit-prometheus` 等。
- transport 为 `conduit-transport-1` / `-2`。注意这与 MQTT clientId 是两套命名。
- 例外：分布式部署包一律用 `conduit-dist-*`（如 `conduit-dist-emqx`、`conduit-dist-server`），数据卷 `conduit-dist_*`，以便与独立 / 拆分部署同机并存（端口仍须错开）。

*EMQX 运行参数*
- `ulimits.nofile` 1048576：Docker 默认 1024 时，约 1,000 台设备即 `emfile` 崩溃。
- 关闭磁盘持久会话；`singleton` 发现策略，节点名固定为 `emqx@127.0.0.1`，因此控制台改过的密码会恢复为 `.env` 中的值。

*加密接入*（V0.8-D，2026-12-29；手册在各部署包 README「加密接入」）
- **缺省关闭，正式环境必须打开**（所有者定）。Compose 叠加 `docker-compose.tls.yml`（`.env` 设 `TLS_DIR` 与 `COMPOSE_FILE`）：EMQX 用自带的 `ssl:default`（8883），web 容器另听 443；分布式在 HAProxy 上解密，后面是明文；Kubernetes 填 `emqx.tlsSecret` 与 `web.ingress.tlsSecret`。明文 1883 缺省保留，`MQTT_PLAIN_BIND=127.0.0.1` 关掉。
- 打开后明文网页 308 跳到 https，**固件下载路径不跳**（设备手里可能是之前发的 http 地址）；`CONDUIT_AUTH_COOKIE_SECURE` 随之为 true，走 http 时不能为 true，否则登录后马上掉线。
- 只覆盖设备到平台、浏览器到平台；EMQX 回调 server、各数据服务之间仍是明文，靠可信内网。
- `CertificateMonitor` 每小时连 `CONDUIT_TLS_CHECK_ENDPOINTS` 取**正在使用**的证书到期时间，14 天内到期告警 `CertificateExpiring`；不读证书文件，因为文件换了服务可能没重新加载。
- 界面「连接参数」取自 `GET /devices/{key}/connection`（部署变量 `MQTT_PUBLIC_HOST` / `MQTT_PUBLIC_PORT` / `MQTT_TLS_PORT`），前端不再在构建时写死端口。
- **访问 EMQX 管理接口只用 HTTP/1.1**（`EmqxRest`）：Java 客户端缺省先请求升级到 HTTP/2，EMQX 对带正文的请求直接重置连接（实测）。

*自动备份*（V0.8-A，`2026-12-25-conduit-v0.8a-backup-restore-design.md`；`deploy/backup/`，手册在其 README）
- 三种部署都有 `backup` 服务（`postgres:16.8` 镜像 + 只读挂载的脚本）：PostgreSQL 每小时 `pg_dump`（`data_forward_batch` 只备结构），InfluxDB 每天复制数据目录、没变的文件硬链接；Redis 与 `.env` 不备份。只有完整写完并检查过的才改成正式名字，新备份成功后才删旧的。保留按天算、每天至少一份，不能只按份数：手动备份几次就会挤掉前几天的（2026-12-28 实测）。
- **复制 InfluxDB 时 WAL 必须最先**，之后快照 → 数据 → 目录。官方文档的顺序（WAL 在后）会丢掉复制途中落盘并清掉的 WAL：苛刻参数下 5 轮丢了 4 轮，WAL 最先则 30 轮零丢失。升级 InfluxDB 后重跑 `docs/script/durability/influx_backup_check.py`。
- 恢复 `restore.sh`：先恢复到新库 / 新目录，停应用后改名换上，原来的改名留着。Redis 还在就不清（只清 `conduit:auth:*`）：规则从备份时的位置重放，备份之后的告警会补出来；Redis 是新的则清掉规则的流存档、保留槽状态（`reset-runtime.sql`）。备份时在执行的批量任务一律改为暂停，防止对设备重复下发。
- 新增「后台自动执行、会影响设备或外部系统」的任务表时，要考虑恢复后是否该暂停，并改 `reset-runtime.sql`。
- 缺省目录 `deploy/backups` 与数据同盘，只适合演示；正式环境必须设 `BACKUP_DIR`。

*运维告警与指标*（V0.8-B，`2026-12-28-conduit-v0.8b-monitoring-alerts-design.md`；`deploy/monitoring/`，手册在其 README）
- 四种部署缺省启动 Prometheus v3.5.0（保留 7 天、上限 2GB）、Alertmanager v0.35.1、node-exporter、redis-exporter；看板 Grafana 与 cadvisor 仍在 profile `metrics` / `metrics-cadvisor`。平台自己出问题时发邮件给 `OPS_ALERT_EMAILS`，与租户的「告警中心」无关。
- 规则只有一份 `alerts.yml`；应有份数 `conduit:expected` 由各部署给出。加规则要同时写触发与不触发的测试（`tests/gen.py`）、中英文三句说明与手册小节，`tests/run.sh` 会检查。
- **新增会默默停下来的后台处理时，要考虑加一条规则**。规则流那次的教训：处理线程退出后，它的存档时间指标一起消失，所以判断的是「正在处理的流数 < 总流数」。
- 看板的整机面板只看 job `node`（应用主机或节点 1），其他机器放 `node-extra`，规则用 `node.*`。
- 分布式部署在节点 1、2 各一套（节点 2 加 `--profile monitor`），Alertmanager 互相去重；Kubernetes 一份，采集程序走集群内部网络（用主机端口会被防火墙挡住而误报失联，实测），尽量不与数据服务同机。
- 发信加密 `SMTP_TLS`（`none` / `starttls` / `ssl`）由平台与告警共用，平台侧为 `MailTlsPostProcessor`：`starttls` 是必须加密，不允许降级为明文。
- Helm 的 Pod 模板标签只用 `conduit.selector`，不带版本号；带上会使换应用版本时数据服务一起重启。
- 抓取方式：
  - server 指标走 `/internal/metrics`，校验 `X-Conduit-Internal-Token`，与鉴权回调同一令牌。
  - transport 直接抓 `/actuator/prometheus`；`/actuator/**` 除 health 外仅平台管理员可访问。
  - InfluxDB 以 `--disable-authz health,ping,metrics` 免鉴权暴露 `/metrics`。
- 看板 `conduit-bottleneck.json` 手工维护（早先的生成脚本已不在仓库），数据源 uid 读自预置文件。

### 1.3 版本路线

当前路线见 `docs/roadmap-saas.md`：V0.3 SaaS 基座与安全边界 → V0.4 设备生命周期与控制 → V0.5 规则引擎与告警 → V0.6 资产与仪表盘 → V0.7 开放平台 → V0.8 云原生与高可用 → V0.9 商业化 → V1.0 SaaS GA。

V0.3 分为 6 个子项目：A 租户隔离、B 组织与 RBAC、C 租户生命周期（2026-11-23 决定不实施）、D 计量配额、E 资源治理，F 工程与运维可与其他子项目并行。2026-11-25 起 V0.3 收尾：B4 审计、D、E、F 暂缓，主线转入 V0.4-A 设备控制，拆为 A1 单设备指令（2026-11-25 已实施）、A2 期望属性 / 设备影子（2026-12-03 已实施）、A3 批量任务（2026-12-03 已实施）；随后 V0.4-B 设备开通与凭据（批量导入、在线轮换密钥、退役，2026-12-04 已实施）与 V0.4-C OTA 固件升级（固件包、单台升级、批量升级，2026-12-04 已实施）；V0.4-D 网关与子设备（绑定、批量上报、级联离线、经网关下行，2026-12-14 已实施，2026-12-15 与 V0.5-B 合并，全量 e2e、演示核对与回归压测已于 2026-12-15 执行）。V0.5 拆为 V0.5-A 按设备分区与规则运行时（2026-12-10 已实施，回归压测见其测试报告）与 V0.5-B 规则与告警（阈值持续、离线超时、按日累计三类规则，告警开启 / 恢复 / 确认与邮件通知，2026-12-14 已实施）。V0.6 拆为 V0.6-A 资产工作台与仪表盘（2026-12-16 已实施，演示验收接口项通过、界面观感项待人工）与 V0.6-B 告警工作台与 CSV 导出（指派、评论、手工关闭与重新打开、设备 / 告警 / 历史导出，2026-12-16 已实施，演示验收接口项通过、界面观感项待人工），V0.6-C 报表计划（按日 / 周 / 月定时生成告警汇总、设备状态、遥测三类 CSV 报表，邮件附件发送，复用 V0.6-B 的 CSV 生成器，2026-12-22 已实施，演示验收接口项通过、界面观感项待人工）。V0.7 第一个子项目 V0.7-A 开放 API（API 密钥、开放清单、限流、调用审计、OpenAPI 文档，2026-12-23 已实施，演示验收接口项通过、界面观感项待人工）；紧随其后的独立子项目国际化分两期：国际化 A 界面与报错（vue-i18n zh-CN + en、语言存到账号、全系统错误码目录、`detail` 随 `Accept-Language`，2026-12-23 已实施，演示验收接口项与界面项通过）；国际化 B（告警说明、邮件、CSV / 报表按语言输出，接口文档与接入说明英文版，2026-12-24 已实施）。国际化 A 之后为平台密钥（平台管理员用 `cdp_…` 密钥调平台接口，2026-12-24 已实施），之后为 V0.7-B 事件推送与数据转发（分两批，第一批事件推送 2026-12-24 已实施，2026-12-25 合并；第二批数据转发 2026-12-25 已实施，同日合并）、V0.7-C 配置导入导出（2026-12-25 已实施并合并）。计算字段、跨设备关联、可视化规则链、Webhook 等第二批事项见 `docs/roadmap-saas.md` V0.5。每个子项目都要有 spec 与 plan；延后事项记在 `docs/backlog.md`。

### 1.4 SaaS 升级约束（规划）

- **V0.3**：访问隔离与资源隔离同时建设，包括客户 / 项目边界、配额、公平调度、查询预算、用量事件；CI/CD、基础指标、备份恢复验证同步交付。
- **V0.4**：RPC、配置、OTA、凭据轮换复用统一批量任务中心；指令须定义幂等、有效期与执行状态。超时或取消不等于设备未执行。
- **V0.5**：明确物模型版本、单位精度、数据质量、时间语义、去重与乱序；重放默认不触发外部副作用。
- **V0.6**：保留期、降采样、归档与跨存储删除。
- **V0.8**：集群 HA 与租户迁移。
- **V0.9**：在租户控制面与计量口径之上完成商业闭环。
- **容量与 99.9% 可用性**：均为待验证目标，验收须固定负载、硬件、SLI 与统计口径。
- **多实例前提**（方向性约束）：进程内状态只能是可重建的缓存，跨实例协调走 Redis 锁、消费组或数据库，写操作幂等。遥测重放任务已于 2026-12-03 移入 PostgreSQL；已知可接受的差异：物模型缓存（60 秒）只在本实例内失效。

## 2. 编码约定

### 2.1 注释（必须）

- 每个类都要有中文注释：Java 的类、接口、record、枚举写 Javadoc；TS 模块写文件头注释；Vue 组件在 `<script setup>` 顶部写注释。
- 重点方法要写注释：public 方法、service / controller 方法、纯函数、带分支逻辑的方法。说明用途、重要参数与返回值、异常与边界、副作用。简单 getter 可以省略。
- 注释写「做什么、为什么」，不复述代码。改代码时同步更新注释。

### 2.2 其他约定

- **技术栈**：Java 21、Spring Boot 3.5、MyBatis-Plus、Flyway。包名 `dev.conduit.<模块>`，按业务分包。
- **测试**：先写失败测试（TDD）。集成测试用 Testcontainers；前端用 Vitest + `@vue/test-utils`。
- **测试报告**：每次实际执行测试后，在 `docs/test-reports/YYYY-MM-DD-<主题>.md` 新建或更新报告，新建时在 `docs/test-reports/README.md` 的索引加一行。
  - 必须写明：被测范围与代码版本、环境、实际命令、结果与耗时、跳过与阻塞项、警告及日志位置；失败和无效尝试也要如实记录。
  - 没执行的测试不得写成「通过」。交付时给出报告链接。
- **压测报告**：
  - 必须写明测试类型：容量测试、压力测试（必须核对失效日志）或回归对比。
  - 同时记录接入 QPS（EMQX 确认的条数）与入库 TPS（InfluxDB 实际行数）。**对外承诺只用入库 TPS**，因为过载时 EMQX 会先 PUBACK 再丢弃。
  - **验收用计数守恒**：客户端 PUBACK 数 = InfluxDB 行数，且丢弃、死信、失效日志均为 0。
  - **压测与排障前必须回读运行中的实际配置**，不以仓库内容为准。
  - 本地 VM 压测前，确认宿主机不紧张，并核对网卡的 `pkts rx OOB` 增量。
- **界面**：
  - 文案走词条（中英文）：界面文字一律写进 `src/locales/zh-CN.ts` 与 `en.ts`，新增文字须同时写两份词条（英文用词以 `docs/reference/i18n-glossary.md` 为准），守护测试禁止在 `.vue` / `.ts` 中写死中文；确认框用 `confirmAction`。后端新增错误须带码，并在两份错误目录 `messages_zh_CN.properties` / `messages_en.properties` 中同时写文字（见「国际化」）。
  - 分页表格默认每页 10 条（可选 10 / 20 / 50 / 100），统一用 `useTable`；需要给错误提示加上下文（如字段名前缀）时传可选的 `errorMessage`（如 API 密钥页的 `apiKeyErrorMessage`），缺省按 problem 的 `detail`（后端已按语言生成）提示。
  - 组件：`PageHeader`、`FilterBar`、`OnlineDot`、`el-tag`、`RelativeTime`；空状态用 `el-empty` + 引导按钮，首次加载显示骨架屏。
  - 入口要显眼：列表有操作列、全局面包屑、产品与设备可互相跳转。详情页的标签页与 query `tab` 同步。
  - 列表的一个格子里最多一个标签：两个标签会挤到折行叠在一起，另一个信息单独占一列（所有者定，2026-12-30）。
  - 样式只用 CSS 变量（`--el-*` / `--cd-*`），深色主题下必须可读。
  - 新页面在 `router/meta.ts` 的 `ROUTE_META` 中登记名称、面包屑、菜单、`scope`、`requires`。
  - 写操作按钮按 `usePermission().can(...)` 与行级 permissions 显示；只读身份隐藏而不是禁用。
- **演示与测试数据**：用有意义的中文名称，测试结束清理自己创建的数据。
- **日志**：
  - SLF4J 参数化。消息链路上 DEBUG 每条消息或每批一行，逐字段细节放 TRACE；构造字符串的日志要加级别判断。
  - 绝不记录设备密钥、口令、JWT、内部 token、Authorization。payload 只在 TRACE 输出，并截断到 256 字符。
  - 管理操作各记一行 INFO，不记请求体与口令。
- **提交**：Conventional Commits，只署名不带邮箱，不加任何 AI 署名行。
- **仓库公开**：不提交 IP、本机路径、用户名、口令、token。本地配置与部署产物已在 `.gitignore`。

## 3. 本地开发

见 README「开发」。

**基础服务与应用**
- Docker 宿主机只跑 `deploy/dev`（`docker compose up -d`）。
- server、transport、simulator、UI 在 IDEA 中运行，运行配置为 `Conduit (local all)`。
- `deploy/dev/.env` 的 `CONDUIT_AUTH_URL` 指向开发机。

**`application-local.yml` 必须配置**
- `conduit.transport.monitor.enabled: false`，否则缺少 EMQX API key 时 transport 启动失败。
- `conduit.bootstrap.platform-admin-password`，才会创建 `sysadmin`。
- 不要覆盖 `client-id` 或 `session-expiry-seconds`。
- 建议设 `conduit.transport.mqtt.connections: 4`（同时决定初始 K），否则本地 transport 按默认 K = 16 开 16 条连接。开发 Redis 中已有的 `conduit:transport:pool-size` 只增不减，比本地值大时先删除该键。

**排查与验收**
- 本地日志在仓库根目录 `logs/`，排查问题先看这里。
- 验收用测试和对本地整套服务做 API 检查。只有所有者要求时才部署独立部署包。

## 4. 决定记录

每条一行：日期、决定、出处。被推翻的决定只保留最终结论，并注明推翻的原因。

**架构与可靠性**
- 2026-10-14 V0.1：Spring Boot 3 + EMQX 5 + Redis Streams 总线 + PostgreSQL 16 + Redis 7；Vue 3 前端；transport / server 两进程；HTTP 鉴权回调；从 V0.1 起带 `tenant_id`（`2026-10-14-conduit-v0.1-design.md`）。
- 2026-10-15 V0.2-A：时序库为 InfluxDB 3 Core；物模型只做属性；解码器 SPI。可恢复错误沿 cause 链判断；`conduit-connector` 改名为 `conduit-transport`。
- 2026-10-16 V0.2-R：transport 单活多备（Redis 锁；11-19 由身份池多活取代，因其前提磁盘持久会话已关闭）；e2e 改为 Testcontainers + 本地 jar；模拟器支持多租户与多产品（`2026-10-16-conduit-v0.2r-reliability-design.md`）。同期选用的磁盘持久会话已于 10-28 关闭，「放弃共享订阅」已于 10-29 推翻。
- 2026-10-19：统一为 EMQX 5.10.5，旧版交接补发错位未再复现；Redis AOF 改为 `always`。
- 2026-10-20 V0.2-R2：带 `id` 的端到端可靠上报 + QoS 0 业务回执；e2e 增加强杀 EMQX 场景（`2026-10-20-conduit-reliable-uplink-design.md`）。
- 2026-10-20 V0.2-R3：遥测重放（`2026-10-20-conduit-telemetry-replay-design.md`），10-21 验收通过。
- 2026-10-27：流水线吞吐 = 批大小 ÷ WAL 1 秒，修复为大批量 + 按字节切块，413 / 400 改判为不可恢复（`076ec17`）。
- 2026-10-28：**关闭 EMQX 磁盘持久会话**，因积压下会静默楔死，且重连重放超堆形成死循环；改为内存持久会话。`mqtt.retry_interval` 对持久会话无效，勿重走此路（`2026-10-28-conduit-emqx-session-wedge-fix-design.md`）。
- 2026-10-28：transport 改为微批写总线。批与窗口的规则几经实测修正，最终定为 `batch-size ≤ max_inflight ≪ max_mailbox_size`，默认 512 / 64；会话监控六项告警。
- 2026-10-28：流水线 Redis 往返批量化（MGET + pipeline），确立「批量失败退回逐条」的模式；Java 容器设内存上限；Redis 保持 `appendfsync always`。
- 2026-10-29：transport 共享订阅（当时默认 4 条连接，11-16 改为 8，`hash_clientid`；11-19 改为 64 个身份、`round_robin`，因下游不依赖顺序），依据是 recon 测得单连接进程单核封顶；负载下强杀主 transport 零丢失（`65ad9a2`，`2026-10-29-conduit-transport-shared-subscription-design.md`）。同日早先「8,000 条/秒天花板、暂不实施」的结论源于发压器测量假象，已作废。
- 2026-10-29：`LatestCoalescer` 同批合并最新值，`latest` 阶段 1,856ms → 98ms（`141bdd6`）。
- 2026-10-29：transport 会话监控加信箱长度与 reductions，只暴露，不参与健康判定。
- 2026-10-30：MQTT 鉴权按原因计数；模拟器排除压测产品；EMQX `nofile` 1048576；Tomcat keep-alive 修复鉴权回调偶发失败（`69ac212`）；鉴权超时由 5 秒放宽到 10 秒（`de5a237`）。
- 2026-11-12：拆分部署 EMQX 会话三项由最大值（窗口 65535、队列不限、关强杀）改回有上限（1024 / 5 万 / 开启强杀），因压测到崩溃时积压耗尽整机内存、EMQX 被 OOM 杀两次、约 932 万条已确认消息丢失；队列先试 10 万，连接被堆超限反复强杀，15,000 条/秒起即丢，改 5 万后零强杀，15,000 条/秒以内无损，超出部分按满丢弃并可计数；transport 增加积压绝对值与 EMQX 主机内存告警（`2026-11-12-conduit-split-emqx-capped-session-design.md`、`2026-11-12-stress-to-failure.md`）。
- 2026-11-13：会话上限推广到全部部署包（队列 5 万、信箱 10000、开启强杀、堆 256MB），信箱改由 dev 文件统一定义；依据是独立部署按旧默认（信箱 1000）每秒 8,000 条即被强杀，改后零强杀（`2026-11-13-standalone-session-limits.md`）。分布式部署放到 V0.8 单独压测；断电后 InfluxDB 循环重启、总线截断丢数据、积压计数虚高记入 backlog。
- 2026-11-19：**transport 身份池多活**实施，取代单活多备：所有实例同时工作，经 Redis 租约分摊 K = 64 个身份，按字典序位置精确配额（各实例相差不超过 1）；共享订阅分发改为 `round_robin`；transport zone 单连接会话队列 1.5 万（合计约 96 万条）；实例内合批写总线；K 只增不减；不支持新旧版本混跑（`2026-11-17-conduit-transport-multi-active-design.md`、`docs/test-reports/2026-11-19-transport-multi-active.md`）。
- 2026-11-19（终审修复）：合批线程捕获 `Throwable` 并计数，Java 镜像 `ExitOnOutOfMemoryError`；身份启动失败改为按身份退避、由检查重新提交；非法 K 保持当前值；检测到旧选主键时不抢身份；回退到 K = 1 或旧版必须先清掉多出的会话（spec 第 8 节、两个部署包的 `UPGRADING.md`）。
- 2026-11-25 V0.4-A1：单设备指令。物模型增加服务；下行走 server → 下行流 `conduit:stream:down` → transport → EMQX（方案 B，为以后的非 MQTT 适配器复用），回执沿上行链路；只有确定证据才判 NOT_SENT，其余为 TIMED_OUT（结果未知）且可被后到的证据改写；只对在线设备下发、不排队、不取消；授权跟随全局模式；清扫用 `callAsSystemQuietly`（跨租户 INFO 规则的例外，A2 影子重发清扫同样使用）。A2 影子、A3 批量另写 spec（`2026-11-25-conduit-v0.4a1-device-commands-design.md`、`docs/test-reports/2026-11-25-v0.4a1-device-commands.md`）。
- 2026-11-25 V0.4-A1 终审修复：认领来的条目无订阅者报 UNKNOWN 而非 NOT_SENT；SENT 报告可推翻 NOT_SENT（记 WARN）；流水线先写属性再处理指令消息，指令更新遇可恢复错误不原地重试、等认领重投，PostgreSQL 故障不再阻塞遥测入库；下行认领空闲默认 30 秒（大于 PUBACK 等待 10 秒）（spec 5.3、6.3、6.5）。

- 2026-12-02：Java 镜像显式 G1，server / transport 启用 Lettuce 连接池；8,000 条/秒由不合格变为合格。K 对照：K = 16 / 8 四轮全部合格且 CPU 更低，K = 64 三轮一轮因 EMQX 调度器过载掉线；默认 K 的决定见下一条（`docs/test-reports/2026-12-02-perf-gc-redis-pool-k.md`）。
- 2026-12-02：transport 默认 K 由 64 改为 16，zone `transport` 单连接队列由 1.5 万改为 6 万（总缓冲仍约 96 万条）；依据：拆分部署 8,000 台 × 1 条/秒，K = 16 两轮合格（p99 43 / 32 毫秒），K = 64 三轮一轮因 EMQX 调度器过载掉线 415 台；2.5 万台断网 5 分钟补传，K = 16 零丢弃、零掉线、p99 3,120 毫秒、重连 CONNACK p99 1,256 毫秒，K = 64 丢弃 4 条、掉线 12 台、p99 11,004 毫秒、CONNACK p99 28,119 毫秒，两者仍因 p99 > 1000 毫秒不合格；真实画像 2.5 万台 K = 16 合格。不取 K = 8：K = 16 给 transport 实例横向扩展留更多余量（每个实例至少要一个身份，存活实例数超过 K × 0.5 即告警）。已有部署的 Redis 键 `conduit:transport:pool-size` 优先且只增不减，保持 64 无害；改为 16 需重建 EMQX 并删除该键，步骤见两个部署包的 `UPGRADING.md`（`docs/test-reports/2026-12-02-perf-gc-redis-pool-k.md` 第 10 节）。
- 2026-12-02：独立与拆分部署包的 InfluxDB 内存上限默认由 2g 改为 4g，因强制快照阈值为上限的一半，2g 时补传洪峰触发强制快照、写入超时并丢数；4g 下零次（报告第 9、10 节）。已部署环境需手动改 `.env` 并重建 influxdb。
- 2026-12-02：JFR 剖析后两项 server 优化：Lua 脚本改文本型脚本源（server CPU 约降 63%），身份缓存未命中批量回源（同时过期那一批的身份阶段 9～19 秒 → 0.69 秒，积压峰值约降 88%）（`docs/test-reports/2026-12-02-perf-gc-redis-pool-k.md` 第 11 节）。
- 2026-12-03：**分布式部署（三节点 Docker Compose 版）已实现、未演练**：keepalived + HAProxy VIP 入口、EMQX 静态集群、Patroni + etcd 同步复制、Redis 哨兵；总线可选复制确认 `conduit.bus.replica-acks`（确认不足按写失败，重试可能重复 XADD）与 Redis 死连接检测 `conduit.redis.dead-peer-timeout`（缺省均不启用）；重放任务存 PostgreSQL（V13，租约 30 秒 / 心跳 10 秒）、平台吞吐改全集群口径、管理员并发初始化容错；InfluxDB 高可用所有者决定不做（节点 1 单点）；EMQX 集群许可项目不处理，由使用者自行购买；Redis 复制积压缓冲缺省 512mb、从库输出缓冲 `1gb 512mb 120`，NOREPLICAS 会停掉全部 Redis 写入；平台吞吐实例汇总存单个 hash、经 Lua 原子发布（`2026-12-03-conduit-distributed-deployment-design.md`、`docs/test-reports/2026-12-03-distributed-deployment.md`）。
- 2026-12-03 V0.4-A2：设备影子。期望值存 PostgreSQL（每台设备一行、一个版本号、下发完整文档），复用下行流（SHADOW 条目不写发送报告），设备按版本原子应用并确认 / 拒绝；「已同步」须确认版本且上报值等于期望值，不比较时间；整台设备新增 EMPTY；下发分 RESEND / RECONNECT（上线不看退避）/ FORCE，认领比较读到的 `last_sent_at` 防多实例重复；清扫按 `device_id` 游标分页防离线积压挡住在线设备；拒绝后不自动重发、偏离不自动纠正；流水线未分流类型进 `UNSUPPORTED_TYPE`；先升级 transport 再升级 server（`2026-12-03-conduit-v0.4a2-device-shadow-design.md`、`docs/test-reports/2026-12-03-v0.4a2-device-shadow.md`）。
- 2026-12-03 V0.4-A2 终审修复：重发清扫只发启用设备与 ACTIVE 租户（并在下发前复查）；设备 `get` 按设备节流（同一版本 5 秒内不重发，`conduit.shadow.get-min-interval`），无影子行且产品无可写属性时不发空文档，同批 `get` 确实下发了的设备跳过上线补发（被节流的不算；不反过来丢弃 `get`，因上线补发不发已确认的影子）；按租户合批 `get` 记入 roadmap；拒绝回执 `property` 须为属性标识；期望项全部不可写或已删除时重新下发 409；界面保存带打开编辑区时的版本；未确认部分索引改为 `(device_id)`（spec 4.2、5.2、6.1、6.2，测试报告「终审修复」一节）。
- 2026-12-03 V0.4-A3：批量任务。server 内租约执行器（任务与设备记录存 PostgreSQL，逐台调用 A1 / A2 服务层，不另建消息链路）；两种类型（批量设期望值、批量调用服务），圈选创建时快照、上限 1 万台，灰度首批、失败率阈值、暂停 / 继续 / 取消，取消与到期后已下发的不撤回、继续跟踪结果；活跃任务与跟踪任务分别计数认领；A1 / A2 写入事务内加租约栅栏（锁序任务行 → 设备行 / 影子行），不重复执行的保证来自栅栏；全租户限速只按本机分配；新权限点 `batch.read` / `batch.manage`；`callAsSystemQuietly` 使用者增至三处；创建过批量任务后不得回滚到 V15 之前的 server（`2026-12-03-conduit-v0.4a3-batch-jobs-design.md`、`docs/test-reports/2026-12-03-v0.4a3-batch-jobs.md`）。
- 2026-12-03 V0.4-A3 终审修复：`INVOKE_SERVICE` 离线检查只读 Redis、不认领不耗令牌，令牌只由真正调用 A1 / A2 的设备消耗，到期设备从未推后过的优先，防止离线重试饿死在线设备；阈值样本改为总量增量（改写不算新样本）；创建 / 预览请求未知字段 400 `UNKNOWN_FIELD`；控制操作只要 `batch.manage` 即返回视图；创建按实际取到的台数复查上限（spec 5.2、5.4、6.2、6.3，测试报告第 8 节）。
- 2026-12-04 V0.4-B：设备开通与凭据。CSV 批量导入（独立路径 `/api/v1/device-imports`，先预览后整批全有或全无，明文密钥只返回一次、浏览器内生成密钥 CSV；自定义 deviceKey 规则与退役 Key 保留表）；在线轮换密钥（新密钥用当前密钥哈希派生的密钥 AES-256-GCM 加密，经下行流 CREDENTIAL 条目发 `down/credential`、确认走 `up/credential`；新旧并存，鉴权首次看到待生效密钥即锁库复核后提升，从不凭缓存放行，数据库不可用时拒绝；发起后先清缓存再下发，失败作废 503；确认超时 2 分钟 NO_ACK；不能用于已泄露的密钥）；身份缓存改键 `conduit:auth:v2:` 且只存校验值（哈希是派生密钥的输入），旧键一并清除；退役 `RETIRED` 不可逆、不踢会话、可删除且 Key 永不复用；A3 第三种类型 `ROTATE_SECRET`（按类型穷举分派，预览带 `type`）；`callAsSystemQuietly` 使用者增至四处（`credential-sweep`）；鉴权计数 12 个序列；不新增权限点，enforce 下无权 404；V16 只含表结构、演示数据在 V17；先升级 transport 再升级 server（`2026-12-04-conduit-v0.4b-device-provisioning-design.md`、`docs/test-reports/2026-12-04-v0.4b-device-provisioning.md`）。
- 2026-12-04 V0.4-C：OTA 固件升级。固件包按 1 MiB 分块存 PostgreSQL（不存 server 本地卷，分布式三台 server 都能下载，单包 ≤ 64 MiB，对象存储留到 V0.8）；升级通知经下行流 OTA 条目发 `down/ota`，带一次性令牌（只存哈希、放 `Authorization` 头，不进 URL），设备经 web 入口 HTTP 下载（Range 续传、同步写响应）；进度与版本走 `up/ota`，以 `inform` 的版本等于目标版本判成功，`inform` 按批按租户每批两条语句；不比较版本大小，已是目标版本单台 409、批量跳过；取消不撤回设备上已开始的安装；2 分钟无响应 TIMED_OUT(`NO_ACK`)，单台结果未知可被之后的目标版本改写为成功，批量 FAILED(`NO_ACK`) 不改写；平台只转发签名不验签；A3 第四种类型 `UPGRADE_FIRMWARE`，包删除暂停 `PACKAGE_DELETED`；`callAsSystemQuietly` 使用者增至五处（`ota-sweep`），下载为 `callAsSystem("ota-download")` 每请求一行 INFO；multipart 上限 65MB / 66MB、nginx 固件路径 70m；不新增权限点；V18 只含表结构、演示数据在 V19；e2e 增至 13 个场景；先升级 transport 再升级 server（`2026-12-04-conduit-v0.4c-ota-design.md`、`docs/test-reports/2026-12-04-v0.4c-ota.md`）。
- 2026-12-07：固件包上传改为「选中即上传」：选中文件即传到服务端暂存（`STAGED` 包，按块写入），文件行显示进度；「保存」只提交版本等元数据、把暂存行改为正式包，不复制内容；暂存对业务查询不可见，24 小时未保存由 OTA 清扫删除（`staging-ttl`）；一次性 multipart 上传保留；V20 只含表结构。原因：所有者实测时以为选完文件就在上传，界面不动被认为卡住（`2026-12-07-conduit-ota-staged-upload-design.md`、`docs/test-reports/2026-12-04-v0.4c-ota.md` 第 5 节）。
- 2026-12-04 V0.4-C 终审修复：部署包的下载地址不再兜底（未设置即 503 `OTA_NOT_CONFIGURED`），批量升级在创建 / 预览时就 503；`inform` 只改写设备最新一次升级的 TIMED_OUT；下载另要求租户 ACTIVE，写出中途的任何意外错误中断连接；因 `PACKAGE_DELETED` 暂停的任务「继续」409 `PACKAGE_DELETED`；明确下行流条目含明文令牌（spec 第 14 节、测试报告「终审修复」一节）。
- 2026-12-10 V0.5-A：按设备分区与规则运行时。上行总线按设备 → 1024 个固定槽（murmur3）→ S 条带 epoch 的流（起步 16，布局存 Redis，只能翻倍），transport 每 2 秒刷新布局并登记切换，server 判封口（全部存活 transport 已切换 + 30 秒）、先清 prev 再删旧流（入库确认完毕后保留 24 小时）；入库读全部流、语义不变；server 内规则运行时用 PostgreSQL 流租约（栅栏号、数据库时钟）独占各流，非阻塞 XREAD，按槽状态每 5 秒带栅栏存档、换主重放、副作用以唯一键去重，S 翻倍时逐槽交接；积压按时间度量，有运行时成员时积压 > 10 % 拒绝扩容；平台接口与「系统管理 → 规则引擎」页；Flyway V21；e2e 增至 2 个 server、16 个场景；升级先 server 后 transport。终审修复：transport 先读到布局（读到或确认没有）才抢身份，从未读成功时发布失败、不写旧单流，旧单流封口后不得再启动旧版 transport；切换未清除期间每轮原子续报 switched 集合；处理线程等待改用 Condition 不钉住载体线程；`stream-key` 不支持自定义；重放等布局就绪才认领；扩容另要求存档 60 秒内更新（`2026-12-10-conduit-v0.5a-device-partitioning-design.md` 第 13 节、`docs/test-reports/2026-12-10-v0.5a-device-partitioning.md`「最终审查修复」）。
- 2026-12-11：自检计数器状态改为变长差值编码、按（设备，ts）去重窗口由数据时间 10 分钟改为 2 分钟，按估算存档写入量约降为 1/14；实测待 V0.5-A 测试报告第 5.9 节（`4fbd7db`）。
- 2026-12-14 V0.5-B：规则与告警。三类规则各为规则运行时里的一个处理器（`rule.threshold` / `rule.offline` / `rule.daily`，实例键 = 规则 id），阈值持续完全由数据驱动、缺测不改状态，离线只依据 EMQX 上下线事件，按日累计按站点时区、低于下限在次日 0 点 + 10 分钟判定；开启 / 恢复经副作用事务先写 `alarm_effect_key` 键行（`on conflict do nothing`）再写告警、时间线与发件箱，告警以数据库为准、id 取序列；定时器只在追上流尾时触发（重放不按墙上时钟多开告警）；实施中裁定：部分观测日不判低于、定时器回调遇版本变化自己应用配置变更、超前 24 小时的时间戳忽略、离线 N 改大按新 N 重新登记、清理任务恢复不发通知、`NO_RECIPIENTS` 也占合并窗口、邮件至少一次、产品被规则引用时不能删除；邮件经发件箱与 server 内发送器（`skip locked` 认领、5 分钟租约令牌、8 次退避、同一（规则，设备）10 分钟合并、最终状态必达），收件人 = 对设备有 `alarm.read` 且开着告警邮件的用户 + 规则另填邮箱；新权限点 `alarm.read` / `alarm.ack` / `rule.manage`；`callAsSystemQuietly` 使用者增至八处；Flyway V22 表结构、V23 演示；e2e 增至 17 个场景（告警跨换主恰好一次）；只改 server 与 web（`2026-12-11-conduit-v0.5b-rules-alarms-design.md`、`docs/test-reports/2026-12-11-v0.5b-rules-alarms.md`）。
- 2026-12-14 V0.4-D：网关与子设备。产品节点类型 DIRECT / GATEWAY，管理员绑定子设备（每网关 ≤ 200 台、无多级、不自动注册，绑定即授权、子设备无需密钥）；网关在自己的 `up/sub/*` 批量上报，transport 只拆外层、按子设备写入各自的流、整组写成功才 PUBACK，坏报文 `INVALID_GATEWAY_BATCH`；server 与规则运行时逐条校验绑定（`SUB_DEVICE_NOT_BOUND`，下线豁免）；在线状态加来源 `via`、下线只撤销同来源的在线；网关掉线经 Redis 网关 Key 集合筛选后跨租户查子设备级联下线（`gateway-cascade`），失败等认领重投；解绑写下线尽力而为；指令与影子经网关时复核租户与绑定后在下行条目写 `fullTopic`（`downlink-route`）；子设备经网关在线时轮换与 OTA 409 `SUB_DEVICE_VIA_GATEWAY`、批量 SKIPPED；Flyway V24 / V25（跳过 V0.5-B 的 V22 / V23，须先合 V0.5-B）；升级先 server 后 transport；全量 e2e、演示核对与直连回归压测待执行（`2026-12-14-conduit-v0.4d-gateway-subdevices-design.md`、`docs/test-reports/2026-12-14-v0.4d-gateway-subdevices.md`）。
- 2026-12-14 V0.4-D 终审修复：规则运行时对经网关的下线不再豁免绑定校验（只接受通过绑定校验或 `source=cascade|unbind` 的 server 写出下线），`DeviceEvent` 带 `via`，V0.5-B 合入时离线处理器须按 via 过滤下线（2026-12-15 合并时完成）；停用 / 退役网关时为子设备写 unbind 下线（绑定保留），下行路由在网关停用或租户停用时退回直连；设备视图加 `hasGateway`（不按范围过滤）区分「直连」与「经网关（无权查看）」；V25 改为两台网关各绑 8 台、留 4 台直连；回滚改为先 transport、排空、后 server，重升级前 SCAN + HDEL 清在线状态的 `via`；模拟器单台网关连不上只 WARN 跳过（spec 第 14 节、`docs/test-reports/2026-12-14-v0.4d-gateway-subdevices.md`「终审修复」）。
- 2026-12-15 V0.5-B 终审修复：离线设备改规则后定时器回调按新版本、新 N 判断（原为丢弃，离线设备从此不再告警）；上线事件或离线后的数据（两个时钟都晚于下线 10 秒）距下线满 N 即恢复、不看内存「开着」（换主重放上线先于定时器时告警会永远开着）；处理器先后只在同一时钟内比较（属性比属性、上下线比上下线），引擎 `outOfOrder` 只留作指标；定时器不为停用 / 退役设备与停用租户开告警（设备映射带状态）；`alarm_effect_key` 随租户级联删除并加 `created_at` 索引（直接改 V22）；没有规则的产品不查设备映射、映射缓存过期抖动 ±20 %；邮件主题去控制字符；批量确认按 id 升序锁行；改规则只有判定参数（判定指纹）变化才重置计时与当日累计；状态格式升为 2、能读格式 1（spec 第 3、6、11、13 节）。
- 2026-12-15：V0.4-D 与 V0.5-B 合并（`git merge main`，不变基）。Flyway V22 / V23（告警）在 V24 / V25（网关）之前；e2e 告警场景保留场景 17，网关场景改为场景 18，共 18 个；离线处理器按接入来源 `via` 判断上下线（状态格式 3），网关级联 / 解绑下线只对经该网关在线的子设备开离线计时；阈值与按日累计对经网关的属性与直连同样判定；演示规则（V23）不涉及「三相电表（华东）」，`demo-gw-02` 的间歇离线不产生演示告警，演示种子不改（`docs/test-reports/2026-12-14-v0.4d-gateway-subdevices.md`「与 V0.5-B 合并」）。
- 2026-12-16 V0.6-A：资产工作台与仪表盘，拓扑不变。组织树一次返回（≤ 2000 节点，计数只查 PostgreSQL）；设备列表 / 统计 / 告警按项目 / 站点 / 资产编码筛选，后代在 Java 展开；批量调整归属全有或全无、不做网关校验；多设备最新值按读请求处理、查不到一律 `missing`、模型外属性返回原值；enforce 下范围判断统一经 `ScopeAccess`；仪表盘布局存 jsonb、保存只校验结构（严格读取、可选 null 删除）、可见性 = 范围上持有 `dashboard.read`、取数按查看者权限（看板可见 ≠ 数据可见）；`PUT` 范围必填；网格自写不引入第三方库；新权限点 `dashboard.read` / `dashboard.manage`；Flyway V26 表结构、V27 演示看板（只取启用设备、不移动设备）；server 与 web 一起升级，e2e 不改（`2026-12-15-conduit-v0.6a-assets-dashboards-design.md`、`docs/test-reports/2026-12-15-v0.6a-assets-dashboards.md`）。
- 2026-12-16 V0.6-B：告警工作台与 CSV 导出，拓扑不变。指派 / 评论 / 手工关闭 / 重新打开不新增权限点、统一要求 `alarm.ack`；指派邮件为发件箱 `ASSIGNED` 行（`rule_id` 为空），不参与合并、只发被指派人、发送时复核；手工关闭不改规则处理器状态、不发通知，重新打开回到待确认；单条候选人在只读模式 403（唯一例外）；报表计划拆到 V0.6-C。导出同步流式、超上限（5 万 / 历史 20 万）整次 400 不截断、每实例并发 4、告警导出按（开启时刻，id）键集分页、纯数字单元格不加公式前缀、导出路径网关超时 300 秒（nginx，分布式部署另有 HAProxy `set-timeout`）；Flyway V28 只含表结构；server 与 web 一起升级，全部 server 升级完成前不要指派，回滚前把 PENDING 的 ASSIGNED 行标 SENT（`2026-12-16-conduit-v0.6b-alarm-workbench-export-design.md`、`docs/test-reports/2026-12-16-v0.6b-alarm-workbench-export.md`）。
- 2026-12-22 V0.6-C：报表计划，拓扑不变（server 内一个守护线程、PostgreSQL 三张表、SMTP 多一类邮件）。三类报表（告警汇总、设备状态、遥测）复用 V0.6-B 导出器的列与写行（导出器拆为「校验计数 + `writeRows`」，导出输出不变）；遥测以周期起点为原点查小时桶、周 / 月报在 Java 中按本地日加权归并（spike：InfluxDB 3.12 参数化原点可用）；定时运行以（计划，周期起点，周期终点）唯一保证恰好一次，错过的周期只补最近一个，修改 / 启用先补入已到期的运行，停用期间错过的周期重新启用后不补；生成与发送是两条独立的 `skip locked` 认领（租约 10 / 5 分钟，应用时钟），邮件至少一次，5 次后 FAILED，400 / 500 直接 `QUERY_ERROR`，非致命 Error 直接 `GENERATION_ERROR`；内容 gzip 存 `bytea`、未压缩 20 MiB / 附件 10 MiB 上限，无 SMTP 停在 READY、超过 48 小时不补发；负责人 = 创建 / 修改 / 启用者，失权自动停用计划（范围对象不在 `SCOPE_NOT_FOUND`、负责人看不到范围或缺权限 `OWNER_NO_ACCESS`），只读授权模式照常生成（`ScopeAccess.holds`）；收件人发送时按数据权限过滤、不看告警邮件开关；下载要求 `report.read` + 数据权限（同日最终审查修复：数据权限按运行快照范围判断，`FAILED(SEND_ERROR)` 可下载，自动停用按复核时负责人条件更新，自动停用的计划立即运行 409 `REPORT_SCHEDULE_DISABLED`，生成中断重新认领计次）；新权限点 `report.read` / `report.manage`；`callAsSystemQuietly` 使用者增至九处；`SCOPE_IN_USE` 同时数报表计划；Flyway V29 表结构、V30 演示（三条停用计划）；server 与 web 一起升级（`2026-12-16-conduit-v0.6c-report-schedules-design.md`、`docs/test-reports/2026-12-22-v0.6c-report-schedules.md`）。
- 2026-12-23 V0.7-A：开放 API，拓扑不变（server 内一个认证过滤器与一个审计线程、PostgreSQL 两张表、Redis 限流键）。API 密钥挂在租户用户名下（不做独立应用账号与 OAuth2，集成用专用「集成账号」用户），权限 = 用户当前权限 ∩ 访问级别（只读 / 同用户权限两档，不做细粒度作用域）∩ 开放清单（白名单，身份、权限、密钥、平台接口不开放）；secret 只存 SHA-256（256 位随机数不用慢哈希），每请求回源不缓存，校验、最后使用、审计写入与清理用 `JdbcTemplate`（认证 / 审计例外，`callAsSystemQuietly` 仍九处），回源失败 503 `API_KEY_AUTH_UNAVAILABLE`；被要求改密码的用户其密钥暂停；平台管理员与代入身份不能创建密钥（代入可吊销）；过滤器在 `JwtAuthFilter` 之前、完全跳过 OTA 下载；只读密钥可调批量任务预览，导入预览按写；限流按密钥与租户自然秒固定窗口（Lua 取 Redis `TIME` 拼键，只适用于非 Cluster Redis），Redis 故障放行，被拒也计入密钥计数（超出密钥自身上限的不计入租户），403 不耗额度，租户上限为部署变量 `CONDUIT_API_TENANT_RATE_LIMIT`；审计异步批量、尽力而为、保留 30 天，不记查询串与请求体，401 不审计；OpenAPI 文档不分组、用 `OpenApiCustomizer` 按同一清单过滤、`servers` 固定 `/`、只强制 `@Tag`；签名、幂等键、IP 白名单不在本期（同日补充内置接口文档页：前端 swagger-ui-dist 5.36.0 渲染，`2026-12-23-conduit-v0.7a-api-docs-page-design.md`；随后并入登录用户可见的「接入中心」`/access`：快速开始、设备接入与系统接入两份文档在界面渲染、接口文档，两份接入文档改为面向外部读者措辞，`2026-12-23-conduit-v0.7a-access-center-design.md`）；新权限点 `apikey.manage`（租户级）；Flyway V31 只含表结构、无演示种子；平台管理员菜单「租户」更名「租户管理」；server 与 web 一起升级（`2026-12-23-conduit-v0.7a-open-api-design.md`、`docs/test-reports/2026-12-23-v0.7a-open-api.md`）。
- 2026-12-23 国际化 A：界面与报错，拓扑不变（server 多一个错误目录、Flyway V32 一列）。后端为错误文字唯一来源（前端直接显示有码响应的 `detail`，不在前后端各存一份）；`ApiException` 只接受码、目录键与参数，码与文字键分开（`error.<CODE>[.<变体>]`）、码名不变，参数只放原始值、需翻译的片段写进句子或拆变体；每个错误都带 `code`（八个状态默认码另加 405 / 406 / 413 / 415 与 `HTTP_<状态码>`），中文目录与原 `detail` 逐字相同；语言只看 `Accept-Language` 首选主语言（`en` 为英文，其余与缺省为中文），不读账号保存值；Spring MVC 校验 / 解析错误统一 400 `INVALID_REQUEST`（带 `path`，中文 `detail`，原为英文无码），方法参数校验失败由 500 改为 400，内建约束文字也取自目录（不随 JVM 语言），problem 内容类型一律 `application/problem+json;charset=UTF-8`（MVC 与过滤器层一致）；逐行说明用 `LocalizedMessage` 在序列化时本地化；批量任务按码分支冻结为基线码集合；前端 vue-i18n 11.5.3 词条为 TS 对象（`zh-CN` 为类型基准）、语言菜单在顶栏与登录页、切换不刷新、保存到账号（`app_user.locale`，失败不回滚界面语言）、确认框统一 `confirmAction`（英文按钮 OK）；前后端守护测试阻止写死中文与无码异常；MVC 之外的 `/error` 路径、已存库的服务端中文、OpenAPI 文档、邮件、CSV / 报表、接入说明英文版归国际化 B；英文由开发方翻译并附术语表 `docs/reference/i18n-glossary.md`；`callAsSystemQuietly` 使用者仍九处；server 与 web 一起升级；下一项为平台密钥（`2026-12-23-conduit-i18n-a-ui-errors-design.md`、`docs/test-reports/2026-12-23-i18n-a.md`）。
- 2026-12-24 平台密钥（V0.7-A 补充），拓扑不变：平台管理员创建、只能调平台接口的 `cdp_…` 密钥，独立表与独立前缀（不把 `api_key.tenant_id` 改可空，免得「租户为空」散进所有查询）；范围按方法 + 路径逐个登记并由测试强制归类；所有者决定不能进入 / 停用 / 删除 / 启用租户、不能读租户用户名单、最长 90 天，实施中另排除重置租户管理员密码与设备自检计数；过期密钥不占数量与名称；平台接口文档为 springdoc 分组，其余分组地址与 YAML 变体一律拒绝；Flyway V33 只含表结构；同期各列表操作列固定在右侧（`2026-12-24-conduit-v0.7a-platform-api-keys-design.md`、`docs/test-reports/2026-12-24-platform-api-keys.md`）。
- 2026-12-24 国际化 B：告警说明、邮件、CSV、报表、接口文档与接入说明英文版，拓扑不变。所有者决定语言一律跟随界面语言、不另设选项（另填邮箱跟规则创建人、报表跟负责人），已有告警说明（含带数值的）也要有英文；因此库里继续存中文，显示时识别固定句式并逐字回验，不采用另存码与参数（旧数据仍须识别句式，等于两套）；代价是中文句式成为存储格式；Flyway V34；server 与 web 一起升级（`2026-12-24-conduit-i18n-b-content-design.md`、`docs/test-reports/2026-12-24-i18n-b.md`）。
- 2026-12-24 V0.7-B 第一批 事件推送：告警变化与设备上下线由平台主动 `POST` 到租户配置的地址。所有者决定分两批（第二批为设备数据转发，先 HTTP 与 Kafka、MQTT 延后）、只给租户管理员与进入租户的平台管理员、不做跨租户的平台推送、默认禁止内网地址由部署放行、异常不发邮件；待发记录改用时间线触发器写入（四处写入一处不漏）；同期「规则运行时」页面改名「规则引擎」；新权限点 `push.manage`，`callAsSystemQuietly` 使用者增至十处，Flyway V35，server 与 web 一起升级（`2026-12-24-conduit-v0.7b-webhooks-design.md`、`docs/test-reports/2026-12-24-v0.7b-webhooks.md`）。
- 2026-12-25 V0.7-B 第二批 数据转发：设备数据持续送到租户的 HTTP / Kafka / MQTT。所有者决定失败处理与事件推送一致（最长 72 小时）、每个转发 1 GB 空间上限、保留逐批记录且失败可重发、三种方式一起做（MQTT 提前，RabbitMQ 随后，不直写客户数据库）；取数放在规则运行时、与存档同一事务，不放入库流水线（数据库故障会拖住入库），不另开消费组（多解码一次，总线也撑不了 72 小时），不从时序库补查（漏掉晚到数据）；`callAsSystemQuietly` 使用者增至十一处，新增依赖 `kafka-clients`，Flyway V36，server 与 web 一起升级（`2026-12-25-conduit-v0.7b-data-forwarding-design.md`、`docs/test-reports/2026-12-25-v0.7b-data-forwarding.md`）。
- 2026-12-25 分布式故障演练：三节点各正常停止与断电，修正后带 `id` 的数据最终零丢失。查出并修正 EMQX 心跳、共享订阅分发、InfluxDB 断电自愈三项；推翻「EMQX 社区许可技术上不阻止组网」（`docs/test-reports/2026-12-25-distributed-drill.md`）。
- 2026-12-25 分布式部署包的 EMQX 由 5.10.5 改为开源 5.8.9。10-19 升级到 5.10.5 的原因（transport 正常交接丢数）只出在已关闭的磁盘持久会话上：5.8.9 上 9 轮高负载正常交接共 90 万条零丢失，e2e 故障场景通过（`docs/test-reports/2026-12-25-emqx-589-handover.md`）。5.8 是旧系列，之后不再有新功能；升级 6.x 见 roadmap。
- 2026-12-25 V0.7-C 配置导入导出：一个 JSON 文件，先预览再导入。所有者决定带上自定义角色与报表计划、项目管理员不开放；预览采用「真做一遍再撤销」，不另写一套判断，保证预览通过就能导入；有问题的项不挡其余项；不做平台内租户直接复制（跨环境仍要文件）；不加表、拓扑不变（`2026-12-25-conduit-v0.7c-config-transfer-design.md`、`docs/test-reports/2026-12-25-v0.7c-config-transfer.md`）。
- 2026-12-25 侧栏菜单：分组可折叠并记住，「数据推送、API 密钥、平台密钥、接入中心」从系统管理拆成「开放集成」，「设备接入」与「设备控制」合并为「设备管理」；「配置导入导出」改名「配置迁移」。比较过「系统管理收成一项、页内二级导航」，因常用的「用户」要多点一次而不采用。
- 2026-12-25 V0.8 顺序：A 自动备份与恢复 → C Kubernetes → B 监控告警（C 用 k3s 实施，部署包写标准 Helm，控制台用 Headlamp）。V0.8-A：所有者接受最多丢 1 小时配置、1 天历史；整库导出而不做连续归档（多一套工具，库很小）；备份容器而不是宿主机定时任务（`2026-12-25-conduit-v0.8a-backup-restore-design.md`、`docs/test-reports/2026-12-25-v0.8a-backup-restore.md`）。
- 2026-12-25 V0.8-C Kubernetes 部署：Helm 部署包，应用多副本、数据服务单份（所有者同意；多副本要另引入每种一套的管理程序，两台机器也凑不够多数）；用 k3s 不用 kubeadm（省内存，部署包通用）；控制台 Headlamp 单独安装（`2026-12-25-conduit-v0.8c-kubernetes-design.md`、`docs/test-reports/2026-12-25-v0.8c-kubernetes.md`）。
- 2026-12-28 V0.8-B 监控告警：Prometheus 判断、Alertmanager 发邮件，四种部署缺省开启。不用 Grafana 自带告警（规则不能自动测试、看板要常开），不由 server 自己检查（它停了就没有通知）；演示先发到演示收件箱（所有者同意）（`2026-12-28-conduit-v0.8b-monitoring-alerts-design.md`、`docs/test-reports/2026-12-28-v0.8b-monitoring-alerts.md`）。
- 2026-12-28 首页与平台首页改版：只给总数看不出问题，改为先说哪里不正常、先处理什么。上报条数在入库时计数，不从时序库数（会读一整天全部设备的文件）；5 万台时逐台读状态要 3 秒，改用共用快照；不改 `/overview` 与 `/platform/overview`，外部系统可能在用（`2026-12-28-conduit-home-overview-design.md`、`docs/test-reports/2026-12-28-home-overview.md`）。
- 2026-12-29 V0.5-C 计算字段：入库时按公式算好与原始测点一起存，不在查询时算（曲线、告警、导出、转发、汇总每处都要实现）；所有者决定群通知不做，客户经事件推送自行接入；告警升级（没人处理时邮件通知下一个人）也不做（`2026-12-29-conduit-v0.5c-computed-fields-notify-design.md`、`docs/test-reports/2026-12-29-v0.5c-computed-fields.md`）。
- 2026-12-29 V0.8-D 稳固性：加密接入、断开停用设备、在线状态与 EMQX 核对、清理无用消费者。所有者同意加密缺省关闭、transport 的 EMQX 密钥改为管理员角色（同时从 Prometheus 去掉）；断开经下行流交给 transport，server 不持有 EMQX 凭据；在线状态不用「多久没数据就算离线」，因为上报间隔各不相同（`2026-12-29-conduit-v0.8d-hardening-design.md`、`docs/test-reports/2026-12-29-v0.8d-hardening.md`）。
- 2026-12-29 V1.1-B Modbus 采集：所有者决定点表在平台上配（不放在现场文件里）、先只读、用模拟设备验收；采集程序复用网关协议，不新建接入通道（`2026-12-29-conduit-v1.1b-modbus-collector-design.md`）。
- 2026-12-29 V1.1-A HTTP 上报：所有者否定由 server 接收，定为 transport 接收，经 web 入口转发；离线时长缺省 10 分钟、按产品可改（业界参照 ThingsBoard 缺省 10 分钟）；只上报不下发，不做长轮询取指令，不用 API 密钥代设备上报；实测一个 transport 约 2,400 条/秒（`2026-12-29-conduit-v1.1a-http-uplink-design.md`、`docs/test-reports/2026-12-29-v1.1a-http-uplink.md`）。
- 2026-12-31 V1.1-D 接入协议与 CoAP：所有者定产品选协议、设备显示实际用的、不同只提示不拦截；CoAP 原定用 EMQX 网关，实测重启的设备登录不上，改由 transport 接收、第一版只上报；顺序为 CoAP → LwM2M，MQTT-SN 与私有 TCP 等客户或报文（`2026-12-31-conduit-v1.1d-more-protocols-design.md`、`docs/test-reports/2026-12-31-v1.1d-coap-uplink.md`）。
- 2026-12-30 V1.1-C OPC UA 采集：所有者定用定时读而不是订阅、PLC 密码留在现场配置文件；用现成的 Milo 库（加密与编码复杂，不自己写），不做 OPC DA；算法实施中由「最强」改为优先 Basic256Sha256（`2026-12-30-conduit-v1.1c-opcua-collector-design.md`）。
- 2026-12-28 历史数据小时汇总：7 天、30 天曲线提速。汇总与标记放时序库（不放 PostgreSQL：恢复备份要一起回去，且量大会撑大整库备份），补传登记放 Redis；不换收费版时序库、不靠加大缓存（`2026-12-28-conduit-history-rollup-design.md`、`docs/test-reports/2026-12-28-history-rollup.md`）。
- 2026-12-23 V0.7-A 终审修复：认证过滤器绑定租户后的每一步都在 `try` 内、`TenantContext` 无条件清理、审计异常不掩盖业务异常；租户限流计数只在密钥未超自身上限时才加一（狂刷的密钥不饿死同租户其他密钥）；权限网关与 Spring Security 的 401 / 403 / 404 统一带码（`UNAUTHENTICATED` / `FORBIDDEN` / `NOT_FOUND`，异常自带的码优先）；最后使用时间按认证查询读到的 `last_used_at` 跳过、只在放行后更新；限流器对任何运行时异常放行；YAML 文档变体对密钥 403（`docs/test-reports/2026-12-23-v0.7a-open-api.md`「终审修复」）。
- 2026-12-23 所有者决定：国际化作为 V0.7-A 之后紧接着的独立子项目——vue-i18n（zh-CN + en）覆盖全部界面文案、后端错误信息按 `code` 翻译、建立全系统错误码目录与统一错误处理；V0.7-A 本身不引入 i18n 基础设施（`roadmap-saas.md` V0.7）。

**租户、组织与身份**
- 2026-10-16 V0.2-C：三种角色、JWT 声明、`SecurityConfig` 路径矩阵、强制改密码、平台接口与代入、停用租户（`2026-10-16-conduit-v0.2c-tenants-users-design.md`）。
- 2026-10-22：租户隔离用拦截器 + 组合外键 + 受控系统通道（`2026-10-22-conduit-tenant-isolation-design.md`）。10-27 复核：**不采用 RLS，不再定期重提**；唯一触发条件是出现真实的跨租户泄露。
- 2026-10-26 V0.3-B1 / B2：组织骨架（V6 / V7）与项目 / 站点授权（`2026-10-26-conduit-v0.3b-organization-rbac-design.md`、`docs/reference/authorization.md`）。
- 2026-10-27 V0.3-B3：服务端会话、授权版本、一次性邀请。租户密码策略、锁定、MFA **不实施**，也不预留字段。邀请携带范围角色**不实施**。B 阶段只剩 B4 持久化审计。
- 2026-11-23 V0.3-C：**不实施**。租户维持启用 / 停用两种状态与「只能删除空租户」，不做生命周期状态机，也不预留区域 / 集群 / 存储路由字段；演示数据剥离与 production / demo 启动模式同样不做，演示数据继续随迁移 V4 / V7 进入每个环境。理由：收费 SaaS 已暂缓，当前环境都用于演示与压测。有真实生产部署或收费 SaaS 恢复时再评估（`roadmap-saas.md`）。
- 2026-11-25：V0.3 收尾。B4 持久化审计、D 计量配额、E 资源治理、F 工程与运维基线（CI、备份恢复、告警规则）**暂缓**，收费 SaaS 恢复或有真实生产部署时再做；10-21「CI 暂不建设」的决定不变。主线转入 V0.4-A 设备控制最小闭环（属性下发 / 影子、RPC、批量任务骨架）（`roadmap-saas.md`）。

**遥测与界面**
- 2026-10-15：界面刷新（统一框架、暗色模式、列表套件、首页总览）、设备列表筛选、数据驱动在线状态、日志落盘、InfluxDB Explorer；ECharts 由 5.6.0 升至 6.1.0（XSS 公告 GHSA-fgmj-fm8m-jvvx）。
- 2026-10-26：全局遥测语义「null = 未上报，0 = 有效值」；聚合返回完整时间桶，空桶为 null，前端断线。
- 2026-10-27：历史扫描上限的根因是两个 InfluxDB 默认值相乘；`INFLUXDB3_QUERY_FILE_LIMIT=5000`，错误码 `HISTORY_SCAN_LIMIT`，分段查询留到 V0.3-E。
- 2026-10-29：平台首页「实时吞吐」，口径为本进程、重启归零（2026-12-03 起改为全集群口径）。

**部署、观测与流程**
- 2026-10-16：部署包定为 `deploy/dev` 与 `deploy/standalone`，`package.sh` 打包；旧的 `build-local.sh`、`sync-to-host.sh`、`infra/`、`full/` 已删除（`2026-10-16-conduit-deploy-packages-design.md`）。
- 2026-10-20：产品名 Conduit IoT，Maven 根工程 `dev.conduit:conduit-iot`；SaaS 路线以 `docs/roadmap-saas.md` 为准，演示数据须从正式生产基线中剥离（`2026-10-20-conduit-demo-seed-design.md`）。
- 2026-10-20：架构图统一为单一 SVG 源文件，并确立架构同步规则；每次实际测试都要留报告。
- 2026-10-21：V0.3 拆为 A～F 六个子项目；CI 暂不建设，理由见 roadmap。
- 2026-10-26：新功能必须带可复现的演示数据。
- 2026-10-28：性能观测栈（profile `metrics`，2026-12-28 起指标部分缺省启动）；server 指标走 `/internal/metrics`。
- 2026-10-29：看板按数据流重排，增加守恒差面板。
- 2026-10-29：压测改用计数守恒判据；压测前必须回读运行配置（部署漂移曾导致决定写错）。
- 2026-10-29：所有者确定目标为「当前压测 VM 上不崩溃的最大吞吐」，信箱上限可按实测调大，堆上限不得上调。
- 2026-10-30：拆分部署包 `deploy/split`；容器名全部固定，EMQX 统一为 `conduit-emqx`（`2026-10-30-split-deployment.md`）。
- 2026-11-14：与 ThingsBoard 架构对照后，把三处架构短板记入 `roadmap-saas.md` 第 2 节：按设备分区归属（V0.5 前定）、总线磁盘保留（V0.8）、时序库高可用（V0.8 前定）。
- 2026-11-14：明确三种部署形态：独立部署（1 台）、拆分部署（EMQX 单独 1 台）、分布式部署（多节点，V0.8）。定义写在 1.2「日志与部署」与 README（所有者要求）。
- 2026-11-14：与 ThingsBoard 4.3 同机对照（8 vCPU，默认配置）：3 测点无损吞吐 Conduit 12,000 条/秒、ThingsBoard Kafka+Cassandra 3,000、默认部署 1,000。ThingsBoard 主队列默认超时跳过，过载会静默丢已确认数据。发压器补发同 ts 会被幂等覆盖而误判丢数，已改为同设备 ts 严格递增（`2026-11-14-thingsboard-comparison.md`）。
- 2026-11-02：交接文件只放 `docs/handoffs/`，全局 `~/.codex/AGENTS.md` 已同步。
- 2026-12-10：规则引擎底座定为「分区旁路」三层映射：设备 → 1024 个固定槽 → S 条上行流（起步 16，翻倍扩容）→ 规则运行时实例；入库不变，规则引擎旁路读同一份数据，状态内存 + PostgreSQL 存档；V0.5 第一批规则为阈值持续、离线超时、按日累计 + 告警开启 / 恢复 / 确认与邮件通知。比较过定时查库、状态放 Redis、Flink 与 ThingsBoard（`roadmap-saas.md` 第 2 节与 V0.5）。
- 2026-12-10：文档整理。spec / plan 统一为 `YYYY-MM-DD-conduit-<主题>`，计划与设计同日期同主题，测试计划 `-test-plan`、验证 `-spike`；`docs/superpowers/README.md` 为索引，每份设计开头有状态行；`docs/backlog-v0.2.md` 改名 `docs/backlog.md`；`docs/experiments/` 并入 `docs/script/durability/`；新增 `docs/README.md`、`deploy/README.md`、`deploy/demo/README.md`；部署文档仍留在 `deploy/`（离线包不含 `docs/`），`split` 与 `standalone` 的升级与回退步骤拆到各自的 `UPGRADING.md`，README 只讲部署与配置。
- 2026-12-28：docs 与 deploy 再整理。对外接入说明放 `docs/guides/zh`、`docs/guides/en`，内部长期说明放 `docs/reference/`，持久性验证归入测试报告，演示脚本只放 `deploy/demo/`，新增测试报告索引；`distributed` 的升级与回退也拆到 `UPGRADING.md`。部署包路径与 `docs/script/loadtest` 不移动。

**方法教训**
- 2026-10-28：Redis `commandstats` 会把 Lua 内部调用一并计数；模型与实测不符时，先怀疑模型。
- 2026-10-28：容量参数必须同时核对吞吐与失效日志。只看吞吐时漏掉了 inflight 1024 超过信箱上限 1000 导致的强杀。
- 2026-10-29：发压器测量假象。模拟器重置了压测设备的密钥，而 paho 连接时被拒绝鉴权也不报错。识别特征：接入量恰好是名义目标的固定比例。
- 2026-10-29：观测改动必须走通展示端到数据源的完整链路；预警阈值须用过载与健康两组历史数据验证后才能标红。
- 2026-10-29：「命令成功但未生效」一律以回读结果为准，例如配置键写错层级会被静默忽略。

**压测结论**（详见各报告）
- 2026-10-29 单机部署压测 VM：可靠无损 11,500 条/秒，16,000 为硬件墙（`2026-10-29-vm-max-throughput.md`）。
- 2026-10-30 拆分部署：
  - 每 10 秒 1 条：2.5 万台无损（`2026-10-30-device-ladder-split.md`、`2026-10-30-ring-timeout-retest.md`）。
  - 早先的掉线源于宿主机 CPU 紧张导致虚拟网卡丢包，而非连接半开（`2026-10-30-auth-timeout-investigation.md`）。
  - 压测 VM 一律用 vmxnet3 网卡，接收环 4096（已持久化）。
- 2026-11-12 拆分部署 1,000 台设备逐档提速：可靠无损入库 5,000 条/秒；8,000 条/秒共 3 次、2 过 1 不过（不过的一次仅因约 13 秒的 `runq_overload` 告警），均守恒、零掉线，属边缘，p99 在 37～766 毫秒间波动。四种压测方法（固定连接提速、固定频率加设备、同速率换连接形态、真实画像验收）见 `2026-11-12-conduit-loadtest-methods-test-plan.md`，对外容量以真实画像验收为准。另查明：旧报告的「发压机 CPU」实为宿主机整机 CPU，发压进程在 8,000 条/秒下只用约 2.2 个核；`ladder.py` 改为分别记录发压进程、整机与 VMware 的 CPU，可信度判据拆为「最忙发压进程 ≤ 单核 85%」与「整机平均 ≤ 85%」（`2026-11-12-qps-tps-1k-devices.md`）。
- 2026-11-12 压力测试（拆分部署，1,000 台逐档提速至崩溃）：队列不限时 25,000 条/秒起 EMQX 被 OOM 杀；改为队列 5 万后至 30,000 条/秒 EMQX 与连接均不被杀，无损上限 15,000 条/秒，拐点为 EMQX 主机 CPU（`2026-11-12-stress-to-failure.md`）。对外仍按 5,000 条/秒可靠。
- 2026-11-13 独立部署（1 台 8 vCPU，all in one）压力测试：信箱 10000、队列 5 万时零强杀，无损上限 15,000 条/秒，瓶颈为 EMQX 与后端共用的 CPU（`2026-11-13-standalone-session-limits.md`）。
- 2026-11-13 测法三、四（拆分部署）：同为 5,000 条/秒时连接数越多 EMQX CPU 与内存越高；真实画像（30 测点、混合间隔、半数可靠上报）2.5 万台 30 分钟与 1 万台 2 小时浸泡均无损，压测产品扩到 30 个测点（`2026-11-13-loadtest-methods-3-4.md`）。
- 2026-11-01：每秒 1 条的设备数上限为 5,000～6,000 台，瓶颈是 EMQX 主机 VM 的内核收包 softirq，属本地虚拟化网络的上限。后续方向待所有者决定，见 `docs/handoffs/2026-11-02-split-loadtest-ceiling.md`。
- 2026-11-16 测法五：集中上线 2.5 万台三档守恒、零拒绝；断网补传丢数，根因为补传洪峰使 transport 订阅连接信箱溢出被强杀、内存会话丢失；可靠上报设备可感知并重发。另发现 128 的 EMQX 运行配置（inflight 1024、开启 force_shutdown）与本文记载不一致（`2026-11-16-connect-storm-outage-replay.md`）。
- 2026-11-16：断网补传对照——修正发压器后仍少 25 万条（transport 订阅连接被强杀 5 次）；`max_conn_rate=200/s` 能止损但 2.5 万台上线需 723 秒；EMQX 每连接 `messages_rate` 无全体合计且会限住 transport，不可用。推荐方向：transport 独立内部监听器与 zone（关闭强杀、放大队列），待所有者决定。RPS 无收益，每秒 1 条 10,000 台通过（`2026-11-16-connect-storm-outage-replay.md`）。
- 2026-11-16：transport 改连 EMQX 内部监听器 `tcp:internal`（1884，zone `transport`：信箱 20 万、会话队列 10 万，堆上限不变），默认 8 条连接，内部监听器只许 transport；根治断网补传洪峰下订阅连接被强杀丢数（`2026-11-16-conduit-transport-internal-listener-design.md`）。11-19 起单连接会话队列改为 1.5 万、默认 64 个身份。
- 2026-11-17：transport「单活多备 + 选主」认定为历史包袱：10-16 为磁盘持久会话（不支持共享订阅）被迫采用，前提已于 10-28 / 10-29 消失。所有者决定先验证「EMQX（商业版）Kafka 数据集成直写、去掉 transport」，不通过再做身份池多活（`roadmap-saas.md` 第 2 节）。
- 2026-11-17：验证 EMQX 直写后，所有者决定**保留 transport，改为横向扩展**。直写 Kafka 可以替代 transport；直写 Redis Streams 有超时丢弃、无持久缓冲、洪峰耗尽内存的问题，比 transport 弱（`2026-11-17-transport-necessity.md`）。
- 2026-11-19：所有者决定收费 SaaS 暂缓、先完善功能；讨论确定的方向（可靠上报硬性要求、总线改 MQ、多协议、批量上报、单元化、分库、上云、待验证候选、EMQX 升级）记入 `roadmap-saas.md` 4.1 节；transport 多活之后主线先做 V0.3-C 与 V0.3-F。
- 2026-12-11 V0.5-A 回归（拆分部署，应用主机 8 GB，基线时 12 GB）：真实画像 2.5 万台 30 分钟合格，入库 TPS 1,917（基线 1,913）、p99 46 ms；每秒 1 条 8,000 台开着规则运行时三轮不合格（两轮掉线、p99 1.98～7.4 秒、EMQX `long_schedule` 23～86 次），同环境关掉规则运行时一轮零掉线、p99 836 ms、仅 1 次过载告警；宿主机持续换页，不能判定回退，待按基线条件复测。规则运行时（仅自检处理器）成本：server 多约 0.4～0.6 核，`rule_slot_state` 整槽重写使 PostgreSQL WAL 0.8～2.1 MB/秒，积压 ≤ 0.45 秒、存档平均 90～330 ms（`docs/test-reports/2026-12-10-v0.5a-device-partitioning.md` 第 5 节）。
- 2026-12-15 V0.4-D 回归（拆分部署，合并 V0.5-B 后的 `a0403aa`，应用主机 7.6 GB，演示规则与 2 台模拟网关在运行）：真实画像 2.5 万台 30 分钟合格，计数守恒 3,420,376、零掉线，入库 1,900 条/秒（行数 ÷ 1,800，与 V0.5-B 相同）、p99 42 ms（V0.5-B 72 ms），规则运行时积压 ≤ 0.41 秒，WAL 0.27 MiB/秒；网关代报不影响直连链路（`docs/test-reports/2026-12-14-v0.4d-gateway-subdevices.md`）。
- 2026-12-29 V0.5-C / V0.8-D / V1.1 回归（拆分部署）：真实画像 2.5 万台重跑合格（守恒、零掉线、p99 74 ms；首轮因发压电脑过载不合格），配 5 个计算字段也合格（p99 350 ms）。叠加 5,000 台 HTTP 设备（每秒 500 条）零丢失、零掉线，但 MQTT p99 1,529 ms 未达标，两台虚拟机当时同时卡顿，是否为物理机所致未证明（`docs/test-reports/2026-12-29-v1.1a-http-uplink.md` 第 3 节）。重建 EMQX 容器后必须回读会话上限。
