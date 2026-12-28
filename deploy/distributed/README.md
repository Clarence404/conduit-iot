# 分布式部署：三节点高可用

三台主机运行同一份编排，每台的 `.env` 只有「本节点」三项不同。除 InfluxDB 外，任意一台失效后不需要人工操作即可继续服务。
设计与通过标准见 `docs/superpowers/specs/2026-12-03-conduit-distributed-deployment-design.md`（第 5、11 节）。

> 状态：2026-12-25 完成首次三机故障演练（正常停止与断电各三轮），见 `docs/test-reports/2026-12-25-distributed-drill.md`。缺省镜像为开源的 EMQX 5.8.9（演练所用），与其他部署包的 5.10.5 不同，原因见第 2 节「EMQX 版本」。

## 1. 组件与拓扑

每台主机运行同一组服务；节点 1 额外运行 InfluxDB、Mailpit、模拟器与看板（`--profile node1`）；指标与[运维告警](../monitoring/README.md)在节点 1、2 各运行一套（节点 2 加 `--profile monitor`），坏掉一台时另一台照常发邮件。

| 组件 | 每台 | 高可用方式 | 失效一台时 |
|---|---|---|---|
| keepalived | 1 | VRRP 单播，三台竞争一个虚拟 IP（VIP） | VIP 在约 3 秒内漂到另一台 |
| HAProxy | 1 | 每台都有，VIP 所在那台的生效 | 后端按健康检查剔除失效节点 |
| EMQX | 1 节点 | 三节点集群（静态发现） | 该节点上的设备断开，经 VIP 重连到其他节点 |
| transport | 1 | 身份池多活 | 15 秒内由其他实例接手身份 |
| server | 1 | 无状态多活，消费组分摊 | 未 ack 的消息由其他实例认领 |
| web | 1 | 静态页面，HAProxy 分发 | 无影响 |
| etcd | 1 | 三成员 Raft | 仍有多数 |
| PostgreSQL + Patroni | 1 | 一主两从，同步复制，自动切换 | 主库失效时自动提升一个从库 |
| Redis + 哨兵 | 1 + 1 | 一主两从，三哨兵，quorum 2 | 主库失效时哨兵提升一个从库 |
| InfluxDB | 仅节点 1 | 无（非目标） | 节点 1 失效时入库暂停、积压、恢复后补写 |

对外入口全部经 VIP：设备 MQTT `VIP:1883`（HAProxy TCP，最少连接，转发到三个 EMQX）；浏览器 `VIP:8090`；REST API 与 EMQX 鉴权回调 `VIP:8091`。
应用连 PostgreSQL 用 JDBC 多主机地址（`targetServerType=primary`，不经 HAProxy），连 Redis 经哨兵，写 InfluxDB 连节点 1。

基础组件用 host 网络（集群协议要求对端看到真实地址），应用三件用桥接网络、端口只发布到本机节点地址。
容器名全部 `conduit-dist-*`，数据卷 `conduit-dist_*`，项目名 `conduit-dist`：可与独立部署 / 拆分部署包同机并存（端口须错开，见第 7 节）。

## 2. 前提

- **三台主机时钟同步**（chrony / NTP）。在线状态按 EMQX 节点时钟比较事件时间，偏差会导致上下线误判。
- **每台的主机名写进自己的 `/etc/hosts`**（如 `127.0.1.1 <主机名>`）。容器里解析不了主机名时，EMQX 启动与每条命令都要等十几秒超时。
- Docker Compose **≥ 2.24.4**（编排使用 `!override` / `!reset`）。
- 三台在同一二层网段，VIP 与三台节点地址同网段、VIP 未被占用。VRRP 单播不需要组播，但 VRRP 报文本身是 IP 协议 112，需要放行。
- 三台都有完整的 `deploy/` 目录（`deploy/package.sh` 打的包或仓库检出）；`BUILD_FROM=prebuilt` 时还需要 `deploy/standalone/artifacts/`。
- Patroni 与 keepalived 镜像在本机构建（`docker/` 下的 Dockerfile），需要能访问 apt / PyPI / Alpine 源；无外网时在有网的机器上构建后 `docker save | docker load` 搬过去。

### 节点间端口（防火墙放行清单）

下表端口都在三台节点之间互通即可，**除第一组外都不要对节点以外的主机开放**。端口号为 `.env` 缺省值，改了 `.env` 就按新值放行。

