# 分布式部署（三节点）设计

日期：2026-12-03　状态：已实现，2026-12-25 故障演练通过（所有者 2026-12-03 批准；代码与部署包已完成并通过静态校验，三机部署、演练与吞吐对比待资源空闲时进行，见 `docs/test-reports/2026-12-03-distributed-deployment.md`、`docs/handoffs/2026-12-03-distributed-deployment-drill.md`）

## 1. 意图

在 `deploy/` 下新增第三种部署形态 `deploy/distributed`，与独立部署、拆分部署并列。所有者有空闲机器时，可以照着它在三台主机上拉起一套 Conduit，亲自验证两件事：

1. **挂掉任意一台，业务照常**：设备能连上，数据持续入库，页面和 API 可用。失效那台上正在处理的消息可以晚到，但带 `id` 的可靠上报不得丢。
2. **加机器，吞吐能上去**：接入（EMQX）、transport、server 都能横向增加实例。容量按节点数另行实测，不沿用前两种形态的数字。

这是路线图 V0.8「分布式部署」的第一步：先用 Docker Compose 在三台普通虚拟机上落地，组件拓扑留给以后的 Kubernetes / Helm 沿用。

## 2. 目标、非目标与反目标

**目标**
- 三台主机用同一份编排文件，每台的 `.env` 只写本节点的身份与地址。
- 下列组件在任意一台失效后仍可用：EMQX、transport、server、web、PostgreSQL、Redis，以及对外入口。
- 数据重放任务的状态移出进程内存，任意 server 实例都能提交、查询、取消；执行它的实例宕机后，由其他实例接着执行。
- 修掉多实例下的另外两个问题：平台吞吐只统计单个进程；多个 server 同时首次启动时，创建管理员会撞上唯一约束。
- 带演练脚本：查看集群状态，按步骤停掉任意一台，核对现象。

**非目标**
- **InfluxDB 高可用**（所有者 2026-12-03 决定不管）。InfluxDB 只在节点 1 运行一个实例。它挂掉时入库暂停，数据在总线中积压，恢复后补写；积压超过总线 `MAXLEN`（100 万条）的部分会被截断，与现有形态相同。
- Kubernetes / Helm、自动伸缩、滚动升级编排、跨机房容灾（V0.8 后续）。
- 总线换成 Kafka、按设备分区归属（路线图第 2 节，另立项）。
- 观测栈、Mailpit、模拟器的高可用：它们只在节点 1 运行，挂了不影响业务链路。
- 从独立部署或拆分部署迁移数据：本包只做全新安装（设计者决定，见第 10 节）。
- 第 4 台起的「只跑 EMQX / transport / server」扩容节点：这次只做三节点；成员列表由 `.env` 给出，扩容节点作为后续（设计者决定）。
- 节点整机宕机后，那台上没有重连的设备的在线状态清理：EMQX 不会为整机宕机的节点发出下线事件，这些设备在 Redis 中会一直显示在线，直到它们重连或有新数据（设计者决定接受，README 写明；后果是对这类设备下发指令会报 NOT_SENT 或超时，不会误执行）。

**反目标**（技术上能跑、但算失败的情况）
- 切换后出现两个可写的 PostgreSQL 主库或两个 Redis 主库（脑裂）。
- Redis 主从切换后，transport 已回过 PUBACK 的上报消失（异步复制没传到从库）。
- 某个组件只能手工切换：除 InfluxDB 外，挂掉一台后不需要人工操作。
- 破坏独立部署与拆分部署：两个现有部署包的默认行为与配置不变。

## 3. 约束

