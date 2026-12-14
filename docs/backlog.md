# 待办与遗留事项

最初是 V0.2 待办（V0.1 评审遗留的次要事项），之后各版本延后的小事项也记在这里；大的后续方向写 [`roadmap-saas.md`](roadmap-saas.md)。

2026-10-20 持久性验证更新：Redis 使用 `appendfsync always`；EMQX 5.10.5 强杀仍会丢已 PUBACK 的尾部消息，强制重启还观察到新建会话未恢复。V0.2-R2 已用设备侧可靠上报覆盖带 `id` 的设备，并增加强杀 broker 的 e2e；旧设备仍不具备该保证。另发现 InfluxDB 零字节 catalog 导致启动失败。详见 [实验与后续工作](durability-validation.md)。

## 后端：模拟器

- 模拟器重启后 EPimp 重置；provisioning 会重置其他运行中模拟器的密钥
- `sim-%03d` 设备名可能冲突
- `loginWithRetry` 对 401 也重试
- `ConduitApiClient.resolve()` 丢失 context path；响应缺字段时 NPE
- 配置未校验；无 shutdown hook
- slf4j-simple 为 compile scope（e2e 需排除，避免与 logback 冲突）
- `DemoProvisionerTest` 忽略 query string
- 四参构造的 10 分钟 completionTimeout 对长时间有限运行偏短；连接失败的线程断言形同虚设
- 退出处理里 catch Throwable 过宽

## 后端：部署与镜像

- 独立部署包 Java 镜像以 root 运行；`source` 阶段无 Maven 依赖缓存层（每次构建全量下载依赖）
- `BUILD_FROM=source` 需要宿主机联网（Maven 中央仓库、npm 源）；无外网时只能用 `prebuilt`
- 预编译前端的 MQTT 端口（`VITE_MQTT_PORT`）在打包时固定，宿主机改 `MQTT_PORT` 后「连接信息」显示的端口不变，需重新打包
- 开发环境包的 EMQX 配置为只读挂载，宿主机上的 `emqx/` 文件需对 uid 1000 可读；权限不对时 EMQX 启动失败
- entrypoint 中 sed 注入内部 token、HOCON 引号处理较脆弱
- EMQX 控制台密码仅首次启动生效（卷非空时忽略）
- 重启后的启动顺序
- API 端口同时暴露 `/internal/*` 与 actuator
- EMQX 健康检查较浅

## 后端：接入与处理（P1/P2）

- `TopicParser` 对 `$SYS` 节点为 null/空的处理
- `RawMessage` 的 `byte[]` 未做拷贝
- `claimStale` 时序测试余量偏小
- MQTT 适配器重新订阅路径缺少测试
- Spring 装配缺少冒烟测试
- 引导（bootstrap）并发启动存在竞态
- 身份缓存对字面量 `null` 的处理
- LIKE 通配符未转义
- 单批写入超过 InfluxDB 请求体上限（约 10 MiB）时返回 413，当前被当作"暂时不可用"原地无限重试，会卡住整条流水线（逐点回退的 O(N) 问题已随 V0.2-A 的部分写入解决）
- 多实例下的 claim 限制
- 禁用设备不会被 EMQX 踢下线
- 缺少 MAX-delivery 边界测试
- 每次重启会泄漏 consumer

## 后端：认证与安全

- 登录存在时序差异，可枚举用户名
- access token 在 15 分钟内不会被重新校验
- 无暴力破解防护
- refresh token 吊销（V1.0）
- Cookie 的 Secure 默认值（V1.0，随 TLS 一起）

## 前端

- client、router、store 之间存在循环 import（目前为懒加载，安全）
- `/auth/` 前缀判断脆弱
- 路由守卫的 `restore()` 绕过 single-flight
- Element Plus 全量引入，主 chunk 约 987kB
- 缺少 store / 路由守卫 / 组件测试
- `safeRedirect` 未拒绝控制字符与编码斜杠
- `load()` 无请求序号，存在竞态；翻页可能重复加载
- `formatDateTime` 对数字字符串的处理
- 对话框关闭时应清除密钥（`@closed` + `destroy-on-close`）
- `DeviceDetailView` 在 `deviceKey` 参数变化时应重新加载
- 轮询遇到 404 时静默
- 创建对话框在创建中可被 Esc / 关闭按钮打断
- `usePolling` 重叠测试偏弱
- 忙碌中的按钮无 loading 状态

## 测试

- Influx 同 ts 覆盖，重复写入无法检出

## V0.2-A 遗留（评审后延后）

- 无物模型时，设备上报名为 `time` / `tenant_id` / `product_key` / `device_key` 的测点会以误导性的 `FIELD_TYPE_CONFLICT` 进死信（应在解码时直接拒绝该名称）
- 测点名含制表符时整行被 InfluxDB 拒绝，死信原因不够明确
- 解码错误信息会带出报文中的个别 token / 测点名（仅 debug 日志）；可改为固定文案加行列号
- `DecoderRegistry` 遇到空名称时抛 NPE，启动失败信息不清晰
- INT 范围校验经 double 比较，超过 2^53 时有精度损失；TEXT 长度按 UTF-16 单元计算
- 并发删除属性时修改同一属性返回 500 而非 404
- `decimals` 传 `1.5` 被 Jackson 截断为 1 而非报错
- 导入 `mode` 非法时先于租户校验返回 400
- 物模型拒绝后又被 InfluxDB 拒绝（`FIELD_TYPE_CONFLICT`）时，死信不带 `rejected` 明细
- `MessageBus.deadLetter` 已不再被流水线使用，注释需更新
- 演示物模型导入失败会让模拟器退出（依赖 compose 重启）
- 产品详情：增删改属性后会重新加载产品，覆盖「基本信息」页未保存的编辑；`productKey` 变化时不重新加载；导出下载同步 `revokeObjectURL`
- 测试缺口：200 属性上限的并发测试、枚举标签的负例、null 值、缓存容量上限、模型标识与模拟器测点的一致性