| 端口 | 用途 | 对谁开放 |
|---|---|---|
| `DIST_MQTT_PORT` 1883、`DIST_WEB_PORT` 8090、`DIST_API_PORT` 8091 | HAProxy 在 VIP 上的入口：设备、浏览器、API | 设备与使用者所在网段（8091 还要让三台节点自己能访问：EMQX 鉴权回调经它） |
| `EMQX_NODE_MQTT_PORT` 21883 | HAProxy 转发到各节点 EMQX 的设备监听器 | 三台节点；吞吐对比时还要对发压机开放 |
| `EMQX_NODE_INTERNAL_PORT` 21884 | transport 连本机 EMQX 的内部监听器（server 会拒绝设备连它，仍应只对本机与节点开放） | 三台节点 |
| **4370** | EMQX 集群：Erlang 分布式 | 三台节点 |
| **5369** | EMQX 集群：节点间 RPC | 三台节点 |
| `EMQX_NODE_DASHBOARD_PORT` 28083 | EMQX 控制台 / REST API（transport 会话监控、Prometheus） | 三台节点；管理员浏览器按需 |
| `SERVER_NODE_PORT` 28091、`WEB_NODE_PORT` 28090 | 各节点 server、web（HAProxy 后端） | 三台节点 |
| `TRANSPORT_NODE_PORT` 28081 | transport 的 actuator 指标（匿名） | 节点 1、2（Prometheus）与节点本机 |
| `PG_PORT` 15432 | PostgreSQL（server 的 JDBC、Patroni 复制） | 三台节点 |
| `PATRONI_PORT` 18008 | Patroni REST API（健康检查、切换） | 三台节点 |
| `ETCD_CLIENT_PORT` 12379、`ETCD_PEER_PORT` 12380 | etcd 客户端与成员互联 | 三台节点 |
| `REDIS_PORT` 16379、`SENTINEL_PORT` 26379 | Redis 与哨兵 | 三台节点 |
| **IP 协议 112（VRRP）** | keepalived 单播通告 | 三台节点之间 |
| 节点 1：`INFLUX_PORT` 28181、`MAILPIT_SMTP_PORT` 21025 | InfluxDB、演示邮件 SMTP | 三台节点 |
| `NODE_EXPORTER_PORT` 29100 | 机器指标（匿名） | 节点 1、2（Prometheus） |
| 节点 1、2：`ALERTMANAGER_PORT` 29093（TCP）、`ALERTMANAGER_CLUSTER_PORT` 29094（TCP 与 UDP） | 运维告警发送与互相去重 | 节点 1、2 |
| 节点 1：`MAILPIT_PORT` 28025、`GRAFANA_PORT` 23000 | Mailpit 与 Grafana 控制台 | 使用者 |

`HAPROXY_STATS_PORT` 28404 与 `PROMETHEUS_PORT` 29090 只绑本机回环，不需要放行。

> **安全边界提醒**：Redis、哨兵、etcd 都没有口令也没有 TLS，PostgreSQL 的 `pg_hba` 对来源不设限（靠 SCRAM 口令），transport 的 actuator 端口匿名。
> 它们的安全**完全依赖三台主机各自的防火墙**：只放行另外两台节点（以及上表注明的使用者网段）。
> 4370 / 5369 也只能对三台开放：知道 `EMQX_NODE_COOKIE` 的人可以加入集群并在节点上执行任意代码。

### EMQX 版本

缺省用 Apache 2.0 的开源版 `emqx/emqx:5.8.9`。**5.9 及以上版本没有商业许可不能组成集群**：节点一加入就报 `SINGLE_NODE_LICENSE` 并退出、反复重启（2026-12-25 演练实测）。

- 5.8 的 API 密钥只有管理员角色，`EMQX_API_KEY_ROLE` 因此缺省为 `administrator`；这对密钥能修改 EMQX 配置，只交给 transport 与 Prometheus。
- 已购买商业许可、想用 5.9+ 时：在三台配置许可证，改 `EMQX_IMAGE`，并把 `EMQX_API_KEY_ROLE` 设为 `viewer`。

正常交接与故障场景在 5.8.9 上的验证见仓库 `docs/test-reports/2026-12-25-emqx-589-handover.md`。

## 3. 首次安装

三台各自执行，**先节点 1，再节点 2、3**。

```bash
cd deploy/distributed
cp .env.example .env
```

编辑 `.env`：

- 本节点三项，三台各不相同：`NODE_ID`（1 / 2 / 3）、`NODE_ADDR`（等于下面对应的 `NODE<ID>_ADDR`，启动时校验）、`NODE_PRIORITY`（缺省 110 / 100 / 90；任意两台差值须小于 30）。
- 其余所有值三台**必须完全相同**，尤其是 `CONDUIT_JWT_SECRET`（不一致则 server 之间互不认令牌）、`EMQX_NODE_COOKIE`（不一致则 EMQX 无法组网）、各类口令。
- 登录账号 `admin`、`sysadmin` 的演示缺省口令为 `123456`，对外使用须改。
- 必改项：`NODE1_ADDR` ~ `NODE3_ADDR`、`VIP`、`VIP_INTERFACE`（实际网卡名；三台网卡名不同时各按各台填）、`VRRP_PASSWORD`（只用字母与数字，只有前 8 位有效），以及全部标注「必须改」的口令。

启动：

```bash
# 节点 1（含 InfluxDB、Mailpit、模拟器、看板与运维告警）
docker compose --profile node1 up -d --build
# 等节点 1 的 etcd、PostgreSQL 主库、Redis 主库起来后，再在节点 2（含第二套运维告警）：
docker compose --profile monitor up -d --build
# 节点 3：
docker compose up -d --build
```

首次安装时的预期现象（不是故障）：

- `conduit-dist-server` 会在 Patroni 完成首次初始化前反复重启，直到主库可用；节点 2、3 的 PostgreSQL 先克隆主库再就绪（数十秒到数分钟）。
- Redis 节点 2、3 以 `replicaof` 节点 1 启动；哨兵配置只在首次启动时渲染（见第 6 节「配置渲染」）。
- 节点 1 的模拟器要等 server 健康后才开始建设备、连 VIP；VIP 持有者尚未稳定时它会重试。

验证：在每台上运行 `python check.py --env .env`（见下节），期望：

- VIP 只在一台上显示「本机持有」；
- EMQX `running_nodes` 为 3；
- Patroni 一个 Leader、两个 Sync Standby / Replica；
- 哨兵从库 2 个、已知哨兵 3 个；
- transport 身份全部被持有（K = 16 时三个实例为 6 / 5 / 5）；
- HAProxy 三组后端全部 UP。

然后浏览器访问 `http://<VIP>:8090`，用 `.env` 中的管理员账号登录；节点 1 的模拟器启动后设备页应出现在线设备。

## 4. 状态脚本 `check.py`