- 只有三台本地 VM：主机 A（只能经 Docker API 操作，没有 SSH；常驻所有者的其他服务与拆分部署的 `conduit-emqx`）、主机 B（压测机）、主机 C（所有者的另一个高可用实验机）。部署包本身不写死任何主机，这三台只是首次试用的环境。
- 主机 A 上已有容器占用 5432、6379 等常见端口，所有对外端口都必须能在 `.env` 中改。
- 多数派：etcd、Redis 哨兵、EMQX 都要过半数存活才能选主，三台挂一台时仍有多数，挂两台时不保证可用（这是三节点的上限，写进 README）。
- 仓库公开：文档与示例不写 IP、主机名、口令。
- 三台主机须时钟同步（chrony / NTP）：在线状态按 EMQX 节点时钟比较 `eventTime >= since`，节点间时钟偏差会导致上下线误判。
- 现有约束照旧：会话上限（队列 5 万、信箱 10000、开启强杀、堆 256MB）、zone `transport`（单连接队列 6 万）、Java 镜像参数、InfluxDB 4g。

## 4. 方案对比（所有者 2026-12-03 选 A）

| 方案 | 做法 | 取舍 |
|---|---|---|
| **A. 每台一套 Compose（选定）** | 三台用同一份编排文件、各自 `docker compose up`；有状态组件靠自身复制（Patroni、Redis 哨兵、EMQX 集群）；入口为 HAProxy + keepalived 虚拟 IP | 与现有部署包一脉相承，经 Docker API 也能在主机 A 上操作；代价是每台都多跑 etcd、Patroni、哨兵、HAProxy、keepalived |
| B. Docker Swarm | 无状态服务交给 Swarm 调度 | 有状态组件仍要固定节点、自己复制，Swarm 的主要好处用不上；入口仍需虚拟 IP；不能复用 `extends` |
| C. k3s + Helm | 与路线图 V0.8 一致，有现成 operator | 主机 A 没有 SSH，装不了 k3s；比 A 重得多；留到真正做 V0.8 云原生时 |

## 5. 拓扑

每台主机运行同一组服务（节点 1 额外运行 InfluxDB、Mailpit、模拟器、观测栈）：

| 组件 | 每台 | 高可用方式 | 失效一台时 |
|---|---|---|---|
| keepalived | 1 | VRRP 单播，三台竞争一个虚拟 IP（VIP） | VIP 在约 3 秒内漂到另一台 |
| HAProxy | 1 | 每台都有，VIP 所在那台的生效 | 后端按健康检查剔除失效节点 |
| EMQX | 1 节点 | 三节点集群（静态发现） | 该节点上的设备断开，经 VIP 重连到其他节点 |
| transport | 1 | 身份池多活（已有） | 15 秒内由其他实例接手身份 |
| server | 1 | 无状态多活，消费组分摊 | 未 ack 的消息由其他实例认领 |
| web | 1 | 静态页面，HAProxy 分发 | 无影响 |
| etcd | 1 | 三成员 Raft | 仍有多数 |
| PostgreSQL + Patroni | 1 | 一主两从，同步复制，自动切换 | 主库失效时自动提升一个从库 |
| Redis + 哨兵 | 1 + 1 | 一主两从，三哨兵，quorum 2 | 主库失效时哨兵提升一个从库 |
| InfluxDB | 仅节点 1 | 无（非目标） | 节点 1 失效时入库暂停、积压、恢复后补写 |

**对外入口全部经 VIP**：
- 设备 MQTT：`VIP:1883` → HAProxy（TCP，最少连接）→ 三个 EMQX 的 `tcp:default`。
- 浏览器：`VIP:<WEB_PORT>` → HAProxy → 三个 web，web 的 `/api/` 再经 HAProxy 转到三个 server。现在 `conduit-ui/nginx.conf` 把上游写死为 `http://conduit-server:8080`，需改成由环境变量 `CONDUIT_API_UPSTREAM` 渲染（nginx 官方镜像的 templates 机制），缺省仍为 `http://conduit-server:8080`，独立部署与拆分部署不受影响。
- EMQX 鉴权回调：`CONDUIT_AUTH_URL=http://VIP:<API_PORT>` → HAProxy → 三个 server。本机 server 挂了，鉴权不受影响。