## V0.2-B 遗留（评审后延后）

- 历史原始模式的查询不过滤"所选测点全为空"的行：很少上报的测点在 30 天范围内可能读出大量空行（应加 `"col" IS NOT NULL OR …` 条件）
- `date_bin` 按 1970 原点对齐，按跨度选桶时首尾可能多出一个桶（最多 1001 点）
- InfluxDB 的查询/规划错误同样返回 5xx，目前被映射为 503「时序库暂不可用」。2026-10-26 已在 VM 复现文件扫描超限（432 个 Parquet 文件），近期优先调整有界扫描参数、细分错误提示并标记失败后保留的旧曲线范围；分段查询归入 V0.3-E。见 [处理计划](superpowers/plans/2026-10-26-conduit-history-query-limits.md)，待实施。
- 物模型类型与列实际类型不一致时（如旧浮点列被定义为布尔）的展示与聚合
- 历史接口中 `IllegalStateException` / `IllegalArgumentException` 走 Spring 默认错误页而非 ProblemDetail
- 参数错误信息直接回显原始测点名（未截断）；标识符正则与保留名在 `telemetry` 与 `thingmodel` 各有一份
- 演示物模型 merge 导入会重新补回用户主动删除的演示属性
- 多实例部署时，新导入的物模型最多 60 秒后在其他实例生效，期间新测点会被 `FIELD_REJECTED`（本地 IDEA 与演示环境同时消费时可见）
- 图表：枚举值不连续或只有一个枚举项时纵轴刻度不理想；30 秒刷新会打断正在进行的框选
- 测试缺口：全新库上的 `InfluxSchema`、面板级页面隐藏/恢复、404 断言仅校验状态码

## 前端体验优化遗留（2026-10-15）

- 首页总览与产品列表的在线数、最近上报按"读出租户全部设备 + Redis 批量读取"统计；设备到 1 万台规模时改为增量计数（例如按产品维护在线计数或在线集合，在上下线事件中更新）。
- 最近 1 小时死信按死信流倒序扫描、最多 1 万条（全平台共用一条死信流），超过时计数封顶；需要精确统计时改为按租户/产品分流或写入计数器。
- 死信的 `pk` 取自设备主题，设备可以伪造其他租户的 productKey 来抬高对方的「最近 1 小时死信」；应由服务端按设备真实所属租户归属死信。
- 应用时钟与 Redis 流时间（死信流 ID）可能存在偏差，影响「最近 1 小时」的截止点。
- 迷你趋势线与历史图表只在窗口 resize 时重绘；容器尺寸变化（侧栏折叠等）应改用 ResizeObserver。
- 最新值 5 秒轮询在页面隐藏时不暂停。
- `?props` 在选择变化后不再同步，会变旧。
- 首页列表行是 role=button 而非真正的链接；首次加载失败时骨架屏不会消失。
- 产品列表没有关键字筛选（`GET /api/v1/products` 无 keyword 参数），产品变多时再加。
- 缺少产品计数（deviceCount/onlineCount）的跨租户测试。
- `index.html` 内联的主题预渲染脚本：以后加严格 CSP（`script-src`）时需要给它配 nonce 或 hash。
- `LatestValueStore` 解析最后上报时间用的 `Long.parseLong` 未做容错，某台设备的值损坏会让 `/overview` 返回 500。
- 缺少测试：首页轮询在页面隐藏时暂停、`/` 重定向到 `/home`；设备列表"保留已应用筛选"的翻页测试偏弱（没有断言请求了第 2 页）。
- `DeviceStats.Snapshot.onlineKeys` 是可变集合，应改为不可变。
- 产品详情页在路由参数 `productKey` 变化时不重新加载（同组件复用时显示旧产品）。

## 设备筛选与在线状态遗留（2026-10-15）

- 在线状态 TTL 兜底：EMQX 断连事件丢失时设备会一直显示在线；应加 lastSeen 超过 N 分钟则视为离线的兜底（lastSeen 已由数据路径写入，事件路径不写）。
- 设备列表 `online` / `reported` 筛选目前读出全部匹配设备的 Redis 状态再内存分页（O(设备数)）；设备到 1 万台规模时改为维护在线集合（Redis Set / ZSet）后直接分页，与首页统计的增量计数一并做。
- 语义差异：`reported` 依据设备时间戳（最新值 `__last`），`online`（数据驱动部分）依据 transport 的 receivedAt；设备时钟偏差大时两者可能不一致，界面上需留意。
- 数据驱动在线只在设备有上报时生效；仍在连接但长期不上报的设备在漏掉连接事件时依旧显示离线。
- EMQX 重启后客户端立即重连时，可能在 HTTP 鉴权资源就绪前完成连接，导致 transport 未获得超级用户、设备发布被授权拒绝（日志 `not_authorized` / `authorization_permission_denied`）；临时办法：EMQX 健康后通过 API 踢掉全部客户端让其重新鉴权。待查明 EMQX 5.8 在鉴权资源未就绪时的行为，并考虑 transport/模拟器在授权失败（SUBACK/PUBACK 错误码）时主动断开重连。V0.2-R 起 transport 在订阅被拒或断线后由身份池分配器（原为选主协调器）续期确认后重新连接；模拟器的设备尚未处理（e2e 的设备遇 PUBACK 错误码会重连）。