```bash
python check.py --env .env                              # 在本节点上执行
python check.py --env .env --docker-host ssh://user@192.0.2.12      # 经 SSH 查另一台（推荐）
python check.py --env .env --docker-host tcp://192.0.2.12:2375   # 经 Docker TCP API 查另一台（没有 SSH 的主机）
```

> 警告：不带 TLS 认证的 Docker TCP API（2375）等于把宿主机 root 权限交给能连上该端口的任何人。只在可信的实验网络里用，优先用 `ssh://`。

只读，只用 Python 标准库与本机 `docker` CLI，不读取也不打印口令。输出七项：

1. 本机是否持有 VIP，以及 keepalived 最近一次状态切换；
2. EMQX `cluster status` 成员；
3. `patronictl list`：主从、同步状态、延迟；
4. 哨兵认定的 Redis 主库、从库数与健康度、已知哨兵数；
5. `conduit:transport:id:*` 身份租约按持有实例统计，对照身份池大小 K；
6. HAProxy 各后端 UP / DOWN 与当前连接数；
7. 上行总线布局（epoch、流数 S、切换与封口状态），全部上行流（`conduit:stream:up:e{epoch}:{i}`，切换中含上一 epoch 的流或升级前的旧单流 `conduit:stream:up`）的长度合计与消费组 `conduit-server` 的 pending / lag 合计，并列出积压最多的几条流。

某一项取不到（容器没起、命令失败）时会打印原因并继续；有取不到的项或发现异常时退出码为 1。**本节点挂了时，请到另一台上运行**。`python check.py --self-test` 只跑解析函数自检（含 EMQX 真实输出样例与上行流批量输出），不访问 Docker。

## 5. 演练

> 前提：第 3 节验证全部正常，节点 1 的模拟器在线。**演练期间不要同时做别的变更**；每一轮结束并确认恢复后再做下一轮。
> 脚本：压测脚本 `docs/script/loadtest/ladder.py`（配置见同目录 `config.example.json`，用法见 README）。本演练设备要**经 VIP** 接入（`mqtt_host` 填 VIP、端口 `DIST_MQTT_PORT`），才能验证重连；吞吐对比才是直连各节点。

### 5.0 准备

1. 在**一台不属于集群的机器**上运行带 `id` 的设备负载（发压机不得是集群节点）。例如 1,000 台、每秒 1 条、一半设备带 `id`：
   `python ladder.py run --plan 1000 --hold 600 --id-ratio 0.5`（`config.json` 中 `mqtt_host` 指向 VIP，其余参数见 `docs/script/loadtest/README.md`）。
   这样既能看「设备重连」，又能用计数守恒核对「带 `id` 的设备零丢失」。
2. 另开终端，在**未被停止的节点**上循环观察：`watch -n 2 python check.py --env .env`。
3. 记录起始时刻，后面所有时限从「执行停止命令」起算。

### 5.1 轮次

对节点 1、节点 2、节点 3 各做一轮，每轮分两种停法：

- **A. `docker compose stop`**：在该节点上 `docker compose --profile node1 stop`（节点 1）或 `docker compose stop`（节点 2、3）。这是「进程正常退出」，各组件会主动让位。
- **B. 关闭 VM（断电）**：在虚拟化管理界面**直接关闭电源**，不要在 VM 内执行 `shutdown`。这才是真正的失联：内核来不及发 TCP RST，对端只能靠超时发现，是最严苛的场景，也是 `conduit.redis.dead-peer-timeout` 与 JDBC 超时参数存在的原因（见第 6 节）。

每一轮的步骤：

1. 执行停止（A 或 B）。
2. 在存活节点上观察（check.py 与日志），按下表逐项记录**实际耗时**：
   - VIP：`docker logs --tail 50 conduit-dist-keepalived` 看 `Entering MASTER STATE` 的时刻；另一台上 `check.py` 第 1 项变为「本机持有」；`curl -s -o /dev/null -w '%{http_code}\n' http://<VIP>:8091/actuator/health/liveness` 返回 200。
   - PostgreSQL：`check.py` 第 3 项出现新的 Leader（如果停的恰是主库），`curl http://<存活节点>:18008/cluster` 可看 Patroni 视角；用 `POST /api/v1/...` 任一写接口（如创建后删除一个测试产品）确认 API 可写。
   - Redis：`check.py` 第 4 项主库地址变化（如果停的恰是主库）；确认 server 与 transport 日志在切换后恢复（`docker logs --since 2m conduit-dist-server | grep -i -E "redis|reconnect"`）。
   - EMQX：第 2 项 `running_nodes` 降到 2。**记录从停止到成员列表更新的时间**：EMQX 判定对端失联取决于 Erlang 分布式的心跳（`dist_net_ticktime`，缺省约 60 秒量级），B 轮里这可能明显慢于其他组件。
   - 设备重连：发压端输出的掉线 / 重连数，失效节点上的设备应在 60 秒内全部重连。
   - transport：第 5 项身份被存活实例接手（租约 TTL 15 秒），全部 K 个身份重新被持有。
   - HAProxy：第 6 项失效节点的三组后端变为 DOWN。
3. EMQX 判定断电节点失联的时长由 `.env` 的 `EMQX_NODE_NET_TICKTIME` 决定（缺省 15 秒，实测约 20 秒判定；EMQX 自身缺省 2 分钟）。三台须一致，改动后一起重启；过小会在网络抖动时误判。
4. 保持节点停止至少 2 分钟（让积压与切换完全稳定），记录发压端守恒结果。
   **加做一步（Redis 全量同步窗口）**：节点仍停着时，在存活节点中**当前是从库**的那台执行 `docker restart conduit-dist-redis`，迫使它重新同步。观察并记录：从库日志里是 `partial resynchronization accepted`（增量，积压够用）还是 `Full resync`（全量）；全量同步期间主库因 `min-replicas-to-write 1` 拒绝**一切写入**（`NOREPLICAS`），server / transport 日志出现写失败、transport 丢掉身份并在同步完成后重新抢回。记录拒写窗口时长（从库重启到 `check.py` 第 4 项从库数恢复为 1、transport 身份全部重新被持有）与守恒结果；窗口过长时按第 6 节「Redis 复制」调大积压与输出缓冲。
