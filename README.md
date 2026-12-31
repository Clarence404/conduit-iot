# Conduit IoT

Conduit IoT 以建设面向工业、能源、园区与设备运营场景的生产级多租户 IoT SaaS 平台为目标。当前版本已跑通「设备 MQTT / HTTP / CoAP 上报 → 接入 → 总线 → 处理 → 时序存储 → Web 展示」主链路，正在按 SaaS Roadmap 补齐安全隔离、设备控制、规则引擎、资产与仪表盘、开放生态、云原生和商业化能力；生产就绪状态以阶段验收与测试报告为准。

功能：产品与设备管理、租户内客户/项目/站点/资产组织模型与管理界面、设备组织归属（V0.3-B1）、MQTT 接入与鉴权、物模型逐测点校验与可插拔解码（V0.2-A）、设备历史曲线（V0.2-B：设备详情「历史」标签页，按时间范围自动聚合，多测点联动缩放）、前端体验优化（首页总览、分组侧栏与面包屑、设备指标卡片与迷你趋势线、暗色模式与侧栏风格切换）、多租户与用户管理（V0.2-C：平台管理员管理租户并可进入租户代为操作，租户管理员管理本租户的产品、设备与用户，只读用户只能查看）、可靠性加固（V0.2-R/R2；transport 身份池多活：多个实例同时工作、在线调大身份池；设备收到平台持久接收回执前保留并重发本地副本；模拟器按物模型模拟各演示租户的设备）、单设备指令（V0.4-A1：物模型「服务」定义，设备详情「控制」标签对在线设备下发，设备回执后显示结果，并区分「未下发」与「结果未知」）、设备影子（V0.4-A2：物模型属性可标为「可写」，设备详情「影子」标签设置期望值，设备离线时保存、上线后自动补发，按版本确认，并与上报值对比显示是否已同步）、批量任务（V0.4-A3：按产品加项目 / 站点 / 资产圈选设备，批量设期望值或批量调用服务；速率限制、灰度首批、失败率阈值自动暂停、暂停 / 继续 / 取消，已下发的不撤回；每台设备的结果可追溯，多实例以租约接力执行）、设备开通与凭据（V0.4-B：CSV 批量导入设备并一次性下载密钥，自定义 deviceKey；设备详情「凭据」标签在线轮换密钥——新密钥加密后经 MQTT 下发，设备用新密钥连上即完成、旧密钥失效；批量轮换密钥作为批量任务的第三种类型；设备退役不可逆，记录与历史保留）、OTA 固件升级（V0.4-C：产品详情「固件」标签上传固件包，平台计算 SHA-256、可附厂商签名；设备详情「固件」标签对一台在线设备发起升级，经 MQTT 下发升级通知、设备经 HTTP 带一次性令牌下载（支持断点续传），按步骤上报进度，以设备重连后上报的版本等于目标版本判成功；设备列表显示固件版本；批量升级固件作为批量任务的第四种类型，已是目标版本的设备跳过）、规则与告警（V0.5-B：按产品与项目 / 站点配置阈值持续、离线超时、按日累计三类规则，约 10 秒内生效；「告警中心」查看、批量确认告警，恢复自动记录、时间线可追溯；告警邮件发给能看到该设备的用户与规则另填的邮箱，同一规则同一设备 10 分钟内合并；换主、重放不重复告警）、网关与子设备（V0.4-D：产品分直连设备 / 网关两种节点类型，管理员把电表等设备绑定到网关；网关一条报文批量代报多台子设备，子设备的数据、在线状态、指令与影子与直连设备一致，网关掉线时名下子设备随之离线；网关详情「子设备」标签、设备列表「接入方式」列）、资产工作台（V0.6-A：「资产」页按项目 / 站点 / 资产树查看设备，节点显示含后代的设备数，选中节点看设备数、在线、停用与活跃告警，设备表可加最新值列，勾选设备批量调整归属；设备列表可按站点 / 资产筛选并显示归属）、仪表盘（V0.6-A：租户、项目或站点范围的看板，8 种组件——数值、仪表、曲线、柱状对比、设备状态、设备表、活跃告警、文本，拖动缩放编辑、两人同时编辑时后保存者得到冲突提示，大屏模式全屏深色、按 1920 × 1080 等比缩放；组件取数按查看者自己的设备权限执行，缺测显示「—」不补零）、告警处理（V0.6-B：指派给人并发指派邮件、评论、手工关闭与重新打开、批量处理，菜单徽标显示指派给我且未关闭的条数）、CSV 导出（V0.6-B：设备列表、告警列表与单设备历史，按当前筛选与权限导出，Excel 打开不乱码，缺测为空单元格）、报表计划（V0.6-C：按日 / 周 / 月定时生成告警汇总、设备状态、遥测三类 CSV 报表，以附件加正文摘要发给选定的人，运行记录与文件保留 90 天可下载，可「立即运行」试发）、开放 API（V0.7-A：租户用户在「开放集成 → API 密钥」生成长期有效、可吊销的 API 密钥，外部系统带 `Authorization: Bearer cdk_…` 直接调用设备、遥测、告警、规则、批量任务、组织、仪表盘、报表等业务接口；只读 / 同用户权限两档，按密钥与租户每秒限流，每次调用可在界面查到；可下载 OpenAPI 文档导入 Postman / Apifox；登录用户可在「开放集成 → 接入中心」查看快速开始、设备接入与系统接入说明，并在「接口文档」标签在线浏览、试调开放接口，接入说明见 [`docs/guides/zh/open-api.md`](docs/guides/zh/open-api.md)）、中英文界面（国际化 A：顶栏与登录页切换中文 / English，选择保存到账号；每个接口错误都带稳定的错误码 `code`，`detail` 按请求头 `Accept-Language` 返回中文或英文、缺省中文，错误响应格式见 [`docs/guides/zh/open-api.md`](docs/guides/zh/open-api.md) 第 8 节；邮件、CSV / 报表与接入说明暂只有中文）。

当前产品路线：[`docs/roadmap-saas.md`](docs/roadmap-saas.md)。历史与专项设计文档：`docs/superpowers/specs/2026-10-14-conduit-v0.1-design.md`（V0.1）、`docs/superpowers/specs/2026-10-15-conduit-v0.2a-thing-model-design.md`（V0.2-A 物模型与编解码）、`docs/superpowers/specs/2026-10-15-conduit-v0.2b-history-design.md`（V0.2-B 历史查询与曲线）、`docs/superpowers/specs/2026-10-15-conduit-ui-refresh-design.md`（前端体验优化）、`docs/superpowers/specs/2026-10-16-conduit-v0.2c-tenants-users-design.md`（V0.2-C 多租户与用户管理）、`docs/superpowers/specs/2026-10-16-conduit-v0.2r-reliability-design.md`（V0.2-R 可靠性加固）、`docs/superpowers/specs/2026-10-20-conduit-reliable-uplink-design.md`（V0.2-R2 端到端可靠上报）、`docs/superpowers/specs/2026-11-25-conduit-v0.4a1-device-commands-design.md`（V0.4-A1 单设备指令）、`docs/superpowers/specs/2026-12-03-conduit-v0.4a2-device-shadow-design.md`（V0.4-A2 设备影子）、`docs/superpowers/specs/2026-12-03-conduit-v0.4a3-batch-jobs-design.md`（V0.4-A3 批量任务）、`docs/superpowers/specs/2026-12-04-conduit-v0.4b-device-provisioning-design.md`（V0.4-B 设备开通与凭据）、`docs/superpowers/specs/2026-12-04-conduit-v0.4c-ota-design.md`（V0.4-C OTA 固件升级）、`docs/superpowers/specs/2026-12-10-conduit-v0.5a-device-partitioning-design.md`（V0.5-A 按设备分区与规则运行时）、`docs/superpowers/specs/2026-12-11-conduit-v0.5b-rules-alarms-design.md`（V0.5-B 规则与告警）、`docs/superpowers/specs/2026-12-14-conduit-v0.4d-gateway-subdevices-design.md`（V0.4-D 网关与子设备）、`docs/superpowers/specs/2026-12-15-conduit-v0.6a-assets-dashboards-design.md`（V0.6-A 资产工作台与仪表盘）、`docs/superpowers/specs/2026-12-16-conduit-v0.6b-alarm-workbench-export-design.md`（V0.6-B 告警工作台与 CSV 导出）、`docs/superpowers/specs/2026-12-16-conduit-v0.6c-report-schedules-design.md`（V0.6-C 报表计划）、`docs/superpowers/specs/2026-12-23-conduit-v0.7a-open-api-design.md`（V0.7-A 开放 API）、`docs/superpowers/specs/2026-12-23-conduit-i18n-a-ui-errors-design.md`（国际化 A 界面与报错）。

设备接入指南（流程、连接参数、上报格式、接收平台指令、示例代码、排错）：[`docs/guides/zh/device-integration.md`](docs/guides/zh/device-integration.md)（[English](docs/guides/en/device-integration.md)）；第三方系统接入（API 密钥）：[`docs/guides/zh/open-api.md`](docs/guides/zh/open-api.md)（[English](docs/guides/en/open-api.md)）；平台运维脚本（平台密钥）：[`docs/guides/zh/platform-api.md`](docs/guides/zh/platform-api.md)。两份文档同时在平台界面「开放集成 → 接入中心」展示（登录后可见，另有快速开始与在线接口文档）。

## 架构

遥测数据统一遵守 [缺测与零值约定](docs/reference/telemetry-value-semantics.md)：null 表示该时刻未上报，0 表示实际上报零值。聚合历史空桶明确返回 null，曲线与趋势线在缺桶处断开；原始历史没有采样周期时不推测缺失时刻。

![Conduit 当前架构：设备接入、同步鉴权、异步数据流水线与存储](docs/images/architecture.svg)

图中展示当前已实现架构；后续 SaaS 能力见 [Roadmap](docs/roadmap-saas.md)。存储连线表示 server 进程的数据访问，具体入口职责见下文。

租户内组织层级与设备归属如下；已实现 B1 组织模型与 B2 授权：五个预置角色、自定义角色、项目/站点范围授权、用户页资源权限与角色管理、组织页项目成员委派。详见[授权使用与发布说明](docs/reference/authorization.md)。

![Conduit 租户内组织模型与设备归属](docs/images/organization-model.svg)

![Conduit 项目与站点授权链路](docs/images/authorization-flow.svg)