## V0.2-C 遗留（2026-10-16）

- 改密码不会吊销该用户的其他会话；做法：令牌带 token 版本声明，续期时校验。
- 登录耗时可泄露用户名是否存在（用户名不存在时不做 BCrypt 比对）；可对不存在的用户做一次假比对抹平。
- 用户名唯一性区分大小写（`Admin` 与 `admin` 可同时存在）。
- 停用租户时清除设备身份缓存与并发读取之间存在竞态，最长由 5 分钟缓存 TTL 兜底。
- 删除租户不加锁，由外键约束兜底（并发新建产品或设备时删除会失败而不是留下孤儿数据）。
- 停用租户时已连接的设备不会被踢下线（需调用 EMQX API 踢连接）；其上报进入 `TENANT_DISABLED` 死信。
- 代入写操作留痕并入 V1.0 审计表；目前只有 server INFO 日志（`Impersonated write by platform admin …`）。
- 没有登录失败锁定（暴力破解防护）。
- 没有令牌吊销：禁用用户、停用租户、修改角色、重置密码对已签发的 access token 最长 15 分钟后才生效。
- 平台统计（平台首页、租户列表）每次读出全平台用户、设备与 Redis 在线状态，开销 O(设备数)；规模变大时与首页统计一起改为增量计数，租户列表只统计本页租户。
- 平台管理员只能在「库中没有平台管理员」时由环境变量创建；没有管理多个平台管理员的界面。
- HomeView 的租户首页行仍使用 `li role=button`，应改为真正的按钮或链接。
- 进入/退出租户或登出时，若此前发起的续期请求仍在途，其响应可能用旧的 refresh Cookie 覆盖新的（前端只丢弃了旧响应体，Cookie 由浏览器写入）；登出后刷新页面可能恢复会话。可在服务端为 refresh 令牌加版本号，或登出时让旧 refresh 失效。
- `AdminBootstrap` 按环境变量创建账号时未校验用户名规则（UsernamePolicy）。

## V0.2-R 遗留（2026-10-16）

- **【已解决，2026-10-19】transport 正常停止交接**：该问题于 EMQX 5.8.6/5.8.9 上发现，表现为持久会话补发错位，300 条约丢 4～7 条。升级到当前项目版本 5.10.5 后，专项实验 9 次结果全部正确，未再复现，因此关闭该遗留项。此结论不覆盖 Broker 进程强杀或客户机断电；5.10.5 在这些场景仍可能丢已 PUBACK 的尾部消息，见 [持久性验证](durability-validation.md)。

- 独立部署包的 `conduit-transport-2` 从 YAML 锚点继承了 `build:`，`docker compose up --build` 为两个 transport 各构建一个内容相同的镜像（第二次命中 BuildKit 缓存，耗时很短）。可改为后者 `build: !reset null` 并共用前者的固定镜像名，需先确认 `up` 时不会在构建前去拉取该镜像。
- 租户发现代码在 `finally` 里 `return`，可能吞掉 `Error`；下次改动该文件时一并修正。
- **【已解决，2026-11-19】多实例消费**：transport 改为身份池多活，所有实例同时以共享订阅 + 内存持久会话消费（`docs/superpowers/specs/2026-11-17-conduit-transport-multi-active-design.md`）。EMQX 持久共享订阅的评估并入 roadmap 4.1 节「EMQX 6 的 `$queue` / 持久共享订阅」。
- 身份迁移窗口（最长一个续期间隔）内，旧持有者若未察觉租约已失，可能与新持有者以同一 clientId 互相踢；分配器重连前先续期、一轮续期遇 Redis 异常即停掉全部身份可止住，期间的重复消息由写库幂等吸收。
- **【已解决】transport 健康检查恒为 UP**：现由组件 `allocation` 判定，持有的身份有未连上的即为 DOWN，未持有身份的实例为 UP。
- 模拟器每次启动都重置所模拟设备的密钥；累计量与游走状态只在内存中，重启后从合理初值重新开始，曲线在重启处不连续。
- 模拟器按单位与名称关键字识别测点，识别不了的按上下限随机游走；新增行业物模型时可能需要补关键字。
- e2e 的 EMQX 使用 20000～29999 中随机的固定宿主机端口（docker restart 后端口不变），极少数情况下端口被占用会换端口重试，最多 5 次。

## V0.2-R2 延后（2026-10-20）

- 设备详情展示「最近是否使用可靠上报」。可靠上报按报文是否带 `id` 自动启用，属静默降级：设备漏带 `id` 时平台不报错，界面提示能帮助发现，但会牵动总览与设备接口，本期不做。
- 平台侧按「设备 + id」去重。当前靠「同设备同 `ts` 覆盖」的存储幂等性，只有设备不带 `ts` 且回执丢失时才会出现重复点（值相同）；若实际出现设备既不带 `ts` 又频繁重启，再补去重。

## V0.2-R3 遗留（2026-10-21）