**集群内部连接**：
- transport 连**本机** EMQX 的内部监听器 `tcp:internal`（1884）。三个 transport 共同组成共享订阅组，EMQX 集群把上行分发到组内成员，跨节点转发由集群完成。
- server 与 transport 经 Redis 哨兵找主库（Spring `spring.data.redis.sentinel.*`）。
- server 连 PostgreSQL 用 JDBC 多主机地址 `jdbc:postgresql://n1:p,n2:p,n3:p/conduit?targetServerType=primary`，由驱动找出当前主库，不另经 HAProxy。
- server 写 InfluxDB 时连节点 1 的地址。

吞吐对比（1 节点对 3 节点）时，发压设备直连三个 EMQX 的地址、不经 VIP，避免测成 HAProxy 单机的上限；发压机不得同时是集群节点。

已知的吞吐限制：日常使用时所有设备流量都经过 VIP 所在那台的 HAProxy。TCP 转发开销小，试用时足够；需要更高吞吐时，设备改为配置三个 EMQX 地址（或 DNS 轮询），README 中说明。

## 6. 各组件的设计决定

### 6.1 EMQX 集群
- `cluster.discovery_strategy = static`，种子列表为三个节点名 `emqx@<节点地址>`，节点名由 `.env` 的本机地址拼出（替代现在固定的 `emqx@127.0.0.1`）。
- 节点间端口 4370（Erlang 分布式，ekka）与 5369（集群 RPC gen_rpc；本镜像 `rpc.port_discovery = manual`、`server_port = 5369`，2026-12-03 实测）在三台之间互通；dashboard、API key、鉴权链、zone `transport`、会话上限与现有 dev 模板一致（复用 `base.hocon.tpl` 的渲染方式，只改集群相关项）。
- 控制台口令仍以 `.env` 为准。
- **已知限制**：开源版的内存持久会话不跨节点复制。失效节点上的 transport 会话及其排队消息会丢失。带 `id` 的设备收不到回执会重发，不丢；不带 `id` 的设备会丢这一小段。这与「Broker 崩溃可能丢已确认消息」的既有结论一致，README 与报告都要写明。

### 6.2 transport
- 每台一个实例，K 仍默认 16，三个实例分到的身份数为 6 / 5 / 5。
- `EMQX_HOST` 指本机 EMQX；会话监控 `CONDUIT_TRANSPORT_MONITOR_BASE_URL` 也指本机 EMQX 的 REST API（只监控本实例持有的身份，集群 API 在任一节点上都能查到）。

### 6.3 Redis 与总线的「复制后再确认」
- 一主两从，三个哨兵 quorum 2，`appendfsync always` 保持不变。
- 主库设 `min-replicas-to-write 1`、`min-replicas-max-lag 10`：没有从库在线时拒绝写入，宁可报错也不在只剩主库时接收数据。拒绝的是一切写命令（身份租约、身份缓存、在线状态、最新值、死信都会报 `NOREPLICAS`），挂一台后剩下的从库若要全量同步，同步期间全平台写不进 Redis；因此设复制积压 `repl-backlog-size` 512mb 与从库输出缓冲 `1gb 512mb 120`（`.env` 可调），演练实测拒写窗口（终审修复）。
- **新增总线选项 `conduit.bus.replica-acks`**（默认 0，表示不等待，独立部署与拆分部署不受影响）。设为 1 时，`RedisStreamMessageBus` 每批 XADD 之后执行一次 `WAIT 1 <超时>`：确认至少 1 个从库收到才返回成功。transport 据此才回 PUBACK；没有确认时按写失败处理（不回 PUBACK，由 EMQX 重投）。超时默认 1 秒，可配置。
- 原因：Redis 复制是异步的。主库收下 XADD、尚未传给从库就宕机时，哨兵提升的新主库里没有这批消息，而 transport 已经回了 PUBACK，这批消息就会静默丢失。这是反目标第 2 条。
- 实现方式：在同一次 pipeline 的末尾追加 `WAIT`，与这批 XADD 走同一条连接，不增加往返；确认数不足时，这批已成功的条目一律按失败返回（EMQX 会重投，至多重复写入，符合至少一次）。单条发布（含下行流）同样经 pipeline 专用连接发 XADD + WAIT，不阻塞共享连接上的其他命令（实现时补充）。
- **已知语义**（实现时确认）：确认不足时这批消息其实已写入主库，transport 退避重试会再次 XADD；从库掉线期间流内可能出现重复条目。下游按设备 + ts 幂等覆盖，在线状态有 `since` 守护，不产生重复数据。
- 下行流（server 写 `conduit:stream:down`）同样遵守该选项。死信流、身份缓存、在线状态、最新值、身份租约不等待复制：丢失这些只会造成短暂的重复或重新计算，不丢遥测。
- 切换后的 `NOSCRIPT`：流水线每批先 `SCRIPT LOAD` 再 `EVALSHA`，新主库没有脚本缓存也能正常执行；transport 的租约脚本经 `DefaultRedisScript` 执行，会自动回退到 `EVAL`。实现时须用测试验证这两点。