5. 恢复：A 轮 `docker compose [--profile node1] start`（或 `up -d`）；B 轮开机后确认 Docker 已启动、容器按 `restart: unless-stopped` 自启，没起来则 `docker compose up -d`。
6. 恢复后观察（**无需人工操作**即应满足）：EMQX 成员回到 3、Patroni 该节点回到 Replica / Sync Standby、哨兵从库回到 2、HAProxy 后端回 UP。恢复后的高优先级节点会把 VIP 抢回（见第 6 节），设备经 VIP 再重连一次，属预期。

### 5.2 通过标准（逐项判定，时限从执行停止起算）

| 项目 | 通过标准 |
|---|---|
| VIP 漂移 | 5 秒内漂到另一台，入口可访问 |
| PostgreSQL / Redis 主库失效 | 30 秒内自动切换完成，无需人工操作；API 恢复可写 |
| 设备重连 | 失效节点上的设备 60 秒内经 VIP 重连成功 |
| 带 `id` 的设备 | 零丢失（计数守恒） |
| 不带 `id` 的设备 | 允许丢失失效节点上排队的消息，报告如实记录条数 |
| 节点 1 失效 | 入库暂停、积压增长；节点恢复后积压回落、计数守恒（带 `id` 的设备） |
| 恢复 | 节点重新加入集群（EMQX 成员、Patroni 从库、Redis 从库）无需人工操作 |
| 重启存活从库 | 如实记录拒写窗口与是否全量同步；带 `id` 的设备零丢失（窗口内 transport 不回 PUBACK，设备与 EMQX 重发） |

节点 1 失效时 InfluxDB 停：`check.py` 第 7 项 pending / lag 持续增长，节点 1 恢复后回落。积压超过总线 `MAXLEN`（100 万条）的部分会被截断，所以停机时长要与发压速率相配。

### 5.3 记录

演练结果写入 `docs/test-reports/YYYY-MM-DD-distributed-drill.md`：代码版本、环境、每一轮实际耗时（含 EMQX 判定时间、各组件切换时间）、守恒结果、失败与无效尝试，按 `CLAUDE.md` 的测试报告规范；没做的项不得写成通过。

## 6. 已知限制与运维要点

**可用性边界**
- 多数派：etcd、哨兵、EMQX 都要过半数存活才能选主，挂一台仍可用，**挂两台不保证可用**（三节点的上限）。
- InfluxDB 只在节点 1，没有高可用。节点 1 失效期间入库暂停、数据积压在 Redis 各上行流，恢复后补写；**若是断电，最后几秒（实测 6～12 秒）InfluxDB 已答复但未落盘的数据会丢，请在「系统管理 → 数据重放」重放断电前后几分钟补回**；超出 `MAXLEN` 的部分被截断。
- 自动备份只在节点 1 运行（容器 `conduit-dist-backup`），数据库自动连当前主库；节点 1 停机期间没有新备份。**复制不能代替备份**：误删会同步到三台。正式环境必须把 `BACKUP_DIR` 指到另一块盘；恢复前要停掉另外两台的 server 与 transport，见 [`../backup/README.md`](../backup/README.md)。
- 所有设备流量都经 VIP 所在那台的 HAProxy。TCP 转发开销小，试用足够；需要更高吞吐时，设备改为配置三个 EMQX 地址（或 DNS 轮询）。
- 经 HAProxy 的设备连接，EMQX 看到的客户端地址是 HAProxy 所在节点的地址，在线状态里的 `clientIp` 也是它（没有启用 PROXY protocol，因为吞吐对比要求设备能直连 EMQX 监听器）。
- 设备 keepalive 必须小于 10 分钟：HAProxy MQTT 空闲上限 15 分钟。

**OTA 固件升级（V0.4-C）**
- **`CONDUIT_OTA_DOWNLOAD_BASE_URL`** 是写进升级通知的下载地址前缀，必须是**设备能访问到的 web 入口**（如 `http://<主机>:8090`），下载地址为它 + `/api/v1/ota/download/<升级 id>`。分布式部署应设为 VIP 上的 web 入口（`http://<VIP>:<DIST_WEB_PORT>`），任一台 server 都能从 PostgreSQL 读出固件。**部署包不兜底**：未设置时发起升级返回 503 `OTA_NOT_CONFIGURED`，批量升级在创建与预览时同样返回 503（不建任务）；若任务创建后去掉了该配置，之后开始的设备记 FAILED(`OTA_NOT_CONFIGURED`)。演示模拟器在容器内经 `http://conduit-web` 下载，但发起升级同样需要设置此值。
- 固件包上传经 web 镜像的 nginx（该路径 `client_max_body_size 70m`、关闭请求缓冲），server 侧上限 64 MiB；固件文件存 PostgreSQL，备份体积随之增大。
- **先升级 transport，再升级 server**：滚动期间旧 transport 对不认识的 OTA 下行条目记 ERROR 后 ack 跳过，旧 server 把 `up/ota` 按 `MALFORMED_ENVELOPE` 进死信，只影响升级窗口内发起的升级（2 分钟后记为结果未知，重新发起即可）。全部 server 升级完成之前不要发起升级或创建批量升级任务。
- 回滚到 V18 之前的 server：先取消全部进行中的升级；一旦创建过批量升级任务（`UPGRADE_FIRMWARE`）不得回滚（旧版不认识该类型）。
- 下载经 VIP 所在节点的 HAProxy 转发；大量设备同时下载大固件的带宽未测。