- **【暂不处理，2026-10-21 决定】EMQX 持久会话不可恢复时缺少兜底**。2026-10-21 开发环境实际发生：`conduit-transport` 的持久会话损坏，每次重连都使 EMQX 连接进程崩溃（`emqx_ds_replication_layer:subscribe` function_clause），接入中断约 20 小时且不自愈，EMQX 磁盘积压 3.3 GB，人工以 `cleanStart=true` 连接一次丢弃会话才恢复（详见 `docs/test-reports/2026-10-20-telemetry-replay.md` 第 3.1 节）。

  **2026-10-21 专项实验结论**（EMQX 5.10.5，每场景 3 轮，客户端配置与真实 transport 一致）：

  | 场景 | 结果 |
  |---|---|
  | 同 clientId 活体接管（即正常主备切换） | 3/3 正常恢复 |
  | 连续 5 次活体接管 | 3/3 正常恢复 |
  | 旧主进程被强杀后接管 | 3/3 正常恢复 |
  | 正常 DISCONNECT 后重连 | 3/3 正常恢复 |
  | **服务端 `emqx ctl clients kick`** | **3/3 会话损坏，且后续客户端全部无法订阅** |

  要点：①**主备切换不会损坏会话**，所以「同 clientId 互踢防双主」的设计本身没有风险，日常重启与部署是安全的；②人为 kick 必然损坏，且与是否有未确认消息、是否订阅 `$SYS` 都无关，推翻了 2026-10-16「在途消息绊倒恢复路径」的假设；③损坏后不自愈，表现统一为「CONNACK 成功但订阅被服务端掐断」。

  **仍未知**：2026-10-21 那次的确切触发原因——实验复现出的崩溃都在 `emqx_persistent_session_ds` 重放路径，与事故的 `emqx_ds_replication_layer:subscribe` 不是同一栈帧。未测：EMQX 重启时会话带在途状态、节点名或配置变更、损坏会话长时间后是否自愈。

  **决定**：暂不实现自动兜底。主备切换既然安全，该故障属低频边界场景；再次遇到时按「以 `cleanStart=true` 连接一次丢弃会话」人工恢复，并在那时重新评估。若要实现，判定条件用统一表征即可：连接成功但订阅连续失败 N 次，不必区分成因。

  **2026-10-26 重新评估**：演示 VM 的 EMQX 连接堆上限 32 MB 触发关闭后，旧持久会话出现确认序号异常、实时采集停滞；扩容到 256 MB 未自动恢复。用户选择保留旧会话、备份数据卷并切新 clientId 恢复实时采集，约 10.5 万条旧会话积压仍待独立处理。撤销「只有人为 kick 才值得处理」的低频判断，将会话停滞检测、告警、保留原会话的切换机制、备份恢复演练和积压处置列为后续可靠性工作。触发与序号异常间的因果关系仍需分析，详情见 `docs/test-reports/2026-10-26-telemetry-freshness.md`。

- **流水线每条消息 2 次 Redis 往返**（2026-10-28 定位）：`DeviceIdentityCache.find()` 的 GET 与 `LatestValueStore.update()` 的 EVALSHA 在逐条循环内，构成入库约 3,000 条/秒的上限。批量化方向：身份查找改一次 MGET、最新值改一次 pipeline 或多设备 Lua，可把往返由 `O(消息数)` 降为 `O(1)`/批。**必须保持 Lua 脚本按测点比较时间戳的语义**（旧数据不覆盖新值）。见 `docs/test-reports/2026-10-28-pipeline-redis-roundtrips.md`。

- **压测负载端需要升级**（2026-10-29 定位）：现有 Python + 600 线程的负载端在约 3,500 条/秒即出现线程颠簸，且目标越高实际打出越少（8,000 档 2,857、10,000 档 1,679），导致系统容量天花板测不出来（只知道 ≥ 6,600 条/秒）。改进方向：多进程替代多线程绕开 GIL，或多台机器并发发压。见 `docs/test-reports/2026-10-29-capacity-after-batching.md`。

## 2026-10-29 压测 VM 最大吞吐遗留

详见 [测试报告](test-reports/2026-10-29-vm-max-throughput.md)。

- **把 VM 上验证过的配置写成仓库默认值**（所有者决定暂缓）：EMQX `max_mailbox_size` 10000、`max_inflight` 1024、transport `batch-size` 512。
  2026-11-13：其中 `max_mailbox_size` 10000 已写入仓库默认（会话上限统一，见 `docs/test-reports/2026-11-13-standalone-session-limits.md`）；窗口与批仍为 512 / 64。
  这三项目前只在压测 VM 上，按仓库默认部署**无法复现**报告中的容量数字。写入前需确认约束 `batch ≤ inflight ≪ mailbox` 仍成立，
  且 `max_mailbox_size` 只调信箱、堆上限 256MB 不动（见 `CLAUDE.md` 第 4 节「方向调整」条）。
- ~~信箱 1000 与 transport 共享订阅的组合未测~~（2026-11-13 已测：独立部署每秒 8,000 条即被 `mailbox_overflow` 强杀，信箱默认已改为 10000）。
- **海量连接的容量未测**：现有数字来自 600 条连接各发高频消息，不能换算成设备数。真实设备约 10 秒一报，
  10,000 条/秒对应约 10 万条连接，EMQX 维持连接的内存与调度、鉴权回调压力、在线状态写入量都需单独压测。
- 需要 Docker 的集成测试未在本轮运行（所有者决定不跟进）：`MqttProtocolAdapterIT`（含共享订阅退订旧过滤器的真实 broker 行为）、
  `ReliabilityE2EIT`、`LatestValueStoreIT`（含新增的乱序补传与 120 测点用例）、`PlatformOverviewApiIT`。
