# 三节点分布式部署 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 新增 `deploy/distributed` 三节点部署包，并完成它依赖的四处代码改动：总线复制确认、数据重放任务持久化、全集群吞吐、管理员初始化并发安全。

**Architecture:** 三台主机跑同一份 Compose 文件。有状态组件靠自身复制：EMQX 静态集群、Patroni + etcd 管 PostgreSQL、Redis 一主两从 + 哨兵。入口为 HAProxy + keepalived 虚拟 IP。应用代码只增加可选的「复制确认」，把进程内状态移到 PostgreSQL / Redis；独立部署与拆分部署的默认行为不变。

**Tech Stack:** Java 21、Spring Boot 3.5、MyBatis-Plus、Flyway、Lettuce、Testcontainers；Docker Compose ≥ 2.24.4、EMQX 5.10.5、PostgreSQL 16 + Patroni、etcd、Redis 7 + Sentinel、HAProxy、keepalived、nginx 1.27.4。

**Spec:** `docs/superpowers/specs/2026-12-03-conduit-distributed-deployment-design.md`

## Global Constraints

- 独立部署（`deploy/standalone`）、拆分部署（`deploy/split`）、本地开发的默认行为与配置不变：所有新配置的缺省值都等于现状。
- 新配置项：`conduit.bus.replica-acks`（缺省 0）、`conduit.bus.replica-ack-timeout`（缺省 1s）；`conduit.replay.lease`（30s）、`conduit.replay.heartbeat`（10s）、`conduit.replay.poll`（2s）；web 镜像环境变量 `CONDUIT_API_UPSTREAM`（缺省 `http://conduit-server:8080`）。
- 分布式包：项目名 `conduit-dist`，容器名一律 `conduit-dist-*`；InfluxDB、Mailpit、模拟器、观测栈只在 profile `node1`。
- 所有对外端口经 `.env` 配置；文档与示例中不写 IP、主机名、口令（仓库公开）。
- 会话上限沿用：队列 5 万、信箱 10000、开启强杀、堆 256MB；zone `transport` 单连接队列 6 万、信箱 20 万；K 缺省 16。
- 每个类写中文 Javadoc，重点方法写注释；日志不记口令、token、payload；后台线程不用全局 `@EnableScheduling`，按现有守护线程模式实现（参照 `ThroughputSampler`、`CommandSweeper`）。
- TDD：先写失败测试；集成测试用 Testcontainers（经 `ci129.py` 在测试机上跑）。
- 提交信息用 Conventional Commits，不加任何 AI 署名行。
- 演练通过标准（spec 第 11 节）：VIP 5 秒内漂移；PostgreSQL / Redis 30 秒内自动切换；设备 60 秒内重连；带 `id` 设备零丢失。

## Review Focus

1. **复制确认数不足时的 PUBACK**：`replica-acks=1` 且没有从库（或 WAIT 超时）时，transport 不得回 PUBACK，这一批必须按写失败处理。由 Task 1 的 `publishBatchFailsWhenReplicaAckMissing` 固定。
2. **重放执行者在 InfluxDB 停机的退避期间被抢走任务**：可恢复错误重试最长约 90 秒，心跳续期必须独立于批处理继续进行。由 Task 2 的 `leaseKeepsRenewingWhileBatchIsBackingOff` 固定。
3. **两个 server 同时启动**：默认租户与管理员的创建并发冲突时，两边都必须启动成功。由 Task 4 的 `duplicateKeyOnInsertRereadsInsteadOfFailing` 固定。
4. **Redis 不可用时首页吞吐**：全集群吞吐读不到 Redis 时退回本进程口径，不报错、不返回 0。由 Task 3 的 `fallsBackToLocalViewWhenRedisFails` 固定。
5. **web 镜像缺省上游**：不设 `CONDUIT_API_UPSTREAM` 时，nginx 仍代理到 `http://conduit-server:8080`，且 `$host`、`$upstream` 等 nginx 变量不能被 envsubst 吃掉。由 Task 5 的渲染检查固定。

