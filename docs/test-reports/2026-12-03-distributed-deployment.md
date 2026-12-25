# 2026-12-03 分布式部署（三节点）：代码与部署包测试

> 三机部署与故障演练已于 2026-12-25 完成，见 [演练报告](2026-12-25-distributed-drill.md)。本报告中「两节点能组成集群」的结论已被推翻：没有商业许可时 EMQX 5.10.5 会退出。

测试类型：功能测试（单元测试 + Testcontainers 集成测试）与部署包静态校验，外加一次全量回归。**不是**部署验收：三节点真实部署、故障演练与吞吐对比均未执行（见第 5 节）。

## 1. 被测范围与版本

- 分支 `feat/distributed-deploy`，起点 `fdb3171`，代码最后一个提交 `5e9503f`（本报告随文档提交一起提交，不改代码）。
- 设计：`docs/superpowers/specs/2026-12-03-conduit-distributed-deployment-design.md`；部署包：`deploy/distributed/`。

| 改动 | 提交 |
|---|---|
| 总线复制确认 `conduit.bus.replica-acks`（批量 pipeline 末尾 WAIT；单条发布走 pipeline 专用连接） | `23833c4`、`fe1baba` |
| 重放任务存 PostgreSQL（V13 `telemetry_replay_job`，租约认领、断点续跑、任意实例可提交查询取消） | `e8ea55d` |
| 平台吞吐全集群口径（Redis 每实例 hash + 集群峰值） | `4d5034b` |
| 多个 server 同时首次启动时管理员初始化容错 | `ac89f29` |
| web 镜像 API 上游 `CONDUIT_API_UPSTREAM`（nginx templates） | `e2847f5` |
| 三节点部署包（EMQX 集群、Patroni、Redis 哨兵、HAProxy + keepalived） | `4e3331a`、`61bec98` |
| Redis 死连接检测 `conduit.redis.dead-peer-timeout` | `f893e62` |
| 包 README、`check.py` 状态脚本 | `b24265c`、`ea3dce7`、`5e9503f` |

## 2. 环境

- 本机（Windows，无 Docker）：JDK 21（Microsoft Build 21.0.8），Maven，只跑单元测试与 Python 脚本自检。
- 测试 VM（下称测试机）：在 Maven 容器中跑 `mvn verify`，Testcontainers 使用测试机的 Docker；工作区为 `git archive` 的已提交 HEAD。部署包静态校验同样在测试机上，只用一次性容器与私有网络命名空间，从未 `up` 整套编排，未触碰已有的 `conduit-*` 容器。
- 生产环境未访问。

## 3. 各任务实际执行的测试（引自各任务记录，均为实际运行）

### 3.1 复制确认 replica-acks

| 命令（测试机，ci 脚本） | 结果 |
|---|---|
| `-Dit.test=RedisReplicaAckIT`（实现前） | 编译失败（构造器不匹配，预期的红） |
| 同上，第一版实现（通用 `execute("WAIT")`） | 5 个中 4 个失败：Spring 无法解析 WAIT 的整数应答（`ByteArrayOutput does not support set(long)`），改为剥出 `LettuceConnection` 以 `IntegerOutput` 执行 |
| `-B verify -pl conduit-common,conduit-server,conduit-transport -am -Dit.test=RedisReplicaAckIT,RedisStreamMessageBusIT*,RedisDownlinkBus*IT,DeadLetterReaderIT,MqttProtocolAdapterIT,CommandApiIT` | 单元 2,446 通过；server IT 11 通过；BUILD SUCCESS |
| 单独：`RedisStreamMessageBusIT`、`RedisDownlinkBusIT` | 20、6 通过 |
| 修复轮（单条发布 WAIT 不占共享连接）：`-B verify -pl conduit-common,conduit-server -am -Dit.test=RedisReplicaAckIT,RedisStreamMessageBusIT*,RedisDownlinkBus*IT,CommandApiIT -Dtest=NoUnit` | RedisReplicaAckIT 6、RedisStreamMessageBusIT 20、RedisDownlinkBusIT 6、CommandApiIT 9 通过；BUILD SUCCESS |

覆盖：有从库时成功且从库可读；无从库时批量失败（`replica ack 0/1`）；单条发布抛异常；`replica-acks=0` 时不发 WAIT（`cmdstat_wait` 为空）；下行发布抛异常；单条发布等待 WAIT 期间同模板的 GET 不被阻塞（< 500 ms）。新 IT `singlePublishWaitDoesNotStallOtherCommands` 未对旧代码单独跑出红。

spec 第 7 节「XADD 后主库宕机消息仍在」与第 6.3 节「切换后 NOSCRIPT」**没有**用主从 + 哨兵切换的 IT 验证：现有 IT 只验证 WAIT 确认数的判定。切换场景留给三机演练。