**按设备分区与规则运行时（V0.5-A）**
- 上行总线按设备分成 S 条流 `conduit:stream:up:e{epoch}:{i}`（起步 16，可在「系统管理 → 规则引擎」翻倍扩容）；三台 server 都运行规则运行时，按 PostgreSQL 中的流租约分摊各流，某台失效后约 30 秒内由其他 server 接手。Redis `maxmemory` 无需调整：全部流的 `MAXLEN` 合计仍为 100 万条。
- **升级顺序：先三台 server，再三台 transport**（与 V0.4 各版本相反）。逐台执行 `docker compose up -d --build --no-deps conduit-server`，三台都健康后再逐台 `docker compose up -d --build --no-deps conduit-transport`，最后 `docker compose [--profile node1] up -d --build`。新 server 执行 Flyway V21，因旧单流存在而把布局初始化为 `epoch=1, S=16, prevEpoch=0`，入库同时读旧单流与新流；旧 transport 继续写旧单流，新 transport 每 2 秒读布局、改写新流，新旧可以混跑。全部存活 transport 都切换且满 30 秒后旧单流封口，入库确认完毕再过 24 小时自动删除（`check.py` 第 7 项可看封口状态）。
- 先升级了 transport 也不丢数据：没有布局时它继续写旧单流（每分钟一条 WARN）。
- 新 transport 每轮先读布局再做身份分配：第一次读布局成功（读到布局，或确认还没有布局）之前不抢 MQTT 身份，此时的写入失败、不回 PUBACK（每分钟一条 WARN），EMQX 会话里的积压留到读到布局之后再接手；读不到布局（如 Redis 不可用）时该实例不接管任何身份。
- **旧单流封口之后，不得再启动 V0.5-A 之前的 transport 镜像**：旧版只写旧单流 `conduit:stream:up`，封口后没有 server 读它，写入的消息被 PUBACK 后静默丢失。需要回到旧版时按下面「回滚」整体进行。
- `.env` 的 `CONDUIT_RULES_RUNTIME_ENABLED`（缺省 `true`）可关闭某台 server 的规则运行时（不领流，入库与接口照常）。
- **回滚**（只能在旧单流尚未删除时）：停三台 transport → 等全部上行流的入库积压为 0（`check.py` 第 7 项显示「入库已排空：是」；有「lag 未知」的流不算排空，按提示比较 last-delivered-id 与 last-generated-id）→ 回滚三台 server → 回滚 transport → 在 Redis 主库删除 `conduit:bus:layout*`（布局与切换 / 封口记录）。之后再次升级前必须清空 V21 的规则运行时表（`rule_runtime_member`、`rule_stream_lease`、`rule_stream_checkpoint`、`rule_slot_state`、`rule_runtime_probe_effect`）与残留的新流，否则运行时会从过期存档续读、可能报一次 `gap`。完整说明见 `deploy/standalone/UPGRADING.md`「升级到按设备分区」与 spec 第 9 节。
- 观测：redis-exporter 改为按模式检查 `conduit:stream:up:*`（另单独检查旧单流与死信流），Grafana「Redis 总线」面板按全部流求和并可按流展开。

**配置迁移（V0.7-C，2026-12-25）**
- 只改 server、web 与 HAProxy（导入路径的等待时间放宽到 300 秒），没有数据库迁移。逐台升级 server，再逐台升级 web，最后逐台重建 HAProxy。
- 回滚见 `deploy/standalone/UPGRADING.md`「升级到配置迁移」。

**数据转发（V0.7-B 第二批，2026-12-25）**
- 只改 server 与 web（Flyway V36 三张表）。逐台升级 server，三台都健康后再逐台升级 web，命令同下；新增可选变量 `CONDUIT_FORWARD_MAX_BACKLOG`（三台写成一样）。三台 server 都升级完再新建转发。
- 积压存 PostgreSQL 主库并同步复制到从库，磁盘按「转发数 × 上限」在每台预留。
- 回滚前先停用全部转发，见 `deploy/standalone/UPGRADING.md`「升级到数据转发」。

**数据推送（V0.7-B 第一批，2026-12-24）**
- 只改 server 与 web（Flyway V35：两张表与告警时间线触发器）。逐台升级 server，三台都健康后再逐台升级 web，命令同下；新增可选变量 `CONDUIT_PUSH_ALLOWED_NETWORKS`（三台写成一样），HAProxy 不改。
- 三台 server 共同发送，同一条由一台认领；请求从当时认领的那台主机发出，对方按来源 IP 放行时须写三台的出口地址。
- 回滚前先停用全部推送，见 `deploy/standalone/UPGRADING.md`「升级到数据推送」。

**国际化 B：告警说明、邮件、报表与接入文档（2026-12-24）**
- 只改 server 与 web（Flyway V34 加宽一列、加一个可空列）。逐台升级 server，三台都健康后再逐台升级 web，命令同下；不新增部署变量，HAProxy 不改。
- 滚动升级期间旧 server 发的邮件与报表仍是中文；回滚不需要处理数据。完整说明见 `deploy/standalone/UPGRADING.md`「升级到国际化 B」。