---

### Task 1: 总线复制确认 `conduit.bus.replica-acks`

**Files:**
- Modify: `conduit-common/src/main/java/dev/conduit/common/bus/MessageBusProperties.java`
- Modify: `conduit-common/src/main/java/dev/conduit/common/bus/RedisStreamMessageBus.java`（`publish(RawMessage)`、`publish(List<RawMessage>)`；死信写入不变）
- Modify: `conduit-common/src/main/java/dev/conduit/common/command/RedisDownlinkBus.java`（`publish(DownlinkCommand)`）及其配置装配（复用 `MessageBusProperties` 的两个新字段）
- Test: `conduit-common/src/test/java/dev/conduit/common/bus/RedisReplicaAckIT.java`（新增）

**Interfaces:**
- Produces: `MessageBusProperties` 新增 `int replicaAcks`（`@DefaultValue("0")`）、`Duration replicaAckTimeout`（`@DefaultValue("1s")`）。
- `replicaAcks > 0` 时，在同一 pipeline 末尾追加 `WAIT <replicaAcks> <timeoutMillis>`（`connection.execute("WAIT", ...)`），结果列表多出最后一项 `Long`；确认数 `< replicaAcks` 时，本批所有成功条目改为 `PublishResult.failed(new IllegalStateException("replica ack " + n + "/" + required))`。单条 `publish` 与下行 `publish` 不足时抛 `IllegalStateException`。
- `replicaAcks == 0` 时不发 WAIT，行为与现在逐字节相同。

- [ ] **Step 1: 写失败测试** `RedisReplicaAckIT`（Testcontainers：一个 Redis 主库 + 一个以 `--replicaof` 指向它的从库，同一网络）：
  - `publishBatchSucceedsAndEntriesAreOnReplica`：replicaAcks=1，publish 3 条 → 3 个 ok；立即在**从库**上 `XRANGE` 能读到这 3 条。
  - `publishBatchFailsWhenReplicaAckMissing`：对一个没有从库的单独 Redis，replicaAcks=1、超时 200ms，publish 2 条 → 2 个 failed，失败信息含 `replica ack 0/1`。
  - `zeroReplicaAcksSendsNoWait`：replicaAcks=0，对无从库的 Redis publish → 全部 ok，且 `INFO commandstats` 中没有 `cmdstat_wait`。
  - `downlinkPublishThrowsWhenReplicaAckMissing`：同上条件下 `RedisDownlinkBus.publish` 抛 `IllegalStateException`。
- [ ] **Step 2: 运行确认失败**：`python ci129.py "-B verify -pl conduit-common -am -Dit.test=RedisReplicaAckIT -Dtest=NoUnit -Dsurefire.failIfNoSpecifiedTests=false"`，预期编译失败或断言失败。
- [ ] **Step 3: 实现**：按上面的 Interfaces 修改属性与两个总线类；`MessageBusPropertiesTest`（若存在）补缺省值断言。
- [ ] **Step 4: 运行通过**：同 Step 2 的命令，再加 `-Dit.test='RedisReplicaAckIT,RedisStreamMessageBusIT*,RedisDownlinkBus*IT'` 确认原有测试不回归。
- [ ] **Step 5: Commit** `feat(bus): 可选的复制确认 replica-acks，确认不足按写失败处理`

### Task 2: 数据重放任务存 PostgreSQL

**Files:**
- Create: `conduit-server/src/main/resources/db/migration/V13__telemetry_replay_job.sql`
- Create: `conduit-server/src/main/java/dev/conduit/server/replay/ReplayJob.java`（实体）、`ReplayJobMapper.java`、`ReplayJobStore.java`、`ReplayRunner.java`、`ReplayProperties.java`
- Modify: `ReplayService.java`（start / status / cancel 改走 store；批处理逻辑 `replayBatch`、`nextId` 保留并供 runner 调用）、`ReplayStatus.java` 不变、删除 `ReplayTask.java`
- Modify: `conduit-server/src/main/java/dev/conduit/server/config/MybatisPlusConfig.java:25`（`TENANT_FREE_TABLES` 加 `telemetry_replay_job`）
- Test: `ReplayJobStoreIT.java`（新增）、`ReplayRunnerIT.java`（新增）、改写 `ReplayServiceTest.java`；`ReplayIT.java`、`ReplayApiIT.java` 不改断言并须通过