- 消费组中死消费者累积：流水线消费者名为 `server-${random.uuid}-序号`，每次重启都换新名，旧消费者留在消费组中
  （压测 VM 上已累计 20 余个），现在每次重启多留 4 个。不影响正确性（`claimStale` 会认领其遗留），但会无限增长，
  需在启动时清理无待确认消息的旧消费者，或改用稳定的消费者名。
- 可靠无损 11,500、硬件墙 16,000，墙已在 CPU：再往上需降低每条消息的 CPU 开销（EMQX 约占 VM 的 35～40%，其次是
  server、transport、Redis），或加核（所有者当前决定不加）。
- `max_inflight=512` 那组 A/B 实验跑在坏掉的发压器上（100 台设备静默鉴权失败），绝对值不可信，未用修复后的发压器重做。
- ~~transport 会话监控采集 `mailbox_len` 与 `reductions`~~（2026-10-29 已完成，见 `CLAUDE.md` 同日「连接进程信箱与忙碌度」条）。
- 会话监控每 30 秒采一次（`conduit.transport.monitor.interval`），信箱长度是瞬时值，短于采样间隔的尖峰可能被漏掉。
  实测过载时信箱持续高位、30 秒采样能抓到，但「几秒内冲破上限被杀」的极端情况仍可能漏。缩短间隔需同步调整
  `stall-samples`（停滞判定窗口 = 次数 × 间隔，当前 3 分钟），否则停滞判定会变得过于敏感。

## 2026-10-30 拆分部署压测遗留

**待所有者拍板**（2026-10-30 记入，所有者要求随时提醒）：

1. ~~接收环调到 4096 的对照是否做~~（2026-10-30 已做：宿主机 CPU 约 80% 时 1024 丢包 5,911、4096 为 0，见 [报告](test-reports/2026-10-30-ring-timeout-retest.md)）。~~4096 是否持久化~~（2026-11-01 所有者决定保留：129 以 `nmcli connection modify ens160 ethtool.ring-rx 4096` 写入连接配置；128 新增 systemd 单元 `nic-ring-rx.service`（开机执行 `ethtool -G ens33 rx 4096`，已 enable）。两台均未重启验证）。
2. ~~EMQX 鉴权超时是否从 5 秒放宽到 10～15 秒~~（2026-10-30 所有者决定放宽到 10 秒，已改 `deploy/dev/emqx/base.hocon.tpl`）。
3. ~~是否重测此前不合格的档位~~（2026-10-30 已重测：两档均通过，见 [报告](test-reports/2026-10-30-ring-timeout-retest.md)）。
4. **每秒 1 条的设备数卡在 5,000～6,000 台，瓶颈是 EMQX 主机 VM 的内核收包（softirq 60%～84%，EMQX 自身约 1 核）**（2026-11-01，见 [报告](test-reports/2026-11-01-ladder-1s-higher.md)）。待定：是否尝试 EMQX 改宿主机网络（去掉 Docker 桥接与 DNAT）、开 RPS 分散收包，或改用物理机 / 分机发压重测。交接见 [`docs/handoffs/2026-11-02-split-loadtest-ceiling.md`](handoffs/2026-11-02-split-loadtest-ceiling.md)。**2026-11-02 更新**：bridge下6000台每秒一条三轮通过，6500台首轮通过；host各三轮对照未取得稳定收益，已保留bridge。旧的5000～6000台失败区间不得继续作为固定上限；6500台重复及更高档位未测。最终证据见[网络对照与上探报告](test-reports/2026-11-02-emqx-network-ab-results.md)，后续旧条目按此更新理解。**2026-11-16 更新**：RPS 无收益；每秒 1 条 8,000～10,000 台 RPS 开 / 关均通过，6,000 台上限不再复现，更高档位需分机发压（[报告](test-reports/2026-11-16-connect-storm-outage-replay.md)）。

详见 [设备数阶梯报告](test-reports/2026-10-30-device-ladder-split.md)。

- **【已查明，见 [排查报告](test-reports/2026-10-30-auth-timeout-investigation.md)】EMQX 鉴权回调的 HTTP 长连接偶发「半开」**（所有者 2026-10-30 决定立项）。**根因不是连接半开**：宿主机 CPU 紧张 → VM 短暂冻结 → vmxnet3 接收环来不及补充 → VMware 在宿主侧丢入站包（`pkts rx OOB` 128 累计约 40 万）→ TCP 重传退避超过 EMQX 5 秒鉴权超时。宿主机清理后同场景（接收环 1024）零丢包、零鉴权失败。待定：接收环调 4096 的对照（需人为压满宿主机 CPU）、鉴权超时是否放宽。以下为立项时的记录。
  - 现象：拆分部署（EMQX 与 server 分机）下，闲置数分钟后的第一批设备建连中，EMQX 的 8 条鉴权长连接里有 1 条请求全部超时
    （`http_connector_do_request_failed, reason: timeout`，5 秒），这些设备被判未授权；server 端没有收到这些请求
    （`conduit_mqtt_auth_total` 只有放行、没有拒绝）。约 10 秒后 EMQX 判定该连接为僵尸并重建
    （`force_reconnecting_zombie_http_connection, inactive_duration_threshold: 10000, inflight_requests: 9`），之后恢复正常。
    2026-10-30 14:02 一次 300 台建连有 116 台因此被拒。
  - 已排除：server 的 Tomcat 长连接时限（`keep-alive-timeout: 30m` 实测生效，空闲 40 秒后同一连接可复用）；两台主机的连接跟踪
    超时（`nf_conntrack_tcp_timeout_established` 均为 432000 秒）与表容量（26 万，实际几百）。
  - 与上午修掉的问题不同：那次是 Tomcat 主动关连接（`reason: closing`），这次是连接悄无声息地失效（`timeout`）。
  - 怀疑方向：应用主机上 Docker 发布端口的 iptables / firewalld 规则重载（如容器重建）使既有连接的 NAT 映射失效；
    VMware NAT 网段内 vSwitch 对空闲连接的处理；EMQX 所在容器的出站 MASQUERADE。
  - 下一步：在两端抓包（EMQX 容器内与应用主机 8091 端口）观察失效连接最后的报文与时间；记录失效前后是否有容器重建或
    防火墙重载；评估 EMQX 鉴权 HTTP 连接池的 `pool_size`、`request_timeout`，以及给鉴权连接开 TCP keepalive。
  - 影响与临时措施：真实设备偶发一次鉴权失败，重连即恢复，不丢数据；`loadgen.py` 对首次被拒的设备重连一次并照实上报
    首次被拒数，压测不再因此作废。