### 6.3a 整机断电的失联检测（实现时补充）
- 整机断电时对端发不出 TCP RST，应用到失联主库的连接成为「黑洞」，在途请求会挂约 15 分钟，远超第 11 节的 30 秒标准。
- Redis：新增配置 `conduit.redis.dead-peer-timeout`（conduit-common，默认不启用，现有部署行为不变；分布式部署设 10s）。启用后每条 Lettuce 连接管道最前端加一个 Netty 处理器：自上次收到字节后首次写出起，超时仍未收到任何字节即关闭连接，Lettuce 自动重连并重新向哨兵查主库；另开 TCP keepalive。取值须明显大于最长阻塞读（1 秒）。没有用 epoll 的 `TCP_USER_TIMEOUT`，因为引入 netty epoll 会改变所有部署的默认传输。Redis 连接超时设 3s。
- JDBC：`connectTimeout=3&socketTimeout=60&tcpKeepAlive=true`；`socketTimeout` 同样作用于启动时的 Flyway，将来有超过 60 秒的迁移时需临时调大。

### 6.4 PostgreSQL（Patroni）
- 镜像：在 `postgres` 16 官方镜像上安装 Patroni（etcd3 客户端），放在 `deploy/distributed/docker/patroni.Dockerfile`，版本固定。
- `synchronous_mode: true`：至少一个同步从库确认后事务才提交，切换不丢已提交的数据（指令、用户、组织等）。三台挂一台时仍有一个同步从库。
- Flyway 迁移由先启动的 server 执行；Flyway 自带的 PostgreSQL advisory lock 保证不并发执行，无需额外处理。
- 应用只经 JDBC 多主机地址连主库；从库只做故障切换备用，不做读写分离（非目标）。
- 旧主库重新加入（实现时补充）：pg_rewind 沿用超级用户；开启 `remove_data_directory_on_rewind_failure` 与 `remove_data_directory_on_diverged_timelines`，rewind 失败或时间线分叉时自动删本机数据目录并从新主库重新克隆，无需人工操作。

### 6.5 server 的多实例修正
1. **数据重放任务存 PostgreSQL**（所有者要求）：
   - 新表 `telemetry_replay_job`（平台级，无 `tenant_id`）：id、from、to、状态（RUNNING / SUCCEEDED / FAILED / CANCELLED）、进度（与现有接口一致的 scanned / written / skipped / rejected 四个计数，以及已处理到的条目 id）、错误信息、创建者、`lease_owner`、`lease_until`、各时间戳。部分唯一索引保证同一时间只有一个 RUNNING。
   - 提交：插入 RUNNING 行，唯一索引冲突即 409，语义与现在相同。查询返回最近一次任务。取消：置 `cancel_requested`，状态保持 RUNNING，执行者在批间读到后把状态改为 CANCELLED 并停止（与现在的接口语义一致，也避免新旧两个任务重叠执行）；没有存活执行者时，下一个认领者读到该标志直接结束为 CANCELLED。
   - 执行：每个 server 实例每 2 秒尝试认领「RUNNING 且租约为空或已过期」的任务，用带条件的 UPDATE 抢租约（30 秒）。续期由执行者旁的独立心跳每 10 秒做一次，与批处理解耦：现有可恢复错误在一批内退避重试最长约 90 秒（如 InfluxDB 停机），期间租约不能过期，否则会出现两个执行者。计数与断点在每批成功后与续期一起写回；并从记录的当前条目 id 之后继续。实例宕机后，租约过期，其他实例接着执行。重放写入本来就是幂等的，重复处理一段不会造成重复数据。
   - 由于认领是周期性维护任务，按现有规则使用 `callAsSystemQuietly`（如需跨租户），确有认领或状态变化时记一行 INFO。
   - 接口与前端「系统管理 → 数据重放」不变。