**Interfaces:**
- 表 `telemetry_replay_job`：`id bigserial`、`from_ms bigint`、`to_ms bigint`、`state varchar(16)`（RUNNING / SUCCEEDED / FAILED / CANCELLED）、`cancel_requested boolean default false`、`cursor_id varchar(64)`（已处理到的流条目 id，null 表示从头）、`scanned / written / skipped / rejected bigint default 0`、`error text`、`created_by varchar(64)`、`lease_owner varchar(128)`、`lease_until timestamptz`、`started_at / finished_at timestamptz`；部分唯一索引 `ux_replay_job_running on (state) where state = 'RUNNING'`。
- `ReplayJobStore`：
  - `Optional<ReplayJob> insertRunning(long from, long to, String createdBy, Instant now)`：唯一冲突返回 empty。
  - `Optional<ReplayJob> latest()`；`boolean requestCancel()`（只改 RUNNING 行，返回是否改到）。
  - `Optional<ReplayJob> claim(String owner, Instant now, Duration lease)`：单条带条件 `UPDATE … WHERE state='RUNNING' AND (lease_until IS NULL OR lease_until < now) RETURNING *`。
  - `boolean renew(long id, String owner, Instant now, Duration lease)`。
  - `boolean saveProgress(long id, String owner, String cursorId, long dScanned, long dWritten, long dSkipped, long dRejected)`：只在 `lease_owner = owner AND state='RUNNING'` 时累加，返回 false 表示已失去租约。
  - `boolean finish(long id, String owner, ReplayState state, String error, Instant now)`。
  - `boolean isCancelRequested(long id)`。
- `ReplayRunner`：`start()` / `stop()`（SmartLifecycle），一条守护线程每 `poll` 尝试 `claim`，拿到后执行；执行期间另一条守护线程每 `heartbeat` 调 `renew`，失败即置中止标志；每批成功后 `saveProgress`，返回 false 时立即停止（不 finish）；批间检查 `isCancelRequested`，是则 `finish(CANCELLED)`。owner 为 `<hostname>-<pid>-<随机 8 位>`。认领与续期在无租户上下文中执行（表不过滤租户，无需 `callAsSystem`）；认领成功、完成、失败各记一行 INFO。
- `ReplayService.start` 返回提交时的 RUNNING 快照，409 文案不变；`status()` 由 `latest()` 映射为 `ReplayStatus`（无记录 → `ReplayStatus.none()`）；`cancel()` 无 RUNNING → 409，否则 `requestCancel` 并返回当前快照。

- [ ] **Step 1: 写失败测试**
  - `ReplayJobStoreIT`：`secondRunningInsertIsRejected`；`onlyOneOfTwoClaimersGetsTheLease`（两个 owner 并发 claim，恰好一个 present）；`expiredLeaseIsClaimableByAnother`；`renewByNonOwnerFails`；`saveProgressAfterLosingLeaseReturnsFalseAndDoesNotCount`。
  - `ReplayRunnerIT`（Redis 流中预置 1,200 条属性消息，lease 2s、heartbeat 500ms、poll 200ms）：`resumesFromCursorAfterOwnerDies`（runner A 处理第一批后被强制停止且不 finish；runner B 在租约过期后接手，最终 SUCCEEDED，`scanned == 1200`，InfluxDB 行数与单次重放一致）；`leaseKeepsRenewingWhileBatchIsBackingOff`（让 ingestor 在第二批前 3 秒内抛可恢复异常，期间 B 不能认领到任务，最终仍由 A 完成）；`cancelRequestedWithoutLiveOwnerEndsCancelled`。
  - `ReplayServiceTest`：沿用原有关于参数校验、409、取消的用例，改为对 `ReplayJobStore` 打桩。