### 3.2 重放任务存 PostgreSQL

| 命令 | 结果 |
|---|---|
| 本机 `mvn -q -pl conduit-server -am -Dtest='ReplayServiceTest,ReplayRunnerTest' test`（实现前） | 编译失败（`cannot find symbol`，预期的红） |
| 测试机 `-Dit.test=ReplayJobStoreIT,ReplayRunnerIT`（提交 a184337） | 编译失败（预期的红） |
| 中间一轮（2bcc92c） | 13 个 IT 报错：`DataPermissionInterceptor` 处理 INSERT 抛 `UnsupportedOperationException`。先以 `@InterceptorIgnore` 修复后全量运行时 `InterceptorIgnoreArchitectureTest` 失败，最终改为「写语句 + 读回」 |
| 测试机 `-B verify -pl conduit-server -am`（`e8ea55d`） | exit 0，351 秒；单元 2,457 通过；IT 327 通过（含 ReplayApiIT 9、ReplayIT 3、ReplayJobStoreIT 6、ReplayRunnerIT 3）；架构测试通过 |

覆盖：插入与 409、认领互斥（两个执行者只有一个拿到租约）、续期与失去租约、断点续跑（执行者 A 中途被停，B 从 cursor 续跑，scanned = written = 1,200，InfluxDB 1,200 点）、退避期间租约持续续期（3 秒连续失败中 owner 始终为 A）、无存活执行者时取消、单元 11 个（含心跳失败在 5 秒退避中被中止且不收尾）。

### 3.3 平台吞吐全集群口径

| 命令 | 结果 |
|---|---|
| 本机 `-Dtest=ThroughputSamplerTest`（实现前） | 编译失败（找不到新构造器，预期的红） |
| 本机 `mvn -B -pl conduit-server -am -Dtest='ThroughputSamplerTest,ComponentConstructorArchitectureTest' test` | 11 通过 |
| 测试机 `-Dit.test=Throughput*IT`、`-Dit.test=PlatformOverview*IT` | ThroughputClusterIT 4、PlatformOverviewApiIT 2 通过 |

覆盖：两个采样器合计、采样不足为 null、峰值集群共享只增不减、实例键带 TTL 且过期后退出合计、Redis 出错与中途超时退回本进程口径、单实例与原口径一致。

### 3.4 管理员并发初始化

| 命令 | 结果 |
|---|---|
| 本机 `AdminBootstrapTest`（新增 3 个用例，实现前） | 3 个错误（`DuplicateKeyException` 向上抛出，预期的红） |
| 同上（实现后）；本机 `mvn -o -q -pl conduit-server -am test` | AdminBootstrapTest 6/6；server 单元全部通过 |

`AdminBootstrapIT` 当时未单独运行（本机无 Docker），已包含在第 4 节全量运行中。spec 第 7 节「两个 server 同时初始化都能启动成功」只有单元测试（模拟唯一约束冲突），没有两个真实进程并发启动的测试。

### 3.5 web 镜像 API 上游

| 命令（测试机 Docker，一次性容器） | 结果 |
|---|---|
| `deploy/distributed/tests/render-web.sh`（模板不存在时） | `FAIL: 缺少模板`，rc=1（预期的红） |
| 同上（实现后） | 缺省值与自定义地址各 5 项断言通过，`nginx -t` 两次成功，PASS |

未做完整镜像构建与运行。

### 3.6 部署包静态校验 `deploy/distributed/tests/render-configs.sh`

在测试机上复制到全新临时目录运行，只用一次性容器（`--network none` 或私有命名空间），结束后清理容器、临时目录与本次新拉的镜像。

| 轮次 | 结果 |
|---|---|
| 实现前 | `FAIL 缺少文件 deploy/distributed/docker-compose.yml`，EXIT=1（预期的红） |
| 第 1、2 轮 | 失败，均为检查脚本或模板问题（keepalived 不能用 lo、Patroni 校验器要求 etcd 可达、Prometheus 占位符名、`compose config` 保留 `$$` 转义、本机构建服务无 image、EMQX 堆大小文本格式），已修 |
| 第 3、4 轮 | PASS，ok 442 / 445 项 |
| 修复轮后（`61bec98`） | PASS，ok 469 项 |

校验内容：三个节点 `.env` 分别 `docker compose config`；构建 Patroni、keepalived 镜像；按正式渲染路径渲染后交给组件自带检查：`haproxy -c`、`keepalived -t`、`patroni --validate-config`、`promtool check config` 通过；Redis 与哨兵以渲染配置启动后回读（appendfsync always、min-replicas-to-write 1、节点 2/3 为从库、哨兵 quorum 2 等）；EMQX 以渲染结果启动后回读节点名、静态种子、会话上限、zone transport、鉴权 URL；`post_bootstrap` 在临时实例上建出可登录的应用用户与库；EMQX 实际监听 4370 / 5369。