- 本地三机（发压机与两台 VM）同在一台物理机，2.5 万台以上的结论受宿主机 CPU 与内存争用影响；测平台本身的上限需要
  发压机与被测机分开（`ladder.py` 已支持多台电脑分担发压，同事电脑连 EMQX 需在宿主机做 VMware NAT 端口转发）。

## 2026-11-13 断电恢复与积压监控遗留

宿主机 2026-11-13 01:14 断电重启后发现，经过见 [`2026-11-13-standalone-session-limits.md`](test-reports/2026-11-13-standalone-session-limits.md) 第 5 节。所有者决定记入 backlog，暂不实施。

- **InfluxDB 断电后不能自愈**：WAL 目录留下 0 字节文件。InfluxDB 3 Core 启动时跳过它们，但下次写入用到同一编号即判定「另一进程在写 WAL」而主动退出（退出码 0），被 Docker 拉起后无限循环。
  - 方向：InfluxDB 启动前清理 0 字节 WAL 文件（entrypoint 或 init 容器），清理前记日志并移到备份目录；同时向上游确认是否已修。
  - 2026-10-20 的零字节 catalog 启动失败（本文件开头）属同一类问题，应一并处理。
- **InfluxDB 循环重启没有告警**：容器在跑、健康检查偶尔为 healthy，server 写入失败只按可恢复错误原地退避，一小时内没有任何显眼信号。
  - 方向：server 对 InfluxDB 连续不可写超过阈值告警，或在健康检查中体现；观测栈对容器重启次数告警。
- **总线截断即丢数据**：上行流 `MAXLEN` 100 万条，下游停摆约 2 分钟（每秒 8,000 条）即开始截断最旧数据。本次约 143 万条被截断丢失。
  - 方向：截断前告警（流长度接近上限、或 lag 增长）；评估按下游可用性对接入侧背压，或增大 `MAXLEN` 并核算 Redis 内存。
- **截断后积压指标永久虚高**：Redis 消费组 `lag = entries-added − entries-read`，被截掉的条目不计入已读，lag 多出被截断的条数且不会回落，看板与压测脚本都会误判积压。
  - 本次以 `XGROUP SETID conduit:stream:up conduit-server <last-delivered-id> ENTRIESREAD <entries-added>` 校正。
  - 方向：积压指标改用「流尾 id 与 last-delivered-id 之差」等不受截断影响的口径，或在检测到截断后自动校正并记 WARN（被截断的条数即丢失条数，应计入指标）。

## 2026-11-16 transport 内部监听器遗留

- **Redis AOF 重写拖慢命令导致 transport 主备切换**（所有者 2026-11-17 决定另立项，排在后面；2026-11-19 改为身份池多活后，同样的超时会让所有实例同时丢失续期失败的身份，影响面不小于原来）：2026-11-16 画像压测中，129 上 Redis 后台 AOF 重写期间（`appendfsync always`）命令超时超过 2 秒，transport 主实例续锁失败、按设计断开，另一实例约 23 秒后接管；计数守恒、未丢数，但切换期间入库停顿、PUBACK 时延升高。待查：重写期间 fsync 的耗时分布、`no-appendfsync-on-rewrite` 与磁盘 I/O 的取舍、身份租约 ttl 15 秒 / Redis 命令超时 2 秒是否偏紧。见 [验收报告](test-reports/2026-11-16-transport-internal-listener.md) 第 3 节。
- **补传洪峰的时延**：断网补传期间 p99 约 1.7 秒、EMQX 1 次过载告警，所有者决定不作为验收不通过，作为已知限制写进设备接入规范（重连随机延迟、每台每秒补传不超过 1 条），见 `docs/device-integration.md` 4.3 节。

## 2026-11-19 transport 身份池多活遗留

压测时延回退见 roadmap 第 2 节第 1 项「后续」；以下为评审中延后的小项（所有者 2026-11-20 决定记入 backlog）。