- [ ] **Step 2: 运行确认失败**（ci129，`-pl conduit-server -am -Dit.test='ReplayJobStoreIT,ReplayRunnerIT' -Dtest=ReplayServiceTest`）。
- [ ] **Step 3: 实现**迁移、实体、Mapper、Store、Runner、Service 改造；删除 `ReplayTask`；`application.yml` 增加 `conduit.replay` 三项缺省值并注释。
- [ ] **Step 4: 运行通过**：上面的测试加 `ReplayIT`、`ReplayApiIT`、`ComponentConstructorArchitectureTest` 全部通过。
- [ ] **Step 5: Commit** `feat(replay): 重放任务存 PostgreSQL，租约认领与断点续跑，任意实例可提交查询取消`

### Task 3: 平台吞吐改为全集群口径

**Files:**
- Modify: `conduit-server/src/main/java/dev/conduit/server/metrics/ThroughputSampler.java`
- Test: `conduit-server/src/test/java/dev/conduit/server/metrics/ThroughputSamplerTest.java`（扩充）、`ThroughputClusterIT.java`（新增）

**Interfaces:**
- 每次 `sample()` 后，把本实例的 `{tps, ingestTotal, deadTotal, peakTps, at}` 写入 Redis hash `conduit:throughput:inst:{instanceId}`，`EXPIRE 30s`；然后用 `SCAN MATCH conduit:throughput:inst:*` 读取全部实例。集群 `ingestTps` = 各实例 tps 之和（全为 null 时为 null），`ingestTotal` / `deadTotal` 求和；用 Lua「大于才写」更新 `conduit:throughput:peak` 并取其值为 `peakTps`。结果缓存到下一次采样，`snapshot()` 只读缓存。
- Redis 出错时 `snapshot()` 返回本进程口径（现有逻辑），每 10 分钟最多记一次 WARN。
- `ThroughputView` 字段不变；Javadoc 中「本进程口径」改为「全部存活实例合计；Redis 不可用时为本进程」。

- [ ] **Step 1: 写失败测试**：`ThroughputClusterIT.twoSamplersReportTheSum`（两个 sampler 用不同 instanceId、各自的 `SimpleMeterRegistry`，分别累加 100 / 300 条后采样两次，任一 `snapshot().ingestTotal()` 都为 400）；`ThroughputSamplerTest.fallsBackToLocalViewWhenRedisFails`（Redis 模板抛 `RedisConnectionFailureException`，snapshot 等于纯本地计算结果）；`singleInstanceEqualsLocalView`。
- [ ] **Step 2: 运行确认失败。**
- [ ] **Step 3: 实现。**
- [ ] **Step 4: 运行通过**（含原有 `ThroughputSamplerTest` 与平台总览相关 IT）。
- [ ] **Step 5: Commit** `feat(metrics): 平台吞吐汇总全部存活实例`

### Task 4: 管理员初始化并发安全

**Files:**
- Modify: `conduit-server/src/main/java/dev/conduit/server/bootstrap/AdminBootstrap.java`（`ensureDefaultTenant` :58、`ensureTenantAdmin` :72、`ensurePlatformAdmin` :92）
- Test: `conduit-server/src/test/java/dev/conduit/server/bootstrap/AdminBootstrapTest.java`

**Interfaces:**
- 三个 ensure 方法插入时捕获 `org.springframework.dao.DuplicateKeyException`，重新查询并沿用已存在的行，记一行 INFO「created concurrently by another instance」；其他异常照旧抛出。

- [ ] **Step 1: 写失败测试** `duplicateKeyOnInsertRereadsInsteadOfFailing`（三种实体各一个：首次查询为空、insert 抛 `DuplicateKeyException`、再次查询返回实体 → `run` 不抛异常，且不再 insert）。
- [ ] **Step 2: 运行确认失败**（本地 `mvn -o -q test -pl conduit-server -am -Dtest=AdminBootstrapTest -Dsurefire.failIfNoSpecifiedTests=false`）。
- [ ] **Step 3: 实现。**
- [ ] **Step 4: 运行通过。**
- [ ] **Step 5: Commit** `fix(bootstrap): 多个 server 同时首次启动时初始化不再失败`