另：在测试机上用两个一次性 EMQX 5.10.5 容器（私有网络，已删除）实测两节点能组成集群，`license info` 为 `type: community`。

### 3.7 Redis 死连接检测

| 命令 | 结果 |
|---|---|
| 本机 `mvn -q -pl conduit-common -Dtest='DeadPeerHandlerTest,RedisDeadPeerConfigurationTest' test` | 6 + 6 通过（本轮先实现后写测试，未严格先红后绿） |
| 测试机 `-B verify -pl conduit-common -Dit.test=RedisDeadPeerIT -Dtest=NoUnit`（`61bec98`） | 33 秒，2 通过：容器从网络摘除（无 RST）后约 3.7 秒判定失联并重连；对照项（未启用）10 秒内不断开 |
| 测试机 `-B test -pl conduit-common,conduit-server,conduit-transport -am`（`61bec98`） | common 28、transport 194、server 2,463 单元通过，BUILD SUCCESS |

### 3.8 `check.py`

| 命令（本机） | 结果 |
|---|---|
| `python -m py_compile check.py` | 通过 |
| `python check.py --env .env.example`（本机无 Docker） | 七项均打印「取不到」，EXIT=1，无异常栈（预期） |
| `python check.py --self-test` | 4 项 PASS（含 EMQX 5.10.5 真实 `cluster status` 输出样例，节点名已换为文档地址） |

patronictl、HAProxy CSV、XINFO / SENTINEL 的解析只用合成输入核对过。

## 4. 全量回归（本任务）

- 代码版本：`5e9503f`（本任务只改文档，代码与该提交相同）。
- 命令（测试机 Maven 容器，ci 脚本归档已提交 HEAD）：`mvn -B verify -pl conduit-common,conduit-server,conduit-transport -am`，超时 3,600 秒。
- 结果：exit 0，BUILD SUCCESS。Maven 计时 07:06，含上传与解压的总耗时 430 秒。

| 模块 | 单元测试（surefire） | 集成测试（failsafe） |
|---|---|---|
| conduit-common | 28 通过 | 34 通过（含 RedisReplicaAckIT 6、RedisDeadPeerIT 2） |
| conduit-transport | 194 通过 | 19 通过 |
| conduit-server | 2,463 通过 | 331 通过（含 ReplayApiIT 9、ReplayIT 3、ReplayJobStoreIT 6、ReplayRunnerIT 3、ThroughputClusterIT 4、PlatformOverviewApiIT 2、AdminBootstrapIT 3） |
| 合计 | 2,685，0 失败 0 错误 0 跳过 | 384，0 失败 0 错误 0 跳过 |

架构测试 `ComponentConstructorArchitectureTest`、`InterceptorIgnoreArchitectureTest` 通过。日志中的 WARN 均为用例故意制造的故障（如「模拟 InfluxDB 短暂不可用」的退避重试、历史查询 InfluxDB 不可达）与测试环境无 Prometheus 注册表的提示，不是失败。conduit-simulator、conduit-e2e 不在本次范围（本分支未改动）。前端在此轮之前未改动；终审修复轮改了平台首页吞吐文案与类型注释，前端测试见第 7 节。

## 5. 未执行的测试

| 项目 | 原因 |
|---|---|
| 三节点真实部署 | 需要三台空闲主机，所有者决定资源空闲时再做；交接见 `docs/handoffs/2026-12-03-distributed-deployment-drill.md` |
| 故障演练（节点 1 / 2 / 3 × `compose stop` / 关闭 VM） | 同上；步骤与通过标准见 `deploy/distributed/README.md` 第 5 节 |
| 1 节点对 3 节点吞吐对比 | 需要整段空闲资源与独立发压机，同上 |
| e2e（`-Pe2e`，`ReliabilityE2EIT`） | 本分支未改 transport 与 EMQX 交互逻辑，新选项缺省不启用；e2e 需独占测试机较长时间，未在本分支运行 |
| Redis 主从 + 哨兵切换下的 replica-acks 与 NOSCRIPT 验证 | 无对应 IT，留给演练 |
| 两个真实 server 进程并发首次启动 | 只有单元测试 |

没有执行的项不得视为通过。演练结果写入 `docs/test-reports/YYYY-MM-DD-distributed-drill.md`。

## 6. 警告与日志

- 各任务的测试机日志位于本地临时目录 `ci-logs/`（不入库）；全量运行日志同上。
- 已知偶发风险：`ReplayRunnerTest` 心跳中止用例与 `RedisReplicaAckIT` 不阻塞用例依赖真实时间（4 秒 / 500 ms 上限），负载很高的机器上可能偶发失败。

## 7. 终审修复轮