**平台密钥（V0.7-A 补充，2026-12-24）**
- 只改 server 与 web（Flyway V33 两张新表，无演示数据）。逐台升级 server，三台都健康后再逐台升级 web，命令同下；不新增部署变量，HAProxy 不改。
- 三台 server 全部升级完成之前不要发放平台密钥（旧版一律 401）。回滚后平台密钥失效，表留在库中。完整说明见 `deploy/standalone/UPGRADING.md`「升级到平台密钥」。

**国际化 A：界面与报错（2026-12-23）**
- 只改 server 与 web（Flyway V32 只给 `app_user` 加一列 `locale`，无演示数据）。逐台 `docker compose up -d --build --no-deps conduit-server`，三台都健康后再逐台 `docker compose up -d --build --no-deps conduit-web`；server 与 web 一起升级。不新增部署变量，HAProxy 与 nginx 不改（`Accept-Language` 原样透传）。
- 行为变化：每个错误响应都带 `code`；`detail` 随请求头 `Accept-Language`（首选英文时英文，其余中文）；Spring MVC 校验 / 解析错误改为 400 `INVALID_REQUEST`（带 `path`、中文 `detail`），不合法的分页参数由 500 改为 400；problem 内容类型带 `charset=UTF-8`。滚动升级期间经 HAProxy 分到旧 server 的请求仍按旧行为返回（中文、部分无码），三台升级完再验收英文界面。
- 回滚：逐台回滚 server 与 web，`locale` 列留在库中不再使用。完整说明见 `deploy/standalone/UPGRADING.md`「升级到国际化 A」。

**开放 API（V0.7-A）**
- 只改 server 与 web（Flyway V31 只含表结构 `api_key`、`api_call_log`，无演示种子）。逐台 `docker compose up -d --build --no-deps conduit-server`，三台都健康后再逐台 `docker compose up -d --build --no-deps conduit-web`；server 与 web 一起升级（新页面依赖新接口）。HAProxy 与 nginx 不改（原样透传 `Authorization`）。
- 新增可选变量 `CONDUIT_API_TENANT_RATE_LIMIT`（同一租户全部密钥合计的每秒请求数，缺省 200）；限流计数在 Redis（经哨兵连主库），三台共享。限流脚本在 Lua 内取 Redis `TIME` 拼键，只适用于非 Cluster 的 Redis，本包的主从 + 哨兵满足。
- **安全提示：VIP 入口对公网暴露时必须在前面配置 TLS**，API 密钥经请求头明文传输。调用记录中的来源 IP 是 HAProxy 所在节点的地址。接入说明见 `docs/open-api.md`。
- **三台 server 都升级完成之前不要发放密钥**：旧 server 把 `Bearer cdk_…` 当 JWT 解析失败、返回 401，经 HAProxy 分到旧实例的调用会间歇 401。
- 回滚到 V0.7-A 之前的 server：逐台回滚 server 与 web，两张表与数据留在库中不再使用，已发放的密钥失效（401）。自定义角色若勾选过 `apikey.manage`，旧版界面编辑这类角色会 400；要在旧版编辑，先在 **Patroni 主库**删除这些行（重新升级后需重新勾选）：
  ```bash
  echo "delete from role_permission where permission_code = 'apikey.manage';" \
    | docker exec -i conduit-dist-postgres sh -c 'psql -h /var/run/postgresql -p "$PG_PORT" -U "$POSTGRES_USER" "$POSTGRES_DB"'
  ```
  完整说明见 `deploy/standalone/UPGRADING.md`「升级到开放 API」与 spec 第 13 节。

**报表计划（V0.6-C）**
- 只改 server 与 web（Flyway V29 只含表结构，V30 为演示租户的三条停用计划）。逐台 `docker compose up -d --build --no-deps conduit-server`，三台都健康后再逐台 `docker compose up -d --build --no-deps conduit-web`；server 与 web 一起升级（新菜单依赖新接口）。
- 不新增部署变量，HAProxy 与 nginx 不改。报表邮件复用 SMTP 配置（`spring.mail.*`），没有 SMTP 时报表只生成、停在「待发送」、可下载；之后再配置 SMTP 时，生成超过 48 小时的不再补发。
- 三台 server 都跑报表执行线程：到期计划以 `skip locked` 分给不同实例，同一周期由唯一索引保证只入队一次；生成与发送的认领、租约与退避按应用时钟，**三台须时钟同步**。
- 滚动升级窗口内旧 server 不执行报表；用旧 server 删除被报表引用的项目 / 站点时撞外键，返回通用错误。
- 回滚到 V0.6-C 之前的 server：逐台回滚 server 与 web，三张表与数据留在库中不再使用。自定义角色若勾选过 `report.*`，旧版界面编辑这类角色会 400；要在旧版编辑，先在 **Patroni 主库**删除这些行（重新升级后需重新勾选）：
  ```bash
  echo "delete from role_permission where permission_code in ('report.read', 'report.manage');" \
    | docker exec -i conduit-dist-postgres sh -c 'psql -h /var/run/postgresql -p "$PG_PORT" -U "$POSTGRES_USER" "$POSTGRES_DB"'
  ```
  再次升级时停机期间错过的周期每个计划只补最近一个。完整说明见 `deploy/standalone/UPGRADING.md`「升级到报表计划」与 spec 第 15 节。