### Task 5: web 镜像的 API 上游可配置

**Files:**
- Move: `conduit-ui/nginx.conf` → `conduit-ui/nginx.conf.template`（`set $upstream ${CONDUIT_API_UPSTREAM};`，其余不变）
- Modify: `deploy/standalone/docker/web.Dockerfile`（复制到 `/etc/nginx/templates/default.conf.template`；`ENV CONDUIT_API_UPSTREAM=http://conduit-server:8080`；`ENV NGINX_ENVSUBST_FILTER=^CONDUIT_`，只替换 `CONDUIT_` 开头的变量）
- 若有其他地方引用 `conduit-ui/nginx.conf`（如 `package.sh`、README），同步修改。

**Interfaces:**
- Produces: web 镜像读取 `CONDUIT_API_UPSTREAM`；未设置时渲染结果与原 `nginx.conf` 一致。

- [ ] **Step 1: 写渲染检查脚本** `deploy/distributed/tests/render-web.sh`：用 `nginx:1.27.4-alpine` 容器，分别在不设变量、设为 `http://10.0.0.1:18091` 时执行 envsubst 渲染并 `nginx -t`；断言前者含 `set $upstream http://conduit-server:8080;`，后者含新地址，两者都保留 `$host`、`$proxy_add_x_forwarded_for`。先运行确认失败（模板尚不存在）。
- [ ] **Step 2: 实现模板与 Dockerfile 修改。**
- [ ] **Step 3: 运行脚本通过**（经 129 的 Docker：`docker -H <测试机> run --rm …`，只起一次性容器）。
- [ ] **Step 4: Commit** `feat(web): API 上游经 CONDUIT_API_UPSTREAM 配置，缺省不变`

### Task 6: 分布式部署包

**Files（均新建，`deploy/distributed/` 下）：**
- `docker-compose.yml`、`.env.example`
- `docker/patroni.Dockerfile`（`postgres:16.x` 固定小版本 + `pip install patroni[etcd3]==<固定版本>`）、`patroni/patroni.yml.tpl`
- `redis/redis.conf.tpl`、`redis/sentinel.conf.tpl`
- `emqx/cluster.env`（或在 compose 中直接写环境变量），复用 `../dev/emqx/base.hocon.tpl`、`api-key.bootstrap.tpl`、`acl.conf`
- `haproxy/haproxy.cfg.tpl`、`keepalived/keepalived.conf.tpl`
- `tests/render-configs.sh`