- **混跑保护不完整**：只在持有数不足配额时检查旧选主键；新实例已持满后再启动旧版不会告警，且重连路径不受保护，双方会互踢身份 0～7。
- **停机超时**：`IdentityAllocator.stop()` 逐个停适配器（每个最长约 7 秒），EMQX 卡住时 32 个身份会超过 `stop_grace_period: 20s`，租约改靠 15 秒过期。可改为并行停止。
- **慢 Redis 下续期落后**：续期逐个执行且丢失时同步停适配器，Redis 变慢（未报错）时排在后面的身份可能超过租约期仍连着；EMQX 接管会踢掉旧连接，后果是重复而非丢失。
- **会话监控**：每个持有身份一个 `HttpClient`、轮询串行（EMQX API 变慢时一轮可达分钟级）；EMQX 主机内存采样在每个实例上都做（N 份告警），可改为只由身份 0 的持有者采样；已让出身份的监控结果最多残留一个轮询周期（30 秒）。
- **K = 1 时池大小告警恒为真**：每 10 分钟一条 WARN，K 固定为 1 时应跳过。
- **分配器细节**：偏好顺序的种子是 32 位 `String.hashCode`；`moved{reason=release}` 在释放失败时也计数；`Error`（非异常）导致的启动失败不推进退避，每次检查都重试；类约 600 行，调度、状态机与启动监督可拆分。
- **合批器**：重试日志每次都是 WARN（全局规则为首次 WARN、之后 DEBUG）；`close()`、`batchDelay` 的注释比实际行为更严格；单实例单条写总线管道 + 串行回调的吞吐上限未单独测量。
- **测试**：收敛测试的各实例同一时刻 tick，未覆盖视图错位；缺少异步执行器下「启动中丢失身份」、并发 `submit`、阻塞总线时 `close()` 的用例；e2e 场景 7～9 的负载可能在接管完成前结束（建议改用 200 条负载并断言负载持续到接管后）；`AppProcess.stop` 在 Windows 上退化为强杀。
- **文档与看板**：看板共享订阅数的绿色阈值写死 64；架构图写 64 未注「默认」；README e2e 日志目录漏了 `transport-c`、耗时（约 11 分钟）未更新；拆分部署说明第 4、5 节都是升级流程，应互相指引。
- **将来换总线的前提**：`SharedBatcher` 假定总线不会永久拒绝单条记录（Redis Streams 成立）；换 Kafka 等 MQ 时，单条被永久拒绝会卡住整个实例的回执，届时需要按条进死信。

## 2026-12-04 V0.4-B 设备开通与凭据遗留

- **单台新建设备名称含控制字符返回不带错误码的 409**：`POST /api/v1/devices` 的名称含 NUL 等控制字符时，PostgreSQL 拒绝存储（SQLSTATE 22021），按数据冲突返回 409 且没有 `code`（V0.4-B 之前就如此）。批量导入已在校验阶段把它作为行错误「名称不能包含控制字符」拒绝。
  - 方向：单台新建与编辑在服务层先校验名称，返回 400 并带错误码，与导入一致。

## 2026-12-10 V0.5-A 按设备分区与规则运行时遗留

终审（2026-12-10）延后的事项，修复了的见测试报告「最终审查修复」。

- **（高）清除 prevEpoch 与删除旧流之间崩溃会孤立旧流**：`BusLayoutService` 先清 `prevEpoch` / `prevStreams` 再 `DEL` 旧流，两步之间 server 崩溃时旧 epoch 的流（最多约 100 万条、约 1 GB Redis 内存）不再出现在任何布局里，没有人删也没有告警。
  - 方向：周期性扫描 `conduit:stream:up:e{n}:*`，删除 n 低于当前与上一 epoch 的流（先确认入库消费组无待确认），并记 INFO / 指标。
- **（已修，2026-12-11，[V0.5-B 计划任务 1](docs/superpowers/plans/2026-12-11-conduit-v0.5b-rules-alarms.md)）槽状态与定时器的边界**：状态为 null 时定时器成为孤儿、`fireDue` 静默丢弃；`onTimer` 以 `fireAt <= now` 重新登记定时器会无限循环；`SlotStateCodec` 不校验 `byte[]` 长度，存档损坏时一次超大分配可 OOM 杀掉 server；定时器在落后于流尾时就触发。
  - 修法：到期时状态已不存在的定时器删除并计入 `timers.orphaned`；一次 `fireDue` 先取出到期定时器再回调，回调中新登记的留到下一次；解码前按剩余字节数校验长度 / 计数；`StreamWorker` 只在本批不满（追上流尾）时触发定时器。
- **`RuleRuntimeProperties` 校验不足**：`lease` 小于 6 秒时，`toSeconds` 截断与固定 5 秒续期超时会让租约在续期返回前过期；`claim()` 没有语句超时，数据库卡住时分配线程无限等待。
  - 方向：启动时要求 `lease ≥ 6s`；认领与续期语句设 `statement_timeout`（或 JDBC 查询超时）。
- **`StreamAllocator` 的 `acquired()` 监听器抛异常时流被持有却不处理**：租约照常续期，别的实例也接不走。
  - 方向：监听器异常时释放该流租约并 WARN，交给下一轮重新认领。
- **`RuleRuntimeMetrics` 仪表重复注册存在竞态**：同一条流被快速释放又认领时，注册与移除交错可能留下过期仪表或丢掉新仪表；只影响观测。
  - 方向：注册与移除放在同一把锁内，或按（流，租约号）区分仪表。
- **（已修，2026-12-11，[V0.5-B 计划任务 1](docs/superpowers/plans/2026-12-11-conduit-v0.5b-rules-alarms.md)）规则运行时告警用应用时钟对比数据库 `updated_at`**：分布式部署时钟偏差会误报或漏报「存档超过 60 秒」。
  - 修法：存档年龄在 SQL 中以 `now() - updated_at` 计算。