**告警工作台与 CSV 导出（V0.6-B）**
- 只改 server 与 web（Flyway V28 只含表结构）。逐台 `docker compose up -d --build --no-deps conduit-server`，三台都健康后再逐台 `docker compose up -d --build --no-deps conduit-web`。
- **三台 server 都升级完成之前不要指派告警**：旧 server 的发件箱发送器不认识 `ASSIGNED` 行，认领到它时会当作「开启」邮件发给该告警的全部收件人（并参与合并）。只有多个 server 滚动升级时存在这个窗口，本包正是这种情况。
- **web 必须随 server 一起升级**：三个导出路径（`/api/v1/device-exports`、`/api/v1/alarms/export`、`/api/v1/telemetry/history/export`）的 `proxy_read_timeout 300s` 与 `proxy_buffering off` 在 web 镜像的 nginx 模板里，旧 web 按默认 60 秒超时。本包的 HAProxy 也对这三个路径放宽到 300 秒（`backend api` / `backend web` 的服务端超时与 `frontend web` 的客户端超时，`haproxy.cfg.tpl` 中 `set-timeout` 三行），改了模板要重建 haproxy 容器（`docker compose up -d --force-recreate --no-deps haproxy`，逐台进行，先做非 VIP 所在的两台）。
- **导出的单条 SQL 仍受 JDBC `socketTimeout=60` 约束**：导出的计数查询与每一段明细查询各自不能超过 60 秒，超过即报错（写出开始前返回错误，写出途中中断连接）；300 秒只放宽整次导出等首字节与写出的时长。范围过大时缩小筛选范围。
- 回滚到 V0.6-B 之前的 server：先停掉三台 server（之后不会再产生指派行），在 **Patroni 主库**（`patronictl list` 中 Leader 所在节点）把待发的指派邮件行标为已发送，否则旧版发送器会把它们当开启邮件群发；再逐台回滚 server 与 web：
  ```bash
  echo "update alarm_notification set status = 'SENT', last_error = 'ROLLBACK', sent_at = now() where event = 'ASSIGNED' and status = 'PENDING';" \
    | docker exec -i conduit-dist-postgres sh -c 'psql -h /var/run/postgresql -p "$PG_PORT" -U "$POSTGRES_USER" "$POSTGRES_DB"'
  ```
  完整说明见 `deploy/standalone/UPGRADING.md`「升级到告警工作台与 CSV 导出」与 spec 第 9 节。

**EMQX**
- 开源版的内存持久会话**不跨节点复制**。失效节点上的 transport 会话及其排队消息丢失：带 `id` 的设备收不到回执会重发，不丢；不带 `id` 的设备丢这一小段。
- 节点整机宕机时 EMQX 不发出下线事件：那台上**没有重连**的设备在 Redis 中一直显示在线，直到它们重连或有新数据。后果是对这类设备下发指令报 NOT_SENT 或超时，不会误执行。
- 对端失联的判定时间由 Erlang 分布式心跳决定（见 5.1 步骤 3），演练时要实测。

**Redis 复制（挂一台时最脆弱的一点）**
- 主库设 `min-replicas-to-write 1`：没有一个从库在 10 秒内确认时，主库拒绝**所有写命令**（`NOREPLICAS`），不只是总线 XADD：transport 身份租约续期、身份缓存、在线状态、最新值、死信全部写不进去。续期失败时 transport 立即停掉对应身份，**全平台入库停止**，直到有从库重新可用。
- 两台都在时，一个从库掉线不受影响；**挂一台时只剩一个从库**，它一旦需要全量同步（断开太久、缺的数据已不在积压里，或切换后追新主库），同步期间它不算可用从库，整个平台写不进 Redis。
- 因此调大了两项（`.env`）：`REDIS_REPL_BACKLOG_SIZE`（缺省 512mb，复制积压，≥ 写入字节速率 × 想吸收的断开时长，约 1 万条/秒时约可吸收 25 秒）与 `REDIS_REPLICA_OUTPUT_BUFFER_LIMIT`（缺省 `1gb 512mb 120`，全量同步期间主库为每个从库缓存写入的上限，太小时同步反复被打断、永远追不上）。主机内存按「数据集 + 积压 + 2 × 硬上限」预留，Redis 容器不设 `mem_limit`。演练第 5.1 步骤 4 实测拒写窗口。
- 已部署的节点（`redis.conf` 以 `--keep` 保留）不会自动拿到新值：在每台上 `docker exec conduit-dist-redis redis-cli -p <REDIS_PORT> CONFIG SET repl-backlog-size 512mb`、`CONFIG SET client-output-buffer-limit "replica 1073741824 536870912 120"`，再 `CONFIG REWRITE` 写回配置文件。

**观测**
- redis-exporter 只抓节点 1 的 Redis（`NODE1_ADDR`），不跟随哨兵切换：主库切走后它的数字描述的是一个从库（写入速率、客户端数等不再代表主库），流长度仍可参考。看当前主库以 `check.py` 第 4 项为准。

**应用**
- 物模型缓存（60 秒）只在本实例内失效：修改物模型后，其他实例最多 60 秒才看到新定义。

**失联检测（为什么有这些超时参数）**
整机断电时对端内核发不出 TCP RST，已建立的连接对应用来说是「黑洞」：不超时的话，发往失联主库的请求会挂约 15 分钟。因此：
- Redis：`CONDUIT_REDIS_DEAD_PEER_TIMEOUT`（`.env` 的 `REDIS_DEAD_PEER_TIMEOUT`，缺省 10s）。在途请求超过该时长没收到任何字节即断开，由 Lettuce 重连并经哨兵找新主库；必须明显大于最长阻塞读（1 秒）。`SPRING_DATA_REDIS_CONNECT_TIMEOUT`（`REDIS_CONNECT_TIMEOUT`，缺省 3s）让连失联节点时 3 秒即放弃。
- JDBC：`connectTimeout=3&socketTimeout=60&tcpKeepAlive=true`。**注意 `socketTimeout=60` 同样作用于启动时的 Flyway**：将来如果有一条超过 60 秒的大迁移（建大索引、批量改数据），会被判超时失败；届时要为那次升级临时调大该值（改 `docker-compose.yml` 中 `SPRING_DATASOURCE_URL`）。