**设计要点（实现者照此写，不另做选择）：**
- 网络：`etcd`、`postgres`（Patroni）、`redis`、`sentinel`、`emqx`、`haproxy`、`keepalived` 用 `network_mode: host`，按 `.env` 的本机地址 `NODE_ADDR` 与 `NODE1_ADDR` / `NODE2_ADDR` / `NODE3_ADDR` 互联；server、transport、web 用默认桥接网络，经节点地址访问这些组件。
- 端口（全部可配，缺省值）：HAProxy 前端 `DIST_MQTT_PORT=1883`、`DIST_WEB_PORT=8090`、`DIST_API_PORT=8091`；EMQX 设备监听 `EMQX_NODE_MQTT_PORT=21883`、内部监听 `EMQX_NODE_INTERNAL_PORT=21884`、dashboard `EMQX_NODE_DASHBOARD_PORT=28083`；server 主机端口 `SERVER_NODE_PORT=28091`、web `WEB_NODE_PORT=28090`；PostgreSQL `PG_PORT=15432`、Patroni REST `PATRONI_PORT=18008`；etcd `ETCD_CLIENT_PORT=12379`、`ETCD_PEER_PORT=12380`；Redis `REDIS_PORT=16379`、哨兵 `SENTINEL_PORT=26379`。缺省值避开拆分部署与 128 常见服务的端口。
- EMQX：节点名 `emqx@${NODE_ADDR}`，`EMQX_CLUSTER__DISCOVERY_STRATEGY=static`，种子为三个节点名；其余环境变量与 `deploy/dev/docker-compose.yml` 的 emqx 一致；`CONDUIT_AUTH_URL=http://${VIP}:${DIST_API_PORT}`。
- PostgreSQL：Patroni `synchronous_mode: true`、`ttl: 20`、`loop_wait: 5`、`retry_timeout: 5`（满足 30 秒切换）；bootstrap 时创建 `conduit` 库与用户，口令来自 `.env`。
- Redis：主库判定由哨兵完成，`sentinel monitor conduit <NODE1_ADDR> <REDIS_PORT> 2`、`down-after-milliseconds 5000`、`failover-timeout 20000`；节点 2、3 初始以 `replicaof NODE1` 启动；主库 `min-replicas-to-write 1`、`min-replicas-max-lag 10`；`appendonly yes`、`appendfsync always`；`replica-announce-ip ${NODE_ADDR}`。
- server：`extends` standalone 的 `conduit-server`，覆盖 `container_name: conduit-dist-server`、`SPRING_DATASOURCE_URL=jdbc:postgresql://N1:PG,N2:PG,N3:PG/conduit?targetServerType=primary`、`SPRING_DATA_REDIS_SENTINEL_MASTER=conduit`、`SPRING_DATA_REDIS_SENTINEL_NODES=N1:SP,N2:SP,N3:SP`、`CONDUIT_BUS_REPLICA_ACKS=1`、InfluxDB 地址指向节点 1、端口发布到 `SERVER_NODE_PORT`。
- transport：同样以 sentinel 连 Redis、`CONDUIT_BUS_REPLICA_ACKS=1`；`EMQX_HOST=${NODE_ADDR}`、`EMQX_PORT=${EMQX_NODE_INTERNAL_PORT}`；会话监控指本机 EMQX dashboard 端口。每台一个实例（不定义 `conduit-transport-2`）。
- web：`CONDUIT_API_UPSTREAM=http://${VIP}:${DIST_API_PORT}`，发布到 `WEB_NODE_PORT`。
- HAProxy：三组后端（MQTT TCP `leastconn` → 三个 `EMQX_NODE_MQTT_PORT`；API HTTP → 三个 `SERVER_NODE_PORT`，`option httpchk GET /actuator/health/liveness`，`inter 2s fall 2 rise 2`；web HTTP → 三个 `WEB_NODE_PORT`），前端绑定 `0.0.0.0` 的三个 `DIST_*_PORT`。
- keepalived：`network_mode: host`、`cap_add: [NET_ADMIN, NET_BROADCAST, NET_RAW]`；VRRP 单播；`advert_int 1`；`vrrp_script` 每秒检查本机 HAProxy 端口，失败 2 次降优先级；`VIP`、`VIP_INTERFACE`、`VRRP_ROUTER_ID`、`VRRP_PASSWORD`、`NODE_PRIORITY` 来自 `.env`。
- profile `node1`：InfluxDB（`extends` dev 的 influxdb，容器名 `conduit-dist-influxdb`，`INFLUX_MEM_LIMIT` 缺省 4g）、Mailpit、模拟器（设备经 `VIP:DIST_MQTT_PORT` 接入）、观测栈（Prometheus 抓三个节点）。
- 所有模板在容器入口用 `sed` 渲染（与 dev 的 EMQX 相同做法），模板只读挂载。