终审结论「修复后可合并」，本轮一次修完。代码提交：`6e242cf`（吞吐采样改用索引并原子发布）、`984c381`（前端吞吐文案）、`26bf389`（Redis 复制积压与输出缓冲、CLAUDE.md 与 web.Dockerfile 小修）、`8806e4e`（总线复制确认参数校验、管理员初始化日志顺序）、`443f253`（spec / 计划去掉内部主机编号）。

**改动要点**
- 平台吞吐不再 `SCAN` 全库：全部实例明细放在一个 hash `conduit:throughput:instances`，每次采样一个 Lua 脚本（`throughput-publish.lua`）原子地写本实例字段、续期 hash（30 秒）、汇总并更新峰值；`at` 取 Redis 服务端时钟，超过 30 秒的字段剔除；格式不对的字段删除；正常停止时删除本实例字段。任何运行时异常都退回本进程口径。旧 `throughput-peak.lua` 删除。
- 分布式部署 Redis：`repl-backlog-size` 512mb、`client-output-buffer-limit replica 1gb 512mb 120`（`.env` 可调），README / CLAUDE.md 写明 `NOREPLICAS` 会拒绝一切写入，演练增加「挂一台后重启存活从库」步骤。
- `conduit.bus.replica-acks` 为负、`replica-ack-timeout` 非正时绑定即失败。

**实际执行**

| 命令 | 结果 |
|---|---|
| 本机 `mvn -q -pl conduit-server -am -Dtest=ThroughputSamplerTest ... test`（实现前） | 编译失败（新常量 `INSTANCES_KEY` 不存在，预期的红） |
| 同上（实现后） | 14 通过（新增：一次脚本往返且从不 SCAN / KEYS、任意运行时异常与应答格式不对时退回本进程、合计未知保持 null、停止时删除本实例字段且容忍 Redis 出错） |
| 本机 `mvn -q -pl conduit-common -Dtest=MessageBusPropertiesTest test` | 实现前 3 项中 2 项失败（预期的红）；实现后 3 通过 |
| 本机 `mvn -q -pl conduit-server -am -Dtest=AdminBootstrapTest test` | 新用例实现前失败（重读为空时仍记「已被别的实例创建」）；实现后 7 通过 |
| 本机 `npx vitest run src/views/PlatformHomeView.spec.ts`（旧组件 + 新断言） | 「renders the throughput row」失败（预期的红） |
| 本机 `npm test`（`vitest run`，实现后） | 71 个文件、476 项全部通过，42.7 秒 |
| 测试机 `-B verify -pl conduit-server -am -Dit.test=ThroughputClusterIT,PlatformOverviewApiIT ...`（`6e242cf`） | ThroughputClusterIT 8、PlatformOverviewApiIT 2 通过，57 秒（首次因缺 `-Dfailsafe.failIfNoSpecifiedTests=false` 在根工程报「无匹配用例」失败，属命令错误，已补参数重跑） |
| 测试机 `-B verify -pl conduit-common,conduit-server -am -Dit.test=ThroughputClusterIT,PlatformOverviewApiIT,RedisReplicaAckIT ...`（`443f253`） | RedisReplicaAckIT 6、ThroughputClusterIT 8、PlatformOverviewApiIT 2 通过，68 秒 |
| 测试机 `deploy/distributed/tests/render-configs.sh`（工作区副本，全新临时目录，一次性容器） | PASS，EXIT=0，ok 481 项（新增：三个节点编排中的积压与输出缓冲变量；Redis 以渲染配置启动后回读 `repl-backlog-size=536870912`、`slave 1073741824 536870912 120`）。之后核对无残留测试容器与临时目录，删除本次新拉的 haproxy / etcd / alpine 镜像，镜像列表与运行前一致 |
| 测试机全量 `-B verify -pl conduit-common,conduit-server,conduit-transport -am`（`443f253`） | exit 0，BUILD SUCCESS，Maven 计时 06:21（含上传 383 秒）。单元：common 31、transport 194、server 2,468，共 2,693；集成：common 34、transport 19、server 335，共 388；均 0 失败 0 错误 0 跳过 |

ThroughputClusterIT 新增覆盖：一个实例速率未知、另一个已知时合计取已知值；过期字段（服务端时刻早于 30 秒前）不计入并被删除；格式不对的字段跳过；hash 始终带过期时间、停止后本实例退出合计；`CONFIG RESETSTAT` 后两次采样，`INFO commandstats` 中没有 `cmdstat_scan` 与 `cmdstat_keys`。用例前停掉上下文中真实的采样器 bean、用例后再启动，避免它的明细混入合计。

**未执行**：Redis 全量同步拒写窗口、积压是否足以让短暂断开走增量同步，只能在三机演练中实测（README 第 5.1 节步骤 4）。