2. **平台吞吐改为全集群口径**：各实例把自己的累计计数写入 Redis 的同一个 hash（每实例一个字段，按 Redis 服务端时钟剔除 30 秒未更新的字段，不扫描键空间），读取时汇总全部存活实例。只有一个实例时，速率与累计与现在相同；峰值改为存 Redis、保留 24 小时，进程重启不再归零（独立部署同样如此）。
3. **管理员初始化并发安全**：创建默认租户、租户管理员、平台管理员时遇到唯一约束冲突，改为重新读取，而不是启动失败。

**已知可接受的差异**：物模型缓存（Caffeine，60 秒）只在本实例内失效。修改物模型后，其他实例最多 60 秒才看到新定义，写进 README。

### 6.6 HAProxy 与 keepalived
- HAProxy 官方镜像，配置模板按 `.env` 渲染三个后端。健康检查：EMQX 走 TCP；server 走已有的 `/actuator/health/liveness`（`management.endpoint.health.probes.enabled` 已开启，只含应用自身存活，**不含 Redis 与数据库**）；web 走 HTTP 200。原因：现有 `/actuator/health` 包含 Redis 与数据库检查，Redis 切换的几秒里三个 server 会同时变 DOWN、被 HAProxy 全部摘掉，鉴权回调随之失败，正在重连的设备被拒。
- keepalived 以 `network_mode: host` 与 `NET_ADMIN` 运行，VRRP 单播（不依赖组播），对端为另外两台地址；检查本机 HAProxy 是否存活，不存活即降低优先级让出 VIP。VIP、网卡名、`virtual_router_id`、VRRP 口令都在 `.env` 中配置；主机上已有其他 keepalived（如主机 C 的实验）时，换一个 `virtual_router_id` 即可并存。

### 6.7 编排文件
- `deploy/distributed/docker-compose.yml`：项目名 `conduit-dist`，数据卷以此为前缀。**容器名统一改为 `conduit-dist-*` 前缀**（覆盖 `extends` 带来的固定名，如 `conduit-dist-emqx`、`conduit-dist-server`），以便与拆分部署的 `conduit-emqx` 等在同一台主机上并存（设计者决定；CLAUDE.md「容器名」一节补充这一例外）。
- 应用服务以 `extends` 复用 `deploy/standalone/docker-compose.yml` 的定义（镜像、内存上限、JVM 参数），只覆盖连接地址与依赖。
- 节点 1 专属的服务（InfluxDB、Mailpit、模拟器、观测栈）放在 profile `node1` 中，节点 1 启动时加 `--profile node1`。
- 所有端口经 `.env` 配置，避开主机 A 已占用的端口。`.env.example` 写清每个变量，不含真实地址与口令。

## 7. 演示与验证

- 演示数据沿用迁移 V4 / V7 / V12 与模拟器（只在节点 1 运行，设备经 VIP 接入）。
- `deploy/distributed/check.py`：经 Docker API 或本机 docker 读取并打印集群状态：VIP 在哪台、EMQX 集群成员、Patroni 主从与同步状态、Redis 哨兵认定的主库与从库数、各 transport 持有的身份数、各 server 健康状态、上行流积压。只读，不改动任何东西。
- `deploy/distributed/README.md` 的演练步骤：分别停掉节点 1、2、3（`docker compose stop` 或关闭 VM），每次核对：
  - VIP 漂移；设备重连成功；
  - 入库不中断（节点 1 失效时除外：InfluxDB 停，积压增长，恢复后回落）；
  - PostgreSQL / Redis 主库失效时自动切换，API 可用；
  - 用 `ladder.py` 跑带 `id` 的设备时计数守恒。
  恢复后，该节点自动作为从库或集群成员重新加入。