授权演示提供 `rbac-demo` 账号与 A可写/B只读/C不可见的项目、站点、资产和设备，另有 `rbac-inspector` 展示自定义只读角色和项目成员委派；初始化脚本与查看步骤见[演示说明](docs/reference/authorization.md#可复现演示)。新授权默认 shadow 观察，启用 enforce 后执行范围校验。B3 已提供邮件邀请与可吊销会话：用户页「邮件邀请」、右上角「个人设置 → 登录会话」，演示邮件在 Mailpit；演示准备见[身份治理说明](docs/reference/identity-governance.md)。密码策略扩展、MFA 数据结构和完整审计仍在后续阶段。

Flyway V7 为四个演示租户补齐客户、项目、站点与资产：共 8 个客户、8 个业务项目、16 个业务站点、48 个资产；加上系统默认组织，全新库共 12 个项目、20 个站点。174 台原有演示设备自动分配到各站点的主设备组；已有人工归属保留。打开「组织」即可查看，其他电脑使用同一版本初始化也会得到这些数据。动态遥测、最新值和在线状态仍由模拟器产生。

`conduit-server` 只有一个进程，但有两个入口：

- **① 鉴权回调（控制面）**：设备建立 MQTT 连接时，EMQX 同步调用它，拿到 allow / deny 才放行。频率低，每次连接一次。server 不可用时新设备连不上，已连接的设备不受影响。
- **② 数据流水线（数据面）**：设备每条上报都先经 transport 写入 Redis Streams（按设备分成 S 条上行流，见下文「按设备分区与规则运行时」），server 以消费组身份异步拉取全部上行流、处理、入库后再确认。server 重启期间消息在 Redis 中排队，恢复后继续处理，不丢数据。

另有一个后台组件 **③ 规则运行时**（V0.5-A），作为旁路读同一份上行数据，不在入库路径上；V0.5-B 的告警处理器就运行在其中。告警邮件由 server 内的发件箱发送器异步发出，同样不在入库路径上。

设备数据从不直连 server，所以 server 重启或变慢不会堵住 EMQX；新增协议也只需在 transport 侧加适配器。不方便用 MQTT 的设备可以用 HTTP 上报（V1.1-A）：网页入口把这一个路径转给 transport，写入总线后才回复成功；只上报、不能下发。电池供电、经 NB-IoT 联网的设备可以用 CoAP 上报（V1.1-D，缺省关闭），规则与 HTTP 相同，网页入口把 UDP 转给 transport。只会 Modbus 的电表、PLC（V1.1-B）与 OPC UA 服务器（V1.1-C）由装在现场的采集程序读取，它以网关的身份上报，点表与地址在平台上配置。完整接入流程见[设备接入指南](docs/guides/zh/device-integration.md)。

**下行链路（设备指令，V0.4-A1）**：REST 接口校验权限、在线状态与参数后，在事务内写指令记录（PENDING），提交后写 Redis 下行流 `conduit:stream:down`。各 transport 实例以消费组 `conduit-transport-down` 读取（本实例没有已连接的身份时不读），经自己已连接的身份以 QoS 1 发布到 `conduit/{productKey}/{deviceKey}/down/service`，带 MQTT 5 消息过期间隔；发送结果（已发送 / 无订阅者 / 发送前已过期）作为发送报告写回上行流后才确认下行条目，实例宕机后未确认的条目空闲 30 秒由其他实例认领重发（此时无订阅者或已过期只报结果未知，不判「未下发」），设备按指令 `id` 去重。设备回执发到 `up/reply`，与发送报告一起沿上行链路回到流水线更新指令状态（在同批属性写库之后处理；PostgreSQL 故障时等认领重投，不阻塞遥测入库）。下发用独立线程，不拖慢上行。

**设备影子（期望属性，V0.4-A2）**：期望值存 PostgreSQL `device_shadow`（每台设备一行、整份文档一个版本号）。修改期望值后设备在线即下发；离线只保存，流水线处理到上线事件时补发；设备发 `get` 时总是下发；未确认的由重发清扫每 10 秒按退避（30 秒起翻倍、封顶 10 分钟）重发。下发与指令共用下行流，条目种类为 SHADOW，transport 发布到 `down/shadow` 后直接确认、不写发送报告。设备按版本把确认或拒绝发到 `up/shadow`，沿上行链路回到流水线（同样在同批属性写库之后处理）。「已同步」要求设备已确认该版本且最新上报值等于期望值。升级时先升级 transport，再升级 server。

**批量任务（V0.4-A3）**：任务与每台设备的执行记录存 PostgreSQL，server 内的执行器（每个实例一个守护线程）以租约认领任务，按速率逐台调用单设备指令或影子的服务层，不另建消息链路，下发仍走同一下行流。每个任务可设灰度首批（首批结束后暂停待人工继续）与失败率阈值（超过自动暂停）；取消与到期后已下发的设备不撤回，结果继续跟踪到截止时间后 10 分钟。实例宕机后租约在 30 秒内过期，其他实例接手续跑；A1 / A2 写入事务内的租约栅栏保证同一台设备不会被执行两次。需要 `batch.read` / `batch.manage` 权限。升级时全部 server 实例升级完成前不要创建批量任务；创建过批量任务后不得回滚到 V15 之前的 server。

**在线轮换密钥（V0.4-B）**：发起时在设备行写入待生效密钥（只存哈希）与 PENDING 轮换记录，提交后先清身份缓存，再把用「当前密钥哈希」派生的密钥以 AES-256-GCM 加密的新密钥写入同一下行流（条目种类 CREDENTIAL）；transport 发布到 `down/credential` 后直接 ack。设备保存后经 `up/credential` 确认（沿上行链路回到流水线），再用新密钥重连；鉴权回调第一次看到待生效密钥匹配时锁库复核、提升为当前密钥，旧密钥随之失效。未确认（2 分钟）或有效期内未重连的由清扫记为过期。Redis 的身份缓存（`conduit:auth:v2:`）只存密钥的校验值，只拿到 Redis 解不开下发的密文。在线轮换不能用于已泄露的密钥，怀疑泄露请用「重置密钥」。批量导入走 `POST /api/v1/device-imports`（先预览后整批创建）；退役设备拒绝接入、不参与批量任务，删除后 Key 永不复用。升级时先 transport 后 server；全部 server 升级完成并再等约 5 分钟（身份缓存 TTL）后才发起轮换；回滚到 V16 之前须先取消进行中的轮换或执行清理 SQL，且回滚窗口内不要在旧版上操作已退役设备（详见 spec 第 12 节）。

**OTA 固件升级（V0.4-C）**：固件包（≤ 64 MiB，版本号、SHA-256、可选厂商签名）存 PostgreSQL，产品内版本唯一。发起升级时插入升级记录（NOTIFIED）并生成一次性下载令牌（只存哈希），提交后把升级通知写入同一下行流（条目种类 OTA）；transport 发布到 `down/ota` 后直接 ack，不写发送报告。设备经 web 入口（`CONDUIT_OTA_DOWNLOAD_BASE_URL`）以 `GET /api/v1/ota/download/{id}` + `Authorization: Bearer <令牌>` 下载，支持单段 `Range` 续传；令牌在升级结束、取消、被取代或过期时失效（一律 404）。设备按步骤把进度发到 `up/ota`，重启后以 `inform` 上报当前版本，沿上行链路回到流水线：版本等于目标版本即成功，2 分钟内没有响应或有效期内没有结果记为结果未知（之后上报目标版本仍改写为成功，仅限该设备最新一次升级）。平台不比较版本大小、不验签、不撤回已开始的安装。批量升级是批量任务的第四种类型 `UPGRADE_FIRMWARE`，已是目标版本的设备跳过、固件包被删除时任务暂停且不能继续（须取消后用新包重建）。`CONDUIT_OTA_DOWNLOAD_BASE_URL` 未设置时单台与批量升级都返回 503（部署包不兜底）。升级时先 transport 后 server（详见 spec 第 12 节）。

**网关与子设备（V0.4-D）**：产品节点类型分直连设备与网关；管理员把子设备绑定到网关（每台网关最多 200 台，不支持多级网关与自动注册），绑定即授权，子设备不需要连 MQTT。网关按普通设备鉴权，在自己的 `conduit/{网关产品}/{网关设备}/up/sub/*` 上发子设备上下线、批量属性、回执与影子确认；transport 只拆外层结构，把一条报文拆成每台子设备一条、按子设备写入它所属的上行流，整组写成功才回 PUBACK（批次带 `id` 时另回 `down/sub/ack`），拆不开的整条进死信 `INVALID_GATEWAY_BATCH`。server 流水线与规则运行时逐条校验「子设备绑定到这台网关、同租户、网关与租户启用」，不合格进死信 `SUB_DEVICE_NOT_BOUND`（规则运行时跳过），通过后按子设备身份与直连数据同路处理，历史、最新值、规则不区分接入方式。在线状态记录接入来源 `via`（直连或经某网关），下线只撤销同一来源的在线；网关掉线时，server 用 Redis 网关 Key 集合 `conduit:gateway:keys` 筛出网关、按绑定查出子设备，为每台写一条下线到其所属的流（级联离线），普通设备的断开不查数据库。指令与影子对经网关在线的子设备复核租户与绑定后，在下行条目里写明网关的 `down/sub/*` 完整 topic（`fullTopic`），transport 照此发布；经网关在线的子设备不支持在线轮换与 OTA（409 `SUB_DEVICE_VIA_GATEWAY`，批量任务跳过）。升级时先 server 后 transport；Flyway 为 V24 / V25，须在 V0.5-B 之后合入。接入规范见[设备接入指南](docs/guides/zh/device-integration.md)第 10 节，设计见 [spec](docs/superpowers/specs/2026-12-14-conduit-v0.4d-gateway-subdevices-design.md)。

**按设备分区与规则运行时（V0.5-A）**：上行总线按设备分区。设备按 `murmur3(deviceKey) mod 1024` 落到固定的 1024 个槽之一（永不改变），槽再按 `槽 mod S` 落到 S 条上行流 `conduit:stream:up:e{epoch}:{i}`（S 起步 16，取 2 的幂）。布局存在 Redis `conduit:bus:layout`（`epoch`、`streams`，切换中另有上一布局）。transport 同一批按流分组、在一个 pipeline 中写入，每 2 秒刷新一次布局；入库流水线读当前与上一 epoch 的全部流，处理逻辑与 ack 语义不变；全部流的 `MAXLEN` 合计仍为 100 万条。规则运行时在每个 server 进程内（`CONDUIT_RULES_RUNTIME_ENABLED`，缺省开启）：
- 按 PostgreSQL 中的流租约（带栅栏号，时间取数据库 `now()`）把流分给存活的 server，每条流只由一个实例不经消费组顺序读取；
- 按槽保存「设备 × 处理器 × 实例」的状态，每 5 秒或 5 万条带租约栅栏存档到 PostgreSQL；换主后从存档恢复并重放，副作用以确定性键去重；
- 平台管理员在「系统管理 → 规则引擎」把 S 翻倍（`POST /api/v1/platform/bus/layout`）。新布局立即生效；全部存活 transport 切换且满 30 秒后旧流封口，旧流读完后逐槽交接给新流，入库确认完毕并再保留 24 小时后删除。切换期间规则延迟约 30～60 秒，入库不受影响。
- 内置自检处理器按设备去重计数（可在平台页按 deviceKey 查询），用于验收与演示；告警处理器见下文「规则与告警」。

升级时**先升级 server，再升级 transport**（与 V0.4 各版本相反），新旧 transport 可以混跑。步骤与回滚见各部署包的 `UPGRADING.md`，设计见 [spec](docs/superpowers/specs/2026-12-10-conduit-v0.5a-device-partitioning-design.md)。

**规则与告警（V0.5-B）**：规则属于一个产品，可限定到一个项目或站点，三类规则各是规则运行时里的一个处理器（按设备、按规则保存状态，随存档与换主迁移）：
- **阈值持续**：属性满足比较条件并持续 N 分钟开告警、不满足持续 M 分钟恢复；持续时间完全由数据证明，缺测不改变状态（不当作 0 或「没超」）。
- **离线超时**：依据 EMQX 上下线事件，下线后 N 分钟仍未上线开告警、上线恢复；不依据「一段时间没数据」，上报间隔长的设备不会被误判。
- **按日累计**：按站点时区的自然日对属性求和或取设备当日累计值，「超过上限」立即开、当天结束恢复，「低于下限」在次日 0 点 10 分判定；规则生效当天或改规则当天只累计了部分数据，不判低于。

开启与恢复经规则运行时的副作用事务写 PostgreSQL，事务第一条写入是以 `alarm:{规则}:{设备}:{开启|恢复}:{告警时刻}` 为主键的效果键行，换主或重放得到相同的键即跳过，因此每次触发恰好一条告警、一条开启通知（e2e 场景 17 在负载下强杀 server 验证）。定时器只在追上流尾后触发，积压期间离线等定时类告警相应推迟。告警状态为活跃 → 已恢复，确认是独立标记，已恢复且已确认即关闭；规则停用或删除、设备停用 / 退役或移出规则范围时，清理任务（每 60 秒）把活跃告警记为已恢复。邮件由运行时写入发件箱、server 内的发送器认领后经 SMTP（复用邀请邮件配置，演示环境为 Mailpit）发出：失败退避重试最多 8 次，至少一次投递；同一规则同一设备 10 分钟内只发一封，期间的变化汇总成一封合并邮件，最终状态一定送达。收件人在发送时计算：本租户对该设备有 `alarm.read`、填了邮箱且开着「接收告警邮件」的用户，加规则另填的邮箱；邮件中的告警详情链接取 `CONDUIT_PUBLIC_URL`，未配置时不带链接。新权限点 `alarm.read`、`alarm.ack`、`rule.manage`；接口 `/api/v1/alarm-rules`、`/api/v1/alarms`（批量确认一次最多 100 条）。界面：「告警中心」「规则管理」、产品详情「规则」标签、设备详情「告警」标签、「个人设置」告警邮箱。只改 server 与 web，Flyway V22 为表结构、V23 为演示规则（三个演示租户各一条，模拟器让一台变压器温控器周期越限），演示说明见 [`deploy/demo/README.md`](deploy/demo/README.md)，设计与已知限制见 [spec](docs/superpowers/specs/2026-12-11-conduit-v0.5b-rules-alarms-design.md)。

**资产工作台与仪表盘（V0.6-A）**：不改拓扑，只在 server 增加接口、在 PostgreSQL 增加一张 `dashboard` 表。组织树 `GET /api/v1/organization/tree` 一次返回调用者可见的项目 → 站点 → 资产（最多 2000 个节点，超出时界面退回搜索），设备计数只查 PostgreSQL；设备列表、设备统计 `GET /api/v1/device-stats` 与告警列表接受 `projectCode` / `siteCode` / `assetCode` 范围参数；批量调整归属 `POST /api/v1/devices/assignment/batch` 一次 1～200 台、全有或全无；多设备最新值 `POST /api/v1/telemetry/latest/batch` 先按权限查 PostgreSQL、再一次 pipeline 读 Redis，查不到或无权的设备一律列入 `missing`。仪表盘布局存 jsonb，保存时只校验结构（每租户 50 个、每个 30 个组件、256 KiB），引用的设备与属性在取数时按查看者权限处理——看得到看板不等于看得到数据。新权限点 `dashboard.read` / `dashboard.manage`。server 与 web 一起升级，Flyway V26 为表结构、V27 为演示看板（4 个演示租户各一个「运行总览」，西北新能源另有「光伏电站大屏」），演示说明见 [`deploy/demo/README.md`](deploy/demo/README.md)，设计见 [spec](docs/superpowers/specs/2026-12-15-conduit-v0.6a-assets-dashboards-design.md)。

**告警工作台与 CSV 导出（V0.6-B）**：不改拓扑，只在 server 增加接口、在 PostgreSQL 的告警表与发件箱上加列（Flyway V28）。告警可指派（`POST /api/v1/alarms/assign`，被指派人须对设备有 `alarm.read`）、评论（`POST /api/v1/alarms/{id}/comments`，每条最多 500 条）、手工关闭（`POST /api/v1/alarms/close`，备注必填，不发通知、不改规则处理器状态：条件仍满足时要先恢复正常才会再开）与重新打开（`POST /api/v1/alarms/reopen`，回到待确认）；指派邮件经现有发件箱、不参与合并、只发给被指派人，发送时复核收件人。告警列表新增 `assignee=me|none|<用户名>` 筛选，菜单徽标来自 `GET /api/v1/alarms/mine/count`。导出 `GET /api/v1/device-exports`、`GET /api/v1/alarms/export`、`GET /api/v1/telemetry/history/export` 同步流式写 CSV（UTF-8 带 BOM，公式注入前缀，纯数字不加），先计数、超过上限（设备 / 告警 5 万行、历史 20 万行）整次 400，不截断；每个 server 同时最多 4 个导出。不新增权限点：处理操作要求 `alarm.ack`，导出与对应列表 / 查询同权限。server 与 web 一起升级，全部 server 升级完成前不要指派告警，见两个部署包的 `UPGRADING.md`；演示说明见 [`deploy/demo/README.md`](deploy/demo/README.md)，设计见 [spec](docs/superpowers/specs/2026-12-16-conduit-v0.6b-alarm-workbench-export-design.md)。

**报表计划（V0.6-C）**：不改拓扑，server 内多一个守护线程（入队、生成、发送、清理），PostgreSQL 多三张表（Flyway V29），SMTP 多一类带附件的邮件。计划 `/api/v1/report-schedules` 的范围同仪表盘（全租户 / 项目 / 站点），频率为每天 / 每周某天 / 每月 1 日的某个时刻（按计划时区）；到期即入队，同一周期由唯一索引保证只生成一次，停机期间错过的周期只补最近一个。告警汇总与设备状态复用 V0.6-B 导出的列，遥测按计划时区的本地小时 / 本地日聚合（空桶为空单元格，不补零）。报表以负责人（创建、最后修改或启用者）的权限生成，负责人失权时计划自动停用；收件人在发送时按数据权限过滤，另填邮箱不经权限判断。内容 gzip 存 PostgreSQL，未压缩上限 20 MiB、超过 10 MiB 不随信附送；没有 SMTP 时只生成不发送，文件可下载 `GET /api/v1/report-runs/{id}/file`。新权限点 `report.read` / `report.manage`。server 与 web 一起升级，见两个部署包的 `UPGRADING.md`；演示说明见 [`deploy/demo/README.md`](deploy/demo/README.md)「报表计划演示」，设计见 [spec](docs/superpowers/specs/2026-12-16-conduit-v0.6c-report-schedules-design.md)。

**开放 API（V0.7-A）**：不改拓扑，外部系统经 web 入口（公网须配 TLS）以 `Authorization: Bearer cdk_<keyId>_<secret>` 调用 server 的 REST 接口。server 的 `ApiKeyAuthFilter` 排在 `JwtAuthFilter` 之前，每次请求按 keyId 回源 PostgreSQL 校验（只存 secret 的 SHA-256），认证为密钥所属用户后照常经过改密码闸门、权限网关与 SQL 范围过滤：密钥的权限 = 用户当前权限 ∩ 访问级别（只读 / 同用户权限）∩ 开放清单（`OpenApiCatalog`，身份、权限、密钥、平台接口不开放）。限流按密钥与按租户各一个自然秒计数（Redis，多实例共享，超出 429）；每次调用异步批量写调用审计（PostgreSQL `api_call_log`，保留 30 天）。OpenAPI 文档 `GET /api/v1/openapi.json` 由 springdoc 生成、按同一份清单过滤。新权限点 `apikey.manage`（本租户全部密钥）；PostgreSQL 多两张表（Flyway V31）。server 与 web 一起升级，见两个部署包的 `UPGRADING.md`；演示见 [`deploy/demo/README.md`](deploy/demo/README.md)「开放 API 演示」，设计见 [spec](docs/superpowers/specs/2026-12-23-conduit-v0.7a-open-api-design.md)。

**平台密钥（V0.7-A 补充）**：不改拓扑。平台管理员创建 `cdp_<keyId>_<secret>` 密钥（最长 90 天），供运维脚本调用平台接口。同一个 `ApiKeyAuthFilter` 按前缀分派：范围按 `PlatformApiCatalog` 逐个「方法 + 路径」登记（总览、租户列表 / 新建 / 改名、规则运行时、总线扩容、数据重放），停用 / 启用 / 删除 / 进入租户、重置管理员密码、租户用户名单都不开放；身份为创建人、不绑定租户，两类密钥互不通用。存 `platform_api_key` / `platform_api_call_log`（Flyway V33），文档 `GET /api/v1/openapi.json/platform` 只给平台管理员与平台密钥。说明见 [`docs/guides/zh/platform-api.md`](docs/guides/zh/platform-api.md)，设计见 [spec](docs/superpowers/specs/2026-12-24-conduit-v0.7a-platform-api-keys-design.md)。

**数据推送（V0.7-B 第一批：事件推送）**：租户管理员在「开放集成 → 数据推送」配置外部地址，告警变化与设备上下线发生时 server 主动 `POST` 带签名的 JSON。告警时间线每插入一行，数据库触发器在同一事务里为匹配的推送各写一条待发记录（告警回滚就没有记录，提交了就一定会发）；设备上下线由规则运行时里的处理器写入，不占用入库流水线。每台 server 的发送器以 `skip locked` 认领，每个推送用自己的任务并发发送，慢的地址只占住自己；失败重试到事件后 72 小时，连续失败 10 次后只间隔试探，恢复后补发积压；同一条告警的事件按先后送达，至少一次、按 `id` 去重。出站地址在建立连接时检查解析出的 IP（防 DNS 重绑定），默认只允许公网 `https`，内网须由 `CONDUIT_PUSH_ALLOWED_NETWORKS` 放行，本机与链路本地地址永远禁止。接收方说明见 [`docs/guides/zh/open-api.md`](docs/guides/zh/open-api.md) 第 11 节，设计见 [spec](docs/superpowers/specs/2026-12-24-conduit-v0.7b-webhooks-design.md)。

**数据转发（V0.7-B 第二批）**：同一页的「数据转发」把设备上报的数据持续送到租户自己的 HTTP 地址、Kafka 或 MQTT 服务器，可按产品、测点、项目 / 站点筛选。规则运行时处理每条上报时顺带挑出要转发的，与它每 5 秒一次的存档在同一事务里写成待发批次（`data_forward_batch`，压缩存储），因此换主、重启都不漏写也不重写，且不在入库链路上；送达延迟约 5～10 秒，关掉规则运行时的部署没有数据转发。发送器与事件推送分开线程与名额，重试规则相同（最长 72 小时），每个转发的积压另有空间上限 `CONDUIT_FORWARD_MAX_BACKLOG`（缺省 1 GB），超出时丢弃最早的。三种方式共用同一套出站地址检查，Kafka 服务器告知的其他地址在连接前同样检查。至少一次、不保证先后，接收方按 `deviceKey` + `ts` 去重。接收方说明见 [`docs/guides/zh/open-api.md`](docs/guides/zh/open-api.md) 第 12 节，设计见 [spec](docs/superpowers/specs/2026-12-25-conduit-v0.7b-data-forwarding-design.md)。

**历史数据小时汇总**：每天零点半起，server 把前一天每台设备每小时的合计、最大、最小、最后值算好写回 InfluxDB，7 天、30 天的曲线和周报月报直接读它，不用逐个打开几千个小文件。补传的旧数据会让那台设备的那一天自动重算，算好之前照常查原始数据。

**自动备份与恢复（V0.8-A）**：每种部署多一个备份容器，不改业务进程。PostgreSQL 每小时整库导出，InfluxDB 每天复制数据文件（没变的共用硬链接）；一条命令恢复，原来的数据改名留着。用法见 [`deploy/backup/README.md`](deploy/backup/README.md)。

**运维告警（V0.8-B）**：平台自己出问题时（机器失联、服务停了、数据积压、规则没在处理、备份失败、磁盘快满等 18 种）发邮件给运维人员，恢复后再发一封。Prometheus 判断规则，Alertmanager 合并、去重和发信，四种部署都缺省启动；收件人在 `.env` 的 `OPS_ALERT_EMAILS` 填。手册见 [`deploy/monitoring/README.md`](deploy/monitoring/README.md)。

**配置迁移（V0.7-C）**：不改拓扑、不加表。租户管理员在「系统管理 → 配置迁移」把组织结构、产品与物模型、告警规则、仪表盘、报表计划与自定义角色导出成一个 JSON 文件，再导入另一个租户或另一套环境。预览与导入是同一段代码：在一个事务里真做一遍，预览最后撤销；单项失败只退回这一项。只新建和更新、从不删除；不含设备、用户、密钥与邮箱，新规则缺省停用。

### transport 身份池多活、共享订阅与内存持久会话

- EMQX 使用**内存**持久会话（磁盘持久会话 `durable_sessions` 已关闭：压测证明它在积压下会静默楔死，恢复只能丢弃会话与积压，见 `docs/test-reports/2026-10-28-emqx-durable-session-wedge.md`）。
- **身份池多活**：所有 transport 实例同时工作，共享 K 个 MQTT 身份（默认 16，`TRANSPORT_POOL_SIZE`；clientId 为 `conduit-transport`、`conduit-transport-1` … `conduit-transport-{K-1}`）。每个身份是一条 `cleanStart=false`、会话保留 86400 秒的连接，以**共享订阅** `$share/conduit-transport/conduit/+/+/up/#` 分摊 EMQX 的投递（订阅选项 `retainHandling=DO_NOT_SEND`，重连时不重放保留消息），分发策略 `round_robin`（下游不依赖顺序）。原因：EMQX 每条连接由一个单核封顶的 Erlang 进程负责，单连接时全平台上行挤过同一个进程，约 9,000 条/秒即顶满。
- 身份分配：实例经 Redis 租约 `conduit:transport:id:{i}`（值为实例 id，15 秒过期、每 5 秒续期）持有身份，在 `conduit:transport:members` 中心跳；每 2 秒按存活实例的字典序位置计算配额（合计恰为 K，各实例相差不超过 1），不足则抢占、超出且成员连续 10 秒不变则每次让出一个。续期失败立即断开该身份；实例宕机后其身份约 15～17 秒后由其他实例接管同一会话，期间消息排在 EMQX 会话队列，重连后补发。K 存在 Redis `conduit:transport:pool-size`，在线调大用 `redis-cli SET`，只增不减；`TRANSPORT_POOL_SIZE=1` 退回单连接普通订阅。新旧版本不能混跑，升级时先停全部旧实例。详见 [spec](docs/superpowers/specs/2026-11-17-conduit-transport-multi-active-design.md) 与 `deploy/split/README.md`。
- 内部监听器：transport 连 EMQX 只供它使用的 `tcp:internal`（1884，zone `transport`：信箱 20 万、单连接会话队列 6 万，16 个身份合计约 96 万条缓冲，堆上限不变；server 拒绝设备连它）。持有身份 0 的实例订阅上下线事件，并在从单连接升级时退订旧的非共享订阅。
- 微批与监控：每个实例把本实例全部连接的消息合成微批一次写入 Redis 总线，写入成功后各连接再回 PUBACK（`conduit.transport.mqtt.batch-size` 不得大于 EMQX `mqtt.max_inflight`，且窗口应为批的若干倍，默认 64 / 512）。各实例经 EMQX REST API（只读 API key，`.env` 必填 `CONDUIT_EMQX_API_KEY` / `CONDUIT_EMQX_API_SECRET`）只轮询自己持有的会话，仅「投递停滞」使健康检查为 DOWN。本地开发需在 `application-local.yml` 设 `conduit.transport.monitor.enabled: false`。
- 健康检查：transport（端口 8081）的 `GET /actuator/health` 在 `components.allocation.details` 中显示 `instanceId`、`held`（持有身份数）、`members`（存活实例数）、`poolSize`（K）与 `connected`；持有的身份全部已连接且订阅获批时为 UP，未持有身份的实例也是 UP。
- 独立部署包与拆分部署包起两个同时工作的 transport，都配置 `stop_grace_period: 20s`，以便正常停止时释放身份租约；开发时 IDE 中一个 transport 持有全部身份。
- 已解决的旧版问题（磁盘持久会话时期）：EMQX 5.8.6/5.8.9 在正常停止交接时会出现持久会话补发错位并丢少量消息；升级到当前项目版本 5.10.5 后，专项实验 9 次均未复现。磁盘持久会话关闭后，5.8.9 上也不再出现（2026-12-25，9 轮共 90 万条零丢失，见 [测试报告](docs/test-reports/2026-12-25-emqx-589-handover.md)）。该结论只覆盖 transport 正常交接，Broker 自身被强杀或客户机断电的持久性风险仍见「已知限制」。

## 代码结构

仓库根目录即 Maven 父工程 `dev.conduit:conduit-iot`（展示名 `Conduit IoT`），Java 模块与前端 `conduit-ui` 平铺在顶层。Java 模块之间的依赖关系：

![Conduit Java 模块依赖：transport 和 server 依赖 common，e2e 测试依赖 simulator 与 common](docs/images/module-dependencies.svg)

`transport` 和 `server` 之间没有代码依赖，只通过 `common` 里定义的消息格式和 Redis Streams 通信。

```
conduit/
├── pom.xml                          Maven 父工程（JDK 21，Spring Boot 3.5），聚合下列 conduit-* Java 模块
├── conduit-common/                  dev.conduit.common
│   ├── message/                     RawMessage：协议无关的统一消息，及其与 Stream 字段的编解码
│   ├── bus/                         MessageBus 接口和 Redis Streams 实现（按设备分流写入、多流读取、消费组、认领、死信）；槽哈希 BusSlots、总线布局与持有者
│   ├── lease/  redis/  device/      租约配额计算（transport 身份池与规则运行时共用）；Lua 脚本加载；设备 Key 规则 DeviceKeyRules（server 与 transport 共用）
│   └── command/                     下行流 DownlinkBus 与 Redis 实现（指令 / 影子 / 凭据 / OTA 四种条目，可带完整 topic fullTopic）、发送报告消息
├── conduit-transport/               dev.conduit.transport（端口 8081）
│   ├── adapter/                     ProtocolAdapter 接口；新增协议就是新增一个实现
│   ├── allocation/                  身份池多活：Redis 租约分配身份、按配额抢占与让出、健康检查 allocation
│   ├── monitor/                     经 EMQX REST API 监控本实例持有的会话与 EMQX 主机内存
│   ├── downlink/                    消费下行流，经已连接的身份以 QoS 1 发布设备指令（写回发送报告）、影子文档、加密的新密钥与升级通知；条目带 fullTopic 时照它发布（经网关）
│   └── mqtt/                        MQTT 适配器：固定 clientId 的持久会话 + 共享订阅、实例内合批写总线成功后才确认、topic 解析、网关批量报文拆分
├── conduit-server/                  dev.conduit.server（端口 8080），按业务领域分包
│   ├── auth/                        登录、JWT、权限矩阵、强制改密码、个人接口、代入留痕
│   ├── authorization/               权限目录、预置角色、作用域绑定与 SQL 数据范围过滤
│   ├── tenant/                      租户上下文与租户隔离、租户编码规则
│   ├── user/                        租户用户管理（/api/v1/users）
│   ├── platform/                    平台管理员接口：平台概况、租户管理、进入租户
│   ├── organization/                客户、项目、站点、资产与设备组织归属
│   ├── product/  device/            产品、设备的增删改查和接口；device/imports 为 CSV 批量导入；退役与 Key 保留表；device/gateway 为网关绑定、级联离线与下行路由
│   ├── credential/                  在线轮换密钥：发起 / 取消 / 查询接口、加密下发、确认处理、鉴权提升协作、过期清扫
│   ├── mqttauth/                    EMQX 鉴权回调
│   ├── pipeline/                    数据流水线：消费总线（全部上行流）、按物模型逐测点校验、重试、死信
│   ├── bus/                         总线布局服务：初始化、封口、删除旧流、入库积压仪表
│   ├── rules/runtime/               规则运行时：流租约分配、逐流读取与按槽状态、存档与交接、内置自检处理器、平台接口（/api/v1/platform/rules-runtime）
│   ├── alarm/                       规则与告警：规则接口与规则缓存、告警查询与确认、清理任务；processor/ 三个告警处理器，notify/ 邮件发件箱发送、合并与收件人
│   ├── report/                      报表计划：计划接口、周期计算与定时入队、按负责人权限生成三类 CSV 报表、附件邮件发送与重试、运行文件下载、保留期清理
│   ├── apikey/                      开放 API：API 密钥创建 / 吊销 / 列表接口、密钥认证过滤器与开放清单、Redis 限流、调用审计异步写入与保留清理、OpenAPI 文档过滤；平台密钥（登记表、认证、管理接口）
│   ├── replay/                      遥测重放任务（PostgreSQL 存任务，按流推进断点）
│   │   └── codec/                   可插拔解码器（标准 JSON、扁平 JSON）
│   ├── thingmodel/                  物模型：属性增删改查、导入导出、按产品缓存；服务定义增删改查
│   ├── command/                     设备指令：下发接口、参数校验、状态改写、回执解析、超时清扫
│   ├── shadow/                      设备影子：期望值接口、同步状态、下发与上线补发、确认 / 请求处理、退避重发清扫
│   ├── batch/                       批量任务：圈选与创建 / 控制接口、租约认领的执行器、结果跟踪、租约栅栏、保留期清理
│   ├── ota/                         OTA 固件升级：固件包上传 / 删除、单台升级发起 / 取消 / 查询、令牌下载（Range）、进度与版本上报处理、超时清扫
│   ├── telemetry/                   InfluxDB 写入与历史查询（原始 / 自动聚合）、最新值存储与查询
│   ├── presence/                    设备上下线状态
│   ├── overview/                    首页总览接口：按租户统计设备、在线与最近 1 小时死信
│   ├── security/  bootstrap/        密钥生成与哈希；启动时创建默认租户、租户管理员与平台管理员
│   └── config/  web/                框架配置；统一错误响应、分页
├── conduit-collector/               现场的采集程序：用 Modbus、OPC UA 读取电表、PLC、SCADA，以网关身份上报（安装包见 deploy/collector/）
├── conduit-simulator/               dev.conduit.simulator：演示产品 + 各租户的物模型产品，按周期上报，响应平台指令、设备影子、在线轮换密钥与 OTA 升级（真实下载、校验、断点续传、新版本重连），演示间歇在线与周期越限（告警演示）；演示网关批量代报名下电表
├── conduit-e2e/                     端到端测试（-Pe2e 时才参与构建）：临时环境中 2 个 server、3 个 transport 的 18 个场景（故障、扩缩容、调大 K、指令往返、在线轮换、OTA 升级、网关批量上报、规则运行时换主 / 扩容 / 升级、告警跨换主恰好一次）
├── conduit-ui/                      Vue 3 + TypeScript + Element Plus（独立 npm 工程）
│   └── src/  api/  stores/  router/  layouts/  views/  components/  composables/  utils/  styles/
├── deploy/
│   ├── dev/                         开发环境包（deploy/dev）：compose、.env.example、EMQX 鉴权与 ACL 配置
│   ├── standalone/                  独立部署包：extends 基础服务 + 应用服务，Dockerfile（预编译产物 / 源码两种来源）
│   ├── split/                       拆分部署包：EMQX 主机与应用主机
│   ├── helm/                        Kubernetes 部署包（Helm）
│   ├── distributed/                 三节点分布式部署包：VIP、EMQX 集群、Patroni、Redis 哨兵，check.py 状态脚本
│   ├── backup/                      各部署共用的自动备份与恢复脚本
│   ├── monitoring/                  各部署共用的运维告警规则与处理手册
│   ├── demo/                        演示数据初始化脚本（经 API 创建账号、会话等）
│   └── package.sh                   开发机打独立部署包 target/conduit-standalone-<短提交>.tar.gz
├── .dockerignore                    独立部署包镜像的构建上下文（仓库根目录）排除规则
├── docs/                            文档，目录说明见 docs/README.md
└── .run/                            IntelliJ IDEA 共享运行配置
```

## 部署形态

| 形态 | 机器 | 组成 | 适用 | 状态 |
|---|---|---|---|---|
| 独立部署（`deploy/standalone`） | 1 台 | 全部组件同机 | 演示、小规模私有部署 | 已实现 |
| 拆分部署（`deploy/split`，见其 README） | 2 台 | EMQX 一台，其余一台 | 单套环境需要更多设备连接 | 已实现 |
| 分布式部署（`deploy/distributed`，见其 README） | 3 台 | 每台同一份编排：VIP 入口（keepalived + HAProxy）、EMQX 集群、transport、server、web、Patroni PostgreSQL、Redis 哨兵；InfluxDB 只在节点 1 | 高可用与水平扩展（V0.8 第一步，Compose 版） | 已实现，2026-12-25 故障演练通过 |
| Kubernetes 部署（`deploy/helm`，见其 README） | ≥ 1 台 | 一条 `helm install`：web / server / transport 多副本，EMQX、PostgreSQL、Redis、InfluxDB 各一份，可换成外部服务 | 已有 Kubernetes 集群，或需要方便地扩容与不中断升级 | 已实现，2026-12-25 两节点 k3s 演练通过；放数据的机器坏了要等它恢复；未测容量 |

三种使用同一代码、镜像与会话上限；前两种都只有一个 EMQX 节点，容量与限制见 `CLAUDE.md`「部署形态」与「容量结论」。

![Conduit 分布式部署：三台主机经 VIP 接入，EMQX 集群、Patroni 同步复制与 Redis 哨兵，InfluxDB 为节点 1 单点](docs/images/distributed-deployment.svg)

![Conduit 的 Kubernetes 部署：应用多副本分散在各机器，数据服务各一份](docs/images/kubernetes-deployment.svg)

分布式部署：三台主机运行同一份编排，任一台失效时除 InfluxDB（只在节点 1，2026-12-03 所有者决定不做高可用）外无需人工操作；同时失效两台不保证可用。应用侧为多实例补了三项：数据重放任务存 PostgreSQL、任意实例可提交查询取消，平台吞吐改为全集群口径，多个 server 同时首次启动不再因唯一约束失败；另有两个缺省不启用的选项：总线复制确认 `conduit.bus.replica-acks`（至少一个 Redis 从库确认后 transport 才回 PUBACK）与 Redis 死连接检测 `conduit.redis.dead-peer-timeout`。2026-12-25 已完成三机故障演练（[报告](docs/test-reports/2026-12-25-distributed-drill.md)），**1 节点对 3 节点的吞吐对比尚未执行**；EMQX 用开源的 5.8.9（5.9 起没有商业许可不能组集群），其他部署包仍为 5.10.5。步骤与通过标准见 `deploy/distributed/README.md`，版本升级见 `deploy/distributed/UPGRADING.md`，设计见 [spec](docs/superpowers/specs/2026-12-03-conduit-distributed-deployment-design.md)，测试记录见 [测试报告](docs/test-reports/2026-12-03-distributed-deployment.md)。

## 部署：开发环境包与独立部署包

`deploy/` 下各部署包的索引见 [`deploy/README.md`](deploy/README.md)。本节只讲开发环境包与独立部署包：两者项目名都是 `conduit`，数据卷相同（`conduit_pg-data` 等），同一台宿主机上二选一，切换时数据沿用。从一个包切换到另一个包时，先在旧包目录执行 `docker compose down`（不加 `-v`），并在新包的 `.env` 中沿用相同的共用口令与密钥（`POSTGRES_PASSWORD`、`INFLUX_TOKEN`、`INFLUX_EXPLORER_SESSION_KEY`、`CONDUIT_INTERNAL_TOKEN`、`EMQX_DASHBOARD_PASSWORD`）。


| 目录 | 内容 | 用途 |
|---|---|---|
| `deploy/dev` | PostgreSQL、Redis、InfluxDB 3、InfluxDB 3 Explorer、EMQX | 日常开发：应用在 IDE 中运行，见下方「开发」 |
| `deploy/standalone` | 基础服务（`extends` 引用 `deploy/dev`）+ conduit-server、两个同时工作的 transport（`conduit-transport`、`conduit-transport-2`）、conduit-web、演示模拟器 | 完整演示部署 |

> **安全提示**
>
> - `.env` 中所有 `change-me-*` 值，以及两个登录账号（`admin`、`sysadmin`）的演示缺省口令 `123456`，必须在宿主机可被他人访问之前替换掉，例如用 `openssl rand -hex 32` 生成。
> - 端口按 `.env` 的 `BIND_ADDR` 绑定：开发环境包默认 `0.0.0.0`（开发机要连接这些端口），独立部署包默认 `127.0.0.1`。对外开放时确保网络可信。
> - API 端口同时暴露 `/internal/mqtt/auth`（EMQX 鉴权回调，受内部 token 保护）和健康检查端点。
> - `EMQX_DASHBOARD_PASSWORD` 仅在首次启动（`emqx-data` 卷为空）时生效；之后修改请在控制台中操作，或 `down -v` 清卷重来。

### 开发环境包

把 `deploy/dev` 复制或 clone 到 Linux 宿主机，在该目录中：

```bash
cp .env.example .env    # 替换口令，CONDUIT_AUTH_URL 改为 http://<dev-host>:8080
docker compose up -d
```

`CONDUIT_AUTH_URL` 必填，是 EMQX 鉴权回调的地址，即开发机上 IDE 中运行的 conduit-server（`<dev-host>` 为宿主机访问开发机的地址）；修改后执行 `docker compose up -d --force-recreate emqx`。EMQX 默认使用官方镜像 `emqx/emqx:5.10.5`，`emqx/base.hocon.tpl` 与 `emqx/acl.conf` 以只读方式挂载，启动时渲染回调地址与内部 token；EMQX 不依赖 conduit-server，server 未就绪时自行重试。详见 `deploy/dev/README.md`。

从旧的 `deploy/docker-compose.yml` 迁移，步骤见 [`deploy/dev/README.md`](deploy/dev/README.md#从旧的开发基础设施迁移)。

EMQX 已关闭磁盘持久会话、改用内存持久会话（见「transport 身份池多活、共享订阅与内存持久会话」）；compose 环境变量仍设 `EMQX_CLUSTER__DISCOVERY_STRATEGY=singleton` 并固定节点名 `EMQX_NODE__NAME=emqx@127.0.0.1`。**升级必读：`.env` 新增必填变量 `CONDUIT_EMQX_API_KEY` / `CONDUIT_EMQX_API_SECRET`，缺失则 compose 无法启动。**已有部署升级注意：EMQX 以前按容器 IP 命名节点，改为固定节点名后，旧节点名下的运行时数据不再使用，例如在控制台里改过的密码会恢复为 `.env` 中的 `EMQX_DASHBOARD_PASSWORD`，首次重建后 EMQX 也以全新的数据目录启动。

> **EMQX 配置是 bind mount**：`emqx/base.hocon.tpl` 与 `emqx/acl.conf` 以挂载方式读取，所以 `deploy/dev`（或 `deploy/standalone`）目录必须放在运行 Docker 的那台 Linux 机器上。不再支持在另一台机器上通过远程 `DOCKER_HOST` 执行 compose。

**修改 InfluxDB token**：`INFLUX_TOKEN` 在 InfluxDB 首次启动时写入库中，之后改 `.env` 不生效。要更换时先停止整套服务，执行 `docker volume rm conduit_influx3-data`（会丢失全部时序数据），再重新 `docker compose up -d`。

### 独立部署包

应用镜像的产物有两种来源，由 `deploy/standalone/.env` 的 `BUILD_FROM` 选择：

- `prebuilt`（默认，宿主机无外网时用）：在开发机上执行 `deploy/package.sh`（需 JDK 21 上的 Maven 与 Node.js 22）。脚本从当前提交的干净检出编译 jar 与前端（未提交的修改与 `application-local.yml` 等本地配置不会进入包），生成 `target/conduit-standalone-<短提交>.tar.gz`，内含 `deploy/`（含产物、不含 `.env`）、根 `.dockerignore` 与 `conduit-ui/nginx.conf.template`。复制到宿主机后：

  ```bash
  mkdir -p conduit && tar -xzf conduit-standalone-<短提交>.tar.gz -C conduit
  cd conduit/deploy/standalone
  cp .env.example .env    # 替换口令
  docker compose up -d --build
  ```

  宿主机上需已有 `eclipse-temurin:21.0.6_7-jre`、`nginx:1.27.4-alpine` 与基础服务的镜像。
- `source`（宿主机能联网时用）：clone 仓库，`cd deploy/standalone`，`cp .env.example .env` 并设 `BUILD_FROM=source`，再 `docker compose up -d --build`；镜像内用 `maven:3.9.9-eclipse-temurin-21` 与 `node:22.14.0-alpine` 编译。

两个 Dockerfile（`deploy/standalone/docker/java.Dockerfile`、`web.Dockerfile`）的构建上下文都是仓库（或包）根目录，用全局 `ARG BUILD_FROM` 与 `FROM ${BUILD_FROM} AS app` 选择 `prebuilt` 或 `source` 阶段，BuildKit 只构建选中的阶段。EMQX 的鉴权回调在独立部署包中固定为 `http://conduit-server:8080`。模拟器默认启动。详见 `deploy/standalone/README.md`。

独立部署包启动后，浏览器打开 `http://<docker-host>:8090`（Docker 在本机时为 `localhost`），用 `.env` 中的 `CONDUIT_ADMIN_USERNAME` / `CONDUIT_ADMIN_PASSWORD` 登录（默认租户的租户管理员）；管理租户用 `CONDUIT_PLATFORM_ADMIN_USERNAME` / `CONDUIT_PLATFORM_ADMIN_PASSWORD` 登录（平台管理员，见「账号与角色」）。Flyway V4 会在全新数据库预置 4 个演示租户、8 个产品、174 台设备与 36 个物模型属性；默认租户包含 100 台「三相电表（演示）」和 10 台环境传感器，其他租户覆盖电力、水务和光伏场景。模拟器仍会保证默认演示电表达到 `SIM_DEVICE_COUNT`（默认 100），补齐演示电表物模型，并重置所模拟设备的密钥后每 10 秒上报。消息收到平台业务回执后才出队，超时原样重发，待确认队列满后暂停产生新数据。

已有部署升级注意：演示产品的默认名称已从「Demo Meter」改为「三相电表（演示）」，升级前请先在界面上把旧产品改名为「三相电表（演示）」，否则模拟器会新建一个产品、旧产品及其设备会遗留下来；改名后模拟器会复用该产品，并把其下设备原地改成新名称。

### 性能看板（可选）

指标收集（Prometheus、node-exporter、redis-exporter）随[运维告警](deploy/monitoring/README.md)缺省启动；看板 Grafana 放在 compose profile `metrics` 下，**默认不启动**：

```bash
docker compose --profile metrics up -d      # 启用
docker compose --profile metrics stop grafana   # 停用（含 cadvisor 时再加 cadvisor）
```

> 每容器的 CPU 与内存曲线由 cadvisor 提供，它单独放在 `metrics-cadvisor` profile 下：
> 其镜像托管在 `gcr.io`，部分网络环境不可达（压测机实测 connection refused），
> 而同一 profile 内任一镜像拉不下来会让整组都起不来。能访问时用
> `docker compose --profile metrics --profile metrics-cadvisor up -d` 一并启动。

在 `.env` 中先设置 `GRAFANA_ADMIN_PASSWORD`（留空时 Grafana 容器会拒绝启动；变量见 `.env.example` 的「看板」一组）。访问 `http://<host>:3000`（`GRAFANA_PORT`），预置面板「Conduit 性能瓶颈观测」按数据流逐跳排布：总览（入库 TPS、接入 QPS、丢弃、延迟、积压、VM 与 Redis CPU 等）→ 各跳速率对比 → EMQX → transport（按连接）→ Redis 总线 → 流水线（每批各阶段耗时）→ InfluxDB → 资源 → JVM（默认折叠），每个面板附「看什么、什么算坏」的说明；InfluxDB 的指标经其 `/metrics` 抓取（该端点以 `--disable-authz ...,metrics` 免鉴权，不把管理员 token 分发给 Prometheus），其中工作线程忙碌时间之和即 InfluxDB 自身占用的核数；Prometheus 没有登录页，默认只绑本机 `127.0.0.1:9090`（`PROMETHEUS_BIND_ADDR`），看面板走 Grafana。五个容器（Prometheus、Alertmanager、node-exporter、redis-exporter，加看板 Grafana）合计内存上限约 960m（512m+64m+64m+64m+256m）；cadvisor（192m）另需 `metrics-cadvisor` profile 与一个镜像；Prometheus 数据保留 7 天且限 2 GB。

conduit-server 的指标经专用端点 `/internal/metrics` 抓取：它与 EMQX 鉴权回调同样放在 `/internal/**` 下，由控制器自行校验 `CONDUIT_INTERNAL_TOKEN`（请求头 `X-Conduit-Internal-Token`）；`/actuator/**` 的权限不变（`/actuator/prometheus` 仍仅平台管理员可访问）。开发环境包里应用跑在 IDE 中，应用目标显示 DOWN 属正常。宿主机无外网时需预先导入 Prometheus、Alertmanager、node-exporter、redis-exporter 的镜像，用看板再加 Grafana（启用 cadvisor 时再加 1 个）。

### 模拟器：演示产品与各租户的产品

模拟器始终维护默认租户的演示电表产品（见上）。配置平台管理员密码后，它在启动时用平台管理员登录，列出启用中的租户（按 `SIM_TENANTS` 过滤），逐个进入租户，取物模型非空的产品及其启用设备（每产品最多 `SIM_MAX_DEVICES_PER_PRODUCT` 台），重置这些设备的密钥后连接，并按产品解码器（`standard-json` / `flat-json`）上报；任一租户或产品失败只记 WARN，不影响其他。独立部署默认把 `CONDUIT_PLATFORM_ADMIN_PASSWORD` 传给模拟器，因此 Flyway 预置的全部演示产品会自动产生数据；本地 IDE 模式仍需在不入库的 `simulator-local.properties` 中配置 `SIM_PLATFORM_PASSWORD`。退出租户失败时模拟器用平台管理员重新登录，重新登录也失败则发现到此为止，保留已发现的部分；某台设备重置密钥失败只跳过该设备。

| 变量 | 默认 | 说明 |
|---|---|---|
| `SIM_PLATFORM_USERNAME` | `sysadmin` | 平台管理员账号 |
| `SIM_PLATFORM_PASSWORD` | 独立部署复用平台管理员密码；本地为空 | 平台管理员密码；为空时只模拟默认演示电表 |
| `SIM_TENANTS` | `*` | 逗号分隔的租户编码，`*` 表示全部启用中的租户 |
| `SIM_MAX_DEVICES_PER_PRODUCT` | `100` | 每个产品最多模拟的设备数 |
| `SIM_EXCLUDE_PRODUCTS` | `压测产品` | 不模拟的产品名称或 productKey，逗号分隔；被排除的产品不读物模型、不重置设备密钥（模拟器与压测脚本共用设备会互相作废对方的密钥）；配成空表示不排除 |
| `SIM_ACK_TIMEOUT_MS` | `30000` | 等待平台业务回执的毫秒数，超时原样重发 |
| `SIM_MAX_PENDING` | `1000` | 每台设备的内存待确认上限，达到后暂停产生新数据 |

取值按物模型逐测点生成，满足上下限与小数位：
- 电压在 220 V 附近，三相略有差别；电流与用电功率按日用电曲线。
- 产品含 eday / etotal / 发电 / 光伏 / pv / solar 测点或辐照度测点时视为光伏模型：其中单位为 kW / W 的功率测点（如「交流功率」）按日照曲线，夜间为 0，并累加成日发电量；用电类模型的功率按用电曲线。同一产品有多个功率测点时取最大的一个，不求和。
- 光伏功率与辐照度在 6～18 点按正弦日照，叠加云层扰动，夜间为 0。
- 电能、用水等累计量单调递增，增量与功率或流量相符；日发电量每天零点归零。
- 环境温度昼夜变化，绕组等设备温度随负载升高；流量有早晚用水高峰。
- 水压、pH、浊度、余氯、湿度、PM2.5、CO₂、风速在合理范围内缓慢漂移。
- 枚举多数时间取正常值（标签含 运行/发电/开启/正常，否则第一个值），同一小时内不变；布尔多数为否。
- 其他数值在上下限内随机游走；文本跳过。

日曲线按模拟器所在时区计算（Docker 中 `TZ=Asia/Shanghai`）。

> **注意**：模拟器会重置所模拟设备的密钥，真实设备随之连不上，只应对演示租户使用；用 `SIM_TENANTS` 限定范围。「华东电力运维」「华南水务」「西北新能源」由 Flyway V4 预置；`SIM_TENANTS` 填的是租户编码，不是名称。迁移只写稳定资产，不伪造在线状态与历史曲线；后两者由模拟器运行后写入 Redis / InfluxDB。

宿主机端口在 `.env` 中配置（开发环境包 `deploy/dev/.env`，独立部署包 `deploy/standalone/.env`），括号内为默认值：

| 变量 | 服务 |
|---|---|
| `WEB_PORT`（8090） | Web（独立部署包） |
| `API_PORT`（8091） | REST API（独立部署包） |
| `MQTT_PORT`（1883） | MQTT（设备） |
| `MQTT_INTERNAL_PORT`（1884） | MQTT 内部监听器（只许 transport；独立部署不发布） |
| `EMQX_DASHBOARD_PORT`（18083） | EMQX 控制台 |
| `INFLUX_EXPLORER_PORT`（8888） | InfluxDB 3 Explorer（时序数据图形界面，已预置连接与 `telemetry` 库；admin 模式、无登录，仅在可信网络暴露） |
| `INFLUX_PORT`（8096） | InfluxDB 3 Core HTTP API（容器内 8181，需 token） |
| `POSTGRES_PORT`（15432） | PostgreSQL（供 IDE 中运行的服务直连） |
| `REDIS_PORT`（16379） | Redis（同上） |

### InfluxDB 3 Core

- 镜像 `influxdb:3.12.0-core`，数据库 `telemetry`，保留 30 天（conduit-server 启动时建库）。
- `INFLUX_TOKEN` 必须以 `apiv3_` 开头，容器启动时据此生成离线管理员 token。首次启动时写入库中，之后修改 INFLUX_TOKEN 不会生效：需停止服务、删除 `conduit_influx3-data` 卷（时序数据随之清空）后重新启动。
- 从 V0.1（InfluxDB 2.7）升级：新版本使用新卷 `conduit_influx3-data`，旧卷 `conduit_influx-data` 中的历史数据**不迁移**；确认不需要后可执行 `docker volume rm conduit_influx-data`。
- 查询示例：

  ```bash
  curl -s -H "Authorization: Bearer <INFLUX_TOKEN>" --get "http://<docker-host>:8096/api/v3/query_sql" \
    --data-urlencode "db=telemetry" --data-urlencode "format=json" \
    --data-urlencode "q=SELECT time, device_key, \"Ua\" FROM property ORDER BY time DESC LIMIT 5"
  ```

## 账号与角色

| 角色 | 所属 | 能力 |
|---|---|---|
| 平台管理员 `PLATFORM_ADMIN` | 不属于任何租户 | 平台首页、租户管理（新建含首个管理员、改名、停用/启用、删除）、查看租户用户、重置租户管理员密码、进入租户 |
| 租户管理员 `TENANT_ADMIN` | 一个租户 | 本租户产品、物模型、设备的全部读写，用户管理 |
| 只读用户 `TENANT_VIEWER` | 一个租户 | 本租户只读 |

- **初始账号**：启动时若没有默认租户 `default` 与 `CONDUIT_ADMIN_USERNAME`（默认 `admin`）就创建它们（`admin` 是默认租户的租户管理员）；若库中没有任何平台管理员，用 `CONDUIT_PLATFORM_ADMIN_USERNAME`（默认 `sysadmin`）与 `CONDUIT_PLATFORM_ADMIN_PASSWORD` 创建一个，密码为空则不创建（server 打一条 WARN，照常启动）。已有账号不会被改动。
- **规则**：用户名 3～32 位，字母开头，只能含字母、数字、`_`、`-`、`.`，全平台唯一（登录不选租户）；密码 8～64 位，同时含字母和数字；租户编码 `^[a-z][a-z0-9-]{1,31}$`，创建后不可改。
- **首次登录改密码**：新建的用户、新租户的首个管理员、被重置密码的用户登录后必须先修改密码，界面弹出不可关闭的对话框；此前其余接口返回 403 `PASSWORD_CHANGE_REQUIRED`。
- **进入租户**：平台管理员在「租户」页点「进入」，确认后以租户管理员身份操作该租户，顶栏下方显示「正在以平台管理员身份操作租户：XX」与「退出」；代入期间每个写请求在 server 日志记一行 INFO（`Impersonated write by platform admin …`）。代入期间不能修改密码。
- **停用租户**：其用户登录与续期被拒，其设备 MQTT 连接被拒，已连接设备的上报进入死信 `TENANT_DISABLED`；默认租户不能停用或删除；删除租户前须先删掉其产品与设备，用户随之删除。
- **生效时间**：禁用用户、停用租户、修改角色在对方下次续期时生效，最长 15 分钟（access token 有效期）。

## 设备接入

- 连接：`clientId = username = deviceKey`，`password = deviceSecret`（创建或重置设备时显示一次）
- 上报：QoS1 发布到 `conduit/{productKey}/{deviceKey}/up/property`

```json
{ "id": "可选", "ts": 1760400000000, "params": { "Ua": 220.1, "Ia": 5.2 } }
```

- 指令：订阅 `conduit/{productKey}/{deviceKey}/down/service`（QoS 1），按 `id` 去重、过期不执行，执行后向 `up/reply` 回执 `{"id","code","message","data"}`
- 影子：订阅 `down/shadow`（QoS 1），上线先向 `up/shadow` 发 `{"method":"get"}`；只原子应用版本大于已处理版本的完整文档，向 `up/shadow` 确认 `{"method":"ack","version","code"}`
- 在线轮换密钥（可选）：订阅 `down/credential`（QoS 1），用当前密钥解密新密钥并持久保存（不删旧密钥），向 `up/credential` 确认 `{"id","code","message"}` 后用新密钥重连，被拒时回退旧密钥
- OTA 固件升级（可选）：每次连上后订阅 `down/ota`（QoS 1）并向 `up/ota` 发 `{"method":"inform","version"}`；收到通知后带 `Authorization: Bearer <令牌>` 经 HTTP 下载（可用 `Range` 续传）、校验 SHA-256，按步骤向 `up/ota` 报进度，安装重启后再 `inform` 新版本
- 产品可选解码器「标准 JSON」（上面的格式）或「扁平 JSON」（`{"ts":…,"Ua":220.1}`），并可定义物模型逐测点校验，详见 [设备接入指南](docs/guides/zh/device-integration.md)。

## 开发

```bash
mvn verify
```

```bash
cd conduit-ui && npm install && npm test && npm run dev
```

### 日常开发：基础设施在 Docker 宿主机，应用在 IDE

默认工作流：Docker 宿主机只跑 PostgreSQL、Redis、InfluxDB、EMQX；server、transport、simulator 和前端都在 IntelliJ 里本地运行。

1. 在 Docker 宿主机上启动开发环境包（见上文「开发环境包」）：把 `deploy/dev` 放到宿主机，在该目录中 `cp .env.example .env` 并修改，然后

   ```bash
   docker compose up -d
   ```

2. `deploy/dev/.env` 中的 `CONDUIT_AUTH_URL=http://<dev-host>:8080` 让 EMQX 的鉴权回调打到开发机上本地运行的 server；修改后执行 `docker compose up -d --force-recreate emqx`。同时确认 `BIND_ADDR`（默认 `0.0.0.0`）、`POSTGRES_PORT`（默认 15432）、`REDIS_PORT`（默认 16379）使这些端口对开发机开放。
3. 在 IDEA 中运行 `Conduit (local all)`（一次启动 Server、Transport、Simulator、UI）。首次需要先完成下面的 IDE 配置。
4. 完整的 Docker 演示部署只在需要时进行，用独立部署包（见上文「独立部署包」）。

提示：

- 开发机上首次运行 server 时，Windows 防火墙或 Java 网络提示会询问是否允许 Java 接受入站连接，需要选择允许，否则 EMQX 无法回调 `http://<dev-host>:8080` 的鉴权接口，设备和 transport 连不上。
- 本地只有一个 transport 时它持有全部身份（`http://localhost:8081/actuator/health` 中 `held` 等于 `poolSize`）。默认 K = 16 会开 16 条连接，本地建议在 `application-local.yml` 设 `conduit.transport.mqtt.connections: 4`（同时决定初始 K）；开发 Redis 中已有的 `conduit:transport:pool-size` 只增不减，比本地值大时先 `redis-cli DEL conduit:transport:pool-size`。不要在 `application-local.yml` 中覆盖 `client-id` 或 `session-expiry-seconds`：固定 clientId 与 86400 秒的会话保留让 EMQX 在 transport 停止期间把消息存在内存会话队列中，重启后补发。transport 被强制结束时身份租约最长 15 秒后过期，期间新进程等待接管，数据仍在 EMQX 中。
- 本地模拟器默认使用演示产品「三相电表（演示）」。开发时 Docker 宿主机上不再运行模拟器，不会有两份模拟器争用同一产品的设备密钥，原先「不要用演示产品名」的警告已作废。

#### IDE 配置

1. 用 IDEA 打开仓库根目录，把根目录的 `pom.xml` 作为 Maven 工程导入，Project SDK 选 **JDK 21**。仓库自带的运行配置（`.run/`）会自动出现：

   | 运行配置 | 作用 |
   |---|---|
   | `Conduit Server (local)` | Spring Boot 运行配置，`ServerApplication`，Active profiles 已设为 `local` |
   | `Conduit Transport (local)` | 同上，`TransportApplication`。请从这里或 `Conduit (local all)` 启动；IDEA 在 Services 面板自动生成的同名 Spring Boot 项不带 `local` profile，会去连 localhost 而卡住 |
   | `Conduit Simulator (local)` | `SimulatorApplication`，读取 `simulator-local.properties` |
   | `Conduit UI (local)` | 在 `conduit-ui/` 下执行 `npm run dev`（首次先 `npm install`） |
   | `Conduit (local all)` | 一次启动 Server、Transport、Simulator、UI |

2. 在 `conduit-server/src/main/resources/` 和 `conduit-transport/src/main/resources/` 下各新建一个 `application-local.yml`，写入 Docker 宿主机地址、端口和所需口令。这两个文件已从 Git 跟踪中移除并加入 `.gitignore`。当前本机 server 的本地配置用 `spring.config.import: "optional:file:./deploy/dev/.env[.properties]"` 读取数据库、InfluxDB 与内部 token；IDEA 的工作目录须为仓库根目录。

   > 注意：本版本起模块已由 `conduit-connector` 改名为 `conduit-transport`。已有的本地 `application-local.yml` 需要移到 `conduit-transport/src/main/resources/`，并把配置前缀改为 `conduit.transport.mqtt`；server 侧的 `conduit.internal.connector-password` 也已改为 `transport-password`。

   ```yaml
   # conduit-server/application-local.yml
   spring:
     datasource:
       url: jdbc:postgresql://<docker-host>:15432/conduit
       password: <POSTGRES_PASSWORD>
     data:
       redis:
         host: <docker-host>
         port: 16379
   conduit:
     bootstrap:
       admin-password: <CONDUIT_ADMIN_PASSWORD>
       platform-admin-password: <CONDUIT_PLATFORM_ADMIN_PASSWORD>   # 不填则不创建平台管理员 sysadmin
     auth:
       jwt-secret: <CONDUIT_JWT_SECRET>
     internal:
       token: <CONDUIT_INTERNAL_TOKEN>
       transport-password: <TRANSPORT_MQTT_PASSWORD>
     influx:
       url: http://<docker-host>:8096
       token: <INFLUX_TOKEN>   # apiv3_ 开头
   ```

   ```yaml
   # conduit-transport/application-local.yml
   spring:
     data:
       redis:
         host: <docker-host>
         port: 16379
   conduit:
     transport:
       mqtt:
         host: <docker-host>
         port: 1884   # 内部监听器，只许 transport
         username: <TRANSPORT_MQTT_USERNAME>
         password: <TRANSPORT_MQTT_PASSWORD>
         connections: 4   # 身份池 K，同时决定 allocation.initial-pool-size；本地取小值，部署默认 16
       monitor:
         enabled: false   # 本地不配 EMQX API key
   ```

3. 模拟器不是 Spring 应用，在 `conduit-simulator/src/main/resources/` 下新建 `simulator-local.properties`（同样不入库），键名与环境变量相同，环境变量优先：

   ```properties
   CONDUIT_API_URL=http://localhost:8080
   CONDUIT_ADMIN_USERNAME=<CONDUIT_ADMIN_USERNAME>
   CONDUIT_ADMIN_PASSWORD=<CONDUIT_ADMIN_PASSWORD>
   MQTT_HOST=<docker-host>
   MQTT_PORT=1883
   # SIM_PRODUCT_NAME 不设置则使用默认的「三相电表（演示）」
   SIM_DEVICE_COUNT=5
   SIM_INTERVAL_MS=5000
   SIM_ACK_TIMEOUT_MS=30000
   SIM_MAX_PENDING=1000
   # 多租户模拟（可选）：填写平台管理员密码后，同时模拟 SIM_TENANTS 中各租户有物模型的产品（会重置这些设备的密钥）
   SIM_PLATFORM_PASSWORD=<CONDUIT_PLATFORM_ADMIN_PASSWORD>
   SIM_TENANTS=*
   ```

4. 单独调试时先启动 `Conduit Server (local)`，再按需启动 Transport、Simulator、UI。前端默认把 `/api` 代理到本机 8080。

如果同时还部署了独立部署包，容器里的 server 会和 IDE 中的 server 加入同一个消费组分担消息；transport 则与 IDE 中的实例共享同一个身份池，各自持有一部分身份、同时连接 EMQX。数据不会重复也不会丢，但 EMQX 的鉴权回调只指向 `CONDUIT_AUTH_URL` 一处。一般不建议两套同时运行。

## 在宿主机面板（1Panel 等）中管理编排

两个包都直接放在 Linux 宿主机的目录中运行，面板以该目录下的 `docker-compose.yml` 创建或导入编排即可（项目名 `conduit`）。独立部署包引用 `../dev/docker-compose.yml`，导入时保持 `deploy/dev` 与 `deploy/standalone` 的相对位置。

## 日志

所有 Java 服务（server、transport、simulator）除控制台外，还把日志写到文件：

- 位置：环境变量 `CONDUIT_LOG_DIR` 指定目录，默认 `logs`（相对进程工作目录）。IDEA 运行配置的工作目录是仓库根目录，所以本地日志在 `<仓库>/logs/`（已加入 `.gitignore`）；每个服务一个文件：`conduit-server.log`、`conduit-transport.log`、`conduit-simulator.log`。
- 滚动：按天并按大小（单文件 50MB）滚动，保留 14 天，总量上限 1GB；归档文件名形如 `conduit-server.2026-10-15.0.log.gz`。
- Docker（独立部署包）：server、两个 transport 与模拟器设置 `CONDUIT_LOG_DIR=/var/log/conduit`（第二个 transport 为其 `transport-2` 子目录）并共用命名卷 `conduit-logs`，可用 `docker run --rm -v conduit_conduit-logs:/logs alpine ls /logs` 查看，或挂载到其他容器读取。
- 不在此列：前端开发服务器（Vite）的日志只在 IDE 控制台；`conduit-web` 的 nginx 日志走 `docker logs`。
- 集成测试的日志写到 `conduit-server/target/test-logs/`，不污染工作目录。
- 日志级别：默认 INFO。本地开发时调高：
  - server / transport：在各自不入库的 `application-local.yml` 中加 `logging.level.dev.conduit: DEBUG`（server 再加 `org.springframework.web: DEBUG` 可看到请求映射；`dev.conduit` 为 DEBUG 时 MyBatis 会打印执行的 SQL 与参数）。
  - simulator：`Conduit Simulator (local)` 运行配置已带 `-DCONDUIT_LOG_LEVEL=DEBUG`；也可用同名环境变量设置。

## 端到端测试：故障场景不丢数据

`conduit-e2e`（`-Pe2e` 时才参与构建）在完全独立的临时环境中验证故障与 transport 扩缩容下数据不丢。Testcontainers 在 Docker 宿主机上起 PostgreSQL 16.8、Redis 7.4.2、InfluxDB 3.12.0-core，以及 EMQX 5.10.5（环境变量 `E2E_EMQX_IMAGE` 可换版本；端口随机，与 `conduit` 开发环境互不影响）；测试机本地以 jar 启动 2 个 server（都开规则运行时与副作用探针）与 3 个 transport，3 个 transport 按身份池多活同时工作（初始 K = 16，与部署默认一致）。场景 1～9 新建产品「e2e 场景 N 电表」与 10 台设备，每台发送 50 条（场景 6 为 200 条），发送中途注入故障；场景 10 验证设备指令：

| 场景 | 故障 | 验证的机制 |
|---|---|---|
| 0 | 设备凭据连 transport 专用的内部监听器 | 被拒（NOT_AUTHORIZED），内部监听器的鉴权链带上了监听器标识 |
| 1 | 强制结束 server，3 秒后重启 | 未确认消息被重新认领处理 |
| 2 | 强制结束任一 transport | 其他实例接手它的身份，会话内存队列中的积压补齐 |
| 3 | 3 个 transport 都结束，设备继续上报约 20 秒后重启 | 内存持久会话 mqueue 兜底（窗口内） |
| 4 | 重启 EMQX 容器 | 设备与 transport 重连；内存会话不保留未投递消息，由带 `id` 的可靠设备重发覆盖 |
| 5 | 可靠上报期间 SIGKILL EMQX 后原地启动 | 设备收到平台业务回执才出队，未确认消息原样重发 |
| 6 | 负载下从 1 个 transport 扩到 3 个 | 身份按配额迁移，迁移中不丢 |
| 7 | 负载下从 3 个缩到 1 个（正常停止） | 停止的实例释放身份，剩下的实例接手 |
| 8 | 同时强制结束 2 个 transport | 剩下的实例接手全部身份 |
| 9 | 负载下把 K 从 16 调到 32 | 各实例抢占新身份，新会话自动加入共享组 |
| 10 | 对 1 台会回执的设备下发 20 条指令（服务超时 60 秒），第 6～10 条集中下发后立即强制结束一个 transport | 未确认的下行条目空闲 30 秒后被其他实例认领重发，设备按 `id` 去重 |
| 14 | 负载下强制结束持有规则流较多的 server，再重启 | 流租约过期后另一个 server 接手全部流；自检计数之和等于入库点数，副作用探针无重复、无遗漏 |
| 15 | 负载下把上行流数 S 从 16 扩到 32 | 2 分钟内封口、32 条新流都有持有者、16 条旧流全部交接；入库与自检计数守恒 |
| 16 | 从旧单流升级：旧版 server 与 transport 写旧单流，换新版 server 后逐个重启 transport | 布局以 prevEpoch 0 初始化，旧单流封口，旧数据恰好入库一次；之后的数据自检计数守恒 |
| 17 | 背景负载下对一台设备的阈值规则反复越限 / 回落，告警开启（恢复）刚写库、存档尚未越过这条消息时强制结束持有其流的 server | 接手者重放到同一事件，效果键去重：每次越限恰好一条告警，开启 / 恢复时刻与设备上报的 ts 一致，时间线与通知行各一条；入库与自检计数守恒 |
| 18 | 网关代 20 台子设备批量上报（240 批、每批 20 条、带批次 id），负载下先强制结束一个 transport、再强制结束持有子设备流的 server 并重启 | 网关收不到 `down/sub/ack` 按批重发，每台子设备点数恰好等于批数、无死信、无待确认；断开网关后全部子设备级联离线 |

场景 1～9 断言 InfluxDB 中该产品恰好为发送总数、死信流中没有该产品、消费组 `conduit-server` 在全部上行流上都没有待确认消息，最后全部身份都有存活实例持有、各实例持有数相差不超过 1；场景 10 断言 20 条指令全部 SUCCEEDED、设备对每个 `id` 只执行一次，结束时重启被结束的 transport；结束时删除所建产品与设备。口令与 token 每次运行随机生成。

```bash
mvn -B -DskipTests install                                    # 先打包 server / transport jar 并安装模拟器
E2E_DEV_HOST=<dev-host> mvn -B verify -Pe2e -pl conduit-e2e
```

- `E2E_DEV_HOST`（必填）：Docker 宿主机访问测试机的地址。EMQX 的鉴权回调打到测试机上本地运行的 server，未设置时测试直接失败并说明原因；测试机防火墙需允许该 JDK 的 java 接受入站连接。
- 其余沿用 `DOCKER_HOST` / `TESTCONTAINERS_HOST_OVERRIDE`。
- 全量约 41 分钟（2026-12-15 全部 18 个场景，含告警场景 17 与网关场景 18：`ReliabilityE2EIT` 2456 秒，`verify` 共 41 分钟；见 `docs/test-reports/2026-12-14-v0.4d-gateway-subdevices.md`），不进默认构建。进程日志在 `conduit-e2e/target/e2e-logs/<时间>/`（每个 server 与 transport 各一个目录），失败时先看这里。

## 运维：InfluxDB 断电后恢复

InfluxDB 3 Core 的写入响应不代表数据已落盘（`object_store` 的本地文件实现没有 `sync_all`），所以非正常断电会丢掉内核回写窗口内（Linux 默认约 30 秒）的时序数据。这些数据并没有真正消失：上行报文仍留在 Redis 上行流（`conduit:stream:up:e{epoch}:{i}`，按设备分成 S 条）中，直到被 `MAXLEN` 裁剪。全部上行流合计约保留 `MAXLEN` 条（默认 100 万条，每条流约 `MAXLEN ÷ S`），可回溯的时长是有限的，并随流量变化：按当前演示负载约 16 小时，流量更大则更短，不是固定的小时数。超出保留范围的数据无法通过重放找回，所以断电后应尽快恢复。

重放只能找回仍在总线里的数据，不能让 InfluxDB 的写入变得持久。

恢复步骤：

1. 确认 InfluxDB 已正常启动（`/health`），再开始重放，否则重放会因写库失败而中止。
2. 以平台管理员登录界面，打开「系统管理 → 数据重放」。
3. 选择要恢复的时间范围：从断电前最后一次确认有数据的时刻，到服务恢复之后，单次最多 6 小时；跨度更大时分多次重放。结束时间不含在内。**两端各多留约 1 分钟余量**：流条目 ID 取自 Redis 服务端的时钟，而界面上选的是应用所在机器的时间，两者可能有偏差（本项目实测约 650 毫秒），窗口卡得太紧会漏掉边缘的条目。多选的部分重放无害。
4. 点击「开始重放」，页面每 2 秒刷新一次进度。可以取消，已完成部分的统计保留，但取消不是即时的：只在批次之间检查；若此时正处于重试阶梯，要等该阶梯结束（最长约 90 秒）才会停下。写库失败时会退避重试约 90 秒，足以跨过一次 InfluxDB 重启；仍失败则任务以失败结束。

重放是幂等的：同设备同时间戳的数据点会被覆盖为相同值，最新值按时间戳比较、旧值不会盖掉新值。重放不更新在线状态，也不重复写死信，因此不会影响首页的在线数与死信统计；重放中被物模型拒绝的测点只计入 `conduit.pipeline.rejected_fields` 指标，并带 `source=replay` 标签（实时上报为 `source=live`），与实时上报的拒绝区分开；加上该标签会把原有的 `conduit.pipeline.rejected_fields` 序列一分为二，实时看板请固定 `source="live"`。不确定丢了哪一段时，直接重放最近一段即可，重复重放无害。

接口为 `POST` / `GET` / `DELETE` `/api/v1/platform/telemetry/replay`，仅平台管理员可用，同一时刻只允许一个任务（已有任务运行中再次提交返回 409）。任务存在 PostgreSQL 表 `telemetry_replay_job` 中，任意 server 实例都能提交、查询、取消；某个 server 每 2 秒认领一次待执行的任务，执行者宕机或重启后，租约（30 秒）过期即由其他实例或重启后的自己从断点继续。提交后最多约 2 秒开始执行。上行按设备分成多条流后，重放对窗口覆盖到的每个布局（epoch）的每条流分别 `XRANGE` 并各自记断点（`telemetry_replay_job.cursors`）；已删除的旧流读不到，与超过 `MAXLEN` 被裁剪同一性质。

## 已知限制

- EMQX 5.10.5 自身仍可能丢失已 PUBACK 的消息或会话；带 `id` 的可靠上报由设备本地待确认副本覆盖该边界，旧设备仍不具备这一保证。InfluxDB 曾因零字节 catalog 无法启动。Redis 部署已改为 AOF 每次刷盘，详见 [持久性验证](docs/test-reports/2026-10-19-durability-validation.md)。

- 物模型缓存为进程内缓存：多实例部署时，修改物模型最多 60 秒后在其他实例生效。
- 未启用 TLS；凭证均为演示用途。
- transport 离线或 Redis 不可用期间，消息排在 EMQX 内存持久会话的队列中（zone `transport` 的 `EMQX_TRANSPORT_MAX_MQUEUE_LEN`，默认每个身份 6 万条），溢出即丢并计入 `dropped_msgs`，EMQX 重启则未投递消息丢失，不带 `id` 的设备无端到端保证；transport 实例宕机到其身份被接手（约 15～17 秒）期间，该实例那一份消息也排在这里。
- 死信只能通过 `redis-cli XRANGE conduit:stream:dead - +` 查看。