- [ ] **Step 1: 写检查脚本** `tests/render-configs.sh`：对 `.env.example` 填入三组示例地址（`192.0.2.11~13`，文档保留网段），分别以 NODE=1/2/3 执行 `docker compose --env-file … config -q`（node1 加 `--profile node1`）；在一次性容器里渲染并校验 `haproxy -c -f`、`keepalived -t`（若镜像支持）、`redis-server --test-memory` 不适用则改为 `redis-server <conf> --port 0 --daemonize no` 前的语法检查用 `redis-check`（以实际镜像可用命令为准）、Patroni 配置用 `patroni --validate-config`。先运行确认失败。
- [ ] **Step 2: 实现上述全部文件。**
- [ ] **Step 3: 运行检查脚本通过**（只起一次性容器，不启动服务）。
- [ ] **Step 4: Commit** `feat(deploy): 三节点分布式部署包（EMQX 集群、Patroni、Redis 哨兵、HAProxy + keepalived）`

### Task 7: 集群状态脚本与 README（含演练步骤）

**Files:**
- Create: `deploy/distributed/check.py`、`deploy/distributed/README.md`

**Interfaces:**
- `python check.py --env .env [--docker-host tcp://…]`，可对三台各执行一次。只读输出：本机是否持有 VIP；EMQX `cluster status` 成员；`patronictl list`（主从、同步状态、延迟）；哨兵 `SENTINEL get-master-addr-by-name conduit` 与从库数；Redis `conduit:transport:id:*` 按 owner 统计持有数；HAProxy 后端状态（stats socket）；`conduit:stream:up` 消费组 pending 与 lag。任一项取不到时打印原因并继续。脚本不得打印口令。
- README：组件与拓扑表（来自 spec 第 5 节）、前提（三台时钟同步、节点间端口互通清单、Compose ≥ 2.24.4）、首次安装步骤（三台各 `cp .env.example .env`，先节点 1 `--profile node1`，再 2、3）、演练步骤与 spec 第 11 节的通过标准表、已知限制（InfluxDB 单点、EMQX 会话不跨节点、未重连设备在线状态、物模型缓存 60 秒、所有设备流量经 VIP 那台的 HAProxy、挂两台时不保证可用）、吞吐对比方法（直连三个 EMQX、发压机不当节点）、在 128 等已有服务的主机上并存时要改的端口与 `VRRP_ROUTER_ID`。

- [ ] **Step 1: 写 `check.py`**，并用 `python -m py_compile` 与对一台无该部署的主机运行（应逐项打印「取不到」而不崩溃）验证。
- [ ] **Step 2: 写 README。**
- [ ] **Step 3: Commit** `docs(deploy): 分布式部署说明、演练步骤与集群状态脚本`

### Task 8: 架构文档同步与测试报告

**Files:**
- Create: `docs/images/distributed-deployment.svg`（亮暗主题，单一源文件；三台主机、VIP、各组件与复制关系；InfluxDB 标注单点）
- Modify: `README.md`（部署形态表与架构说明引用新图）、`CLAUDE.md`（1.1 模块表 `deploy/` 行加 `distributed/`；1.2「部署形态」表把分布式部署改为「已实现（Compose 版），未演练」；「容器名」补 `conduit-dist-*` 例外；「遥测重放」改为任务存 PostgreSQL、任意实例可操作；「平台吞吐」口径改为全集群；「消息总线」加 `replica-acks`；1.4 多实例前提删掉「遥测重放任务状态只在单进程内存中」；第 4 节追加 2026-12-03 决定一行）、`docs/roadmap-saas.md`（V0.8：分布式部署 Compose 版已实现、待演练；InfluxDB 高可用 2026-12-03 所有者决定不做）
- Create: `docs/test-reports/2026-12-03-distributed-deployment.md`（被测范围与提交、实际执行的测试与结果；明确「三节点部署、演练与吞吐对比未执行，待资源空闲」）
- Create: `docs/handoffs/2026-12-03-distributed-deployment-drill.md`（未完成：部署与演练；下一步、通过标准、凭据获取方式）

- [ ] **Step 1: 画图并自检**文字、间距、连线与亮暗主题。
- [ ] **Step 2: 更新各文档。**
- [ ] **Step 3: 运行全量测试**：`python ci129.py "-B verify -pl conduit-common,conduit-server,conduit-transport -am"`，结果写入测试报告。
- [ ] **Step 4: Commit** `docs: 分布式部署架构同步、测试报告与演练交接`