**Patroni 自动重新加入**
旧主库恢复后先 `pg_rewind`；rewind 失败或时间线衔接不上时（`remove_data_directory_on_rewind_failure` / `remove_data_directory_on_diverged_timelines` 已开启），Patroni **自动删除本机数据目录并从新主库重新克隆**，无需人工操作。被删的只是旧主库自己的副本：同步复制下已提交的数据都在新主库上。克隆期间该节点不健康，数据量大时需要较长时间。

**etcd 节点丢盘后不能自动重新加入**
etcd 以 `--initial-cluster-state=new` 启动，只在数据目录为空时生效。**某节点的 etcd 数据卷丢失（重装、换盘）后它不能自动重新加入**，需要手动换成员。在存活节点上（以丢盘的是节点 3、存活节点 1 为例，成员名 `node<ID>`）：

```bash
# 1. 在存活节点查成员，记下失效成员的 ID
docker exec conduit-dist-etcd etcdctl --endpoints=http://127.0.0.1:12379 member list
# 2. 移除失效成员，并重新登记
docker exec conduit-dist-etcd etcdctl --endpoints=http://127.0.0.1:12379 member remove <成员ID>
docker exec conduit-dist-etcd etcdctl --endpoints=http://127.0.0.1:12379 member add node3 --peer-urls=http://192.0.2.13:12380
# 3. 在节点 3 上：停掉 etcd，清空其数据卷，把启动参数的 --initial-cluster-state 改为 existing，再启动
docker compose stop etcd && docker compose rm -f etcd && docker volume rm conduit-dist_etcd-data
#   临时把 docker-compose.yml 中 etcd 的 --initial-cluster-state=new 改成 existing，然后：
docker compose up -d etcd
# 4. 确认三成员健康后，把参数改回 new（保持仓库中的缺省），不需再次重建
docker exec conduit-dist-etcd etcdctl --endpoints=http://127.0.0.1:12379 endpoint health
```

仍有两个成员存活时才能执行 `member remove/add`（需要多数派）。Patroni 的集群状态在 etcd 里，丢失全部 etcd 数据等于需要重新初始化 Patroni 集群，不属于本节范围。

**VIP 抢占**
keepalived 为抢占模式（失败降优先级与 `nopreempt` 不能同时生效）：高优先级节点恢复后会把 VIP 抢回，经 VIP 的设备连接会再断开重连一次。这是已知取舍，演练时把它计入「恢复」后的一次重连；当前没有开关可关闭抢占。

**配置渲染**
- 所有配置模板只读挂载，容器启动时渲染。Redis 与哨兵的配置以 `--keep` 渲染到数据卷，之后**修改 `.env` 中的地址或端口不会生效**，要删除数据卷中的 `redis.conf` / `sentinel.conf`（或整个卷，仅限重新初始化）后重启。
- 首次初始化 PostgreSQL 时由 `post_bootstrap` 创建应用用户与库，之后再改 `POSTGRES_USER` / `POSTGRES_DB` / `POSTGRES_PASSWORD` 不生效。

## 7. 吞吐对比与并存

**吞吐对比（1 节点对 3 节点）**
- 发压设备**直连三个 EMQX 的 `<节点地址>:21883`**，不经 VIP，避免测成 HAProxy 单机的上限。
- **发压机不能同时是集群节点**，否则发压争用 CPU，结果无效。
- 按 `docs/script/loadtest/README.md` 的方法与计数守恒判据执行：对比三节点集群与只开节点 1 的 EMQX / transport / server 的无损吞吐，结果写入 `docs/test-reports/`。该步骤需要整段空闲资源，由所有者安排。
- 本机虚拟化网络的数字不得外推到物理机或云主机。

**在已有其他部署的主机上并存**
- 容器名与数据卷不会与独立部署 / 拆分部署冲突，但**端口会**：先 `ss -ltn` 核对，把 `.env` 里所有会冲突的端口改掉。缺省值已避开 5432、6379、1883 以外的常见端口，但 `DIST_MQTT_PORT` 1883、`DIST_WEB_PORT` 8090、`DIST_API_PORT` 8091 与独立 / 拆分部署的缺省值相同，同机并存时必须改；host 网络的 EMQX 4370 / 5369 也不能与已有的 EMQX 冲突（它们固定，无法在 `.env` 中改：与另一个 EMQX 同机并存会冲突）。
- 主机上已有其他 keepalived（如别的高可用实验）：改 `VRRP_ROUTER_ID`（1～255，同一网段内唯一）即可并存；同时换一个 `VRRP_PASSWORD`。
- VIP 与实验机的 VIP 不得相同。

## 8. 常用命令

```bash
docker compose ps
docker logs --tail 100 conduit-dist-server
docker exec conduit-dist-emqx emqx ctl cluster status
docker exec conduit-dist-postgres patronictl -c /tmp/patroni.yml list
docker exec conduit-dist-sentinel redis-cli -p 26379 SENTINEL get-master-addr-by-name conduit
docker exec conduit-dist-etcd etcdctl --endpoints=http://127.0.0.1:12379 member list
docker exec conduit-dist-haproxy wget -qO- 'http://127.0.0.1:28404/stats;csv'
```

手工切换 PostgreSQL 主库（演练外的运维，写接口需要 Patroni REST 口令，不要把口令写进命令历史共享出去）：
`docker exec -it conduit-dist-postgres patronictl -c /tmp/patroni.yml switchover`。

静态校验（不启动任何服务）：`bash tests/render-configs.sh`，需要 Docker。