- **重放的 `cursors` 无法解析时静默从窗口起点重来**：数据损坏时重放会重复整段且没有提示。
  - 方向：解析失败记 WARN（任务 id 与原始值截断），再从起点开始。
- **回滚脚本的 awk 循环只保留最后一个消费组的 pending / lag**：流上将来出现多个消费组时，排空判据可能只看到最后一组。
  - 方向：按消费组名过滤 `conduit-server`，或对全部组取最大值。
- **（已落实，2026-12-14 V0.5-B）有副作用的动作必须先写 effectKey 唯一行**：运行时把任何位置的 `DuplicateKeyException` 当作「已完成」，处理器若先做外部副作用、后写唯一行，换主重放时会重复执行。
  - 落实：告警写入事务第一条是 `alarm_effect_key` 键行（`on conflict do nothing`），之后的告警插入也不会抛重复键；邮件只经发件箱由发送器在事务外发出。
- **`StreamWorkerIT.processesFromCheckpointAfterTakeover` 偶发失败**：A 只按条数存档（每 32 条），62 条消息若被读成「少于 32 条 + 其余」两批，第二批结束时累计 ≥ 32、存档正好落在最后一条，断言「存档之后还有已应用的条目」不成立。2026-12-10 终审修复的定向运行中出现一次，单独重跑与再次整组运行均通过；属测试依赖读取分批时机，不是产品缺陷。
  - 方向：测试改为先写入并等 A 处理完前 32 条（第一次存档）再写其余条目，或把条数阈值设为大于剩余条数。

## 2026-12-14 V0.5-B 规则与告警遗留

实施中各任务评审延后的小项（裁定见 [spec](docs/superpowers/specs/2026-12-11-conduit-v0.5b-rules-alarms-design.md) 第 13、14 节）。

**规则运行时**
- `SlotEngine.fireDue` 先取出全部到期定时器再回调：回调里跨实例键 `cancelTimers` / `schedule` 拦不住已取出的定时器。V0.5-B 处理器只动自己的键，暂无影响；新处理器跨键操作前需加保护或写进接口约定。
- `fireDue` 丢弃未注册处理器的定时器时不计数；`SlotStateCodec` 解压时没有解压后大小上限（数据只来自本库）。

**告警处理器**
- 阈值：DOUBLE 的等于 / 不等于是精确比较，`-0.0` 与 `0` 不等；规则对话框的判断说明未提示。方向：说明中提示或按小数位比较。
- 真实解码器对 BOOL 是否给 `Boolean`、对 ENUM 是否给 `Number`（阈值比较依赖）只有单元测试的假数据，缺一条经流水线解码的用例。
- 处理器状态「开着」而库中已被清理恢复后、数据先不满足一次之前不再开新告警：符合 spec，缺测试。
- 离线：N 改大后按新 N 重新登记的分支缺测试；N 改小在旧的较晚时刻才开（已写入 spec）。
- 按日累计：补判超过 366 天重新开始时不补超过上限的恢复；0:00～0:10 改规则把刚结束的那天标为部分观测日；新规则追赶积压时每个无数据日写一条开启 / NOTE、之后缓冲的数据计晚到；夏令时测试缺 25 小时日。

**规则接口与缓存**
- `require(id, MANAGE)` 先按 `alarm.read` 可见性过滤，只有 `rule.manage` 没有 `alarm.read` 的自定义角色改不了规则（返回 404）。
- 规则缓存的「已加载」要求全部租户都加载成功，一个租户反复失败会让本实例一直不可用（抛异常、规则运行时从存档重放）；失效只在本实例（TTL 内其他实例最长约 10 秒，spec 允许）。
- 部分 IT 在实现之后补写，未观察到 RED（任务 3）。
- 产品被规则引用时删除产品返回通用 409、没有错误码。方向：返回 409 `PRODUCT_HAS_RULES` 并在界面提示先删规则，或决定随产品级联删除规则。

**告警与清理**
- 批量确认按请求中的 id 顺序锁行，与并发确认或清理任务可能死锁（数据库检测后一方失败）。方向：确认前按 id 排序。
- `alarm_effect_key(created_at)` 没有索引，保留期删除随键表增长变慢；`alarm_event` 没有 `tenant_id` 索引（目前都经 `alarm_id` 查）。
- 确认接口先检查 100 个上限再去重（重复 id 占名额，无害）。
- 清理任务的 UPDATE 不分批。

**邮件**
- `deleteDigest` 与并发合并有竞态窗口：删除时应在同一语句中确认没有未报告的 MERGED 行。
- FAILED 的合并邮件之后，已合并的行并入下一封合并邮件，次数与「自 … 以来」可能过时。
- 邮件主题未去掉规则名、设备名中的 CR / LF。
- 收件人计算对每个用户各查一次授权（N 次查询），租户用户多时偏慢。
- 失去租约后统计计数仍会增加（只影响 INFO 中的条数）；合并邮件吸收退避中的行时若该行正被另一实例发送，会多发一封。

**界面**
- 规则对话框的产品下拉最多取 100 个；规则列表范围列只显示编码；项目 / 站点下拉的分页未核对。
- 创建用户接口不支持填邮箱，只能创建后编辑；告警详情的 404 判断直接读 `error.response.status`。

**测试**
- e2e 场景 17 最坏情况强杀 6 轮，可能超过背景负载时长而失败（不会误判通过）。
- `PermissionCatalogTest` 对管理员与所有者的断言合在一起，失败时不易定位。