- 加机器验证：三节点对比单节点（只开节点 1 的 EMQX / transport / server）的无损吞吐，按现有压测方法与计数守恒判据执行，结果写入 `docs/test-reports/`。这一步需要整段空闲资源，由所有者安排时间。
- 代码改动（6.3、6.5）按 TDD：单元测试加 Testcontainers 集成测试，其中至少包括：
  - Redis 主从加哨兵下，`replica-acks=1` 时 XADD 后主库宕机，消息仍在；
  - 两个重放执行者竞争同一任务，只有一个能拿到租约；
  - 租约过期后，任务由另一执行者从断点继续；
  - 两个 server 同时初始化管理员，都能启动成功。

## 8. 架构同步

需更新：`README.md` 部署形态与架构说明、`docs/images/architecture.svg`（标注分布式形态的拓扑或新增一张分布式部署图；实施时选择新增 `docs/images/distributed-deployment.svg`，`architecture.svg` 描述的逻辑数据流不变）、`CLAUDE.md` 1.2「部署形态」与第 4 节决定记录、`docs/roadmap-saas.md` V0.8（分布式部署已落地 Compose 版、InfluxDB 高可用不做）。模块依赖图不变。

## 9. 留给实现者的事

- Patroni、etcd、HAProxy、keepalived 的具体版本（选当前稳定版并固定）。
- EMQX 集群相关的具体配置键名，以 5.10.5 文档为准（2026-12-25 起本包改用 5.8.9，这些键名在 5.8.9 上同样有效）。
- `check.py` 的输出格式。
- 重放认领轮询的具体实现位置（复用现有守护线程模式，不启用全局 `@EnableScheduling`）。

## 10. 设计者的决定（审阅时请核对）

经实现视角审阅后，以下各点由设计者决定，已写入上文：
1. 只做全新安装，不做从现有部署迁移数据。
2. 这次只做三节点；第 4 台起的扩容节点作为后续。
3. 节点整机宕机后，未重连设备的在线状态不清理，README 写明；三台时钟同步列为前提。
4. 容器名改用 `conduit-dist-*` 前缀，可与其他部署包同机并存。
5. 重放任务的租约由独立心跳续期，四个计数入表，接口不变。
6. web 的 API 上游改为环境变量渲染，缺省值不变。
7. HAProxy 对 server 的健康检查用不含 Redis 与数据库的 liveness 组。
8. 吞吐对比时设备直连三个 EMQX，发压机不当集群节点。
9. 节点 1（InfluxDB 与演示服务所在）用哪台、哪台当发压机、主机 A / C 上的其他服务停不停，都在试用时按当时资源定，部署包不写死。

## 11. 演练的通过标准

所有者 2026-12-03 批准。停掉任意一台（`docker compose stop` 或关闭 VM）时，逐项判定：

| 项目 | 通过标准 |
|---|---|
| VIP 漂移 | 5 秒内漂到另一台，入口可访问 |
| PostgreSQL / Redis 主库失效 | 30 秒内自动切换完成，无需人工操作；API 恢复可写 |
| 设备重连 | 失效节点上的设备 60 秒内经 VIP 重连成功 |
| 带 `id` 的设备 | 零丢失（计数守恒） |
| 不带 `id` 的设备 | 允许丢失失效节点上排队的消息，报告如实记录条数 |
| 节点 1 失效 | 入库暂停、积压增长；节点恢复后积压回落、计数守恒（带 `id` 的设备） |
| 恢复 | 节点重新加入集群（EMQX 成员、Patroni 从库、Redis 从库）无需人工操作 |

哨兵 `down-after-milliseconds`、Patroni `ttl` / `loop_wait`、keepalived 检测间隔与 HAProxy 健康检查频率按上表时限取值。
