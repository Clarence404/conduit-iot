# 交接：分布式部署三机部署、故障演练与吞吐对比（2026-12-03）

状态：**已完成**（2026-12-25）。三机部署与故障演练见 [演练报告](../test-reports/2026-12-25-distributed-drill.md)；吞吐对比没有做，等有三台真实主机时再做。以下为演练前的记录。

## 1. 目标与完成标准

- 目标：在三台主机上按 `deploy/distributed/README.md` 拉起一套 Conduit，验证「挂任意一台业务照常」与「加机器吞吐上升」。
- 完成标准：
  - 演练逐项满足 spec 第 11 节 / 包 README 第 5.2 节的通过标准（VIP 5 秒内漂移；PostgreSQL / Redis 主库失效 30 秒内自动切换且 API 可写；失效节点设备 60 秒内经 VIP 重连；带 `id` 的设备计数守恒零丢失；不带 `id` 的丢失条数如实记录；节点 1 失效时积压增长、恢复后回落；恢复后自动重新加入集群）。节点 1、2、3 各做 `docker compose stop` 与关闭 VM 两种停法。
  - 吞吐对比：三节点对只开节点 1 的 EMQX / transport / server，按 `docs/script/loadtest/README.md` 的计数守恒判据给出无损入库 TPS。
  - 结果写入 `docs/test-reports/YYYY-MM-DD-distributed-drill.md`，并在 `docs/test-reports/2026-12-03-distributed-deployment.md` 第 5 节补链接。
- 授权范围：所有者 2026-12-03 批准设计并要求「先实现，部署与演练待资源空闲时进行」。**部署与演练本身尚未获授权开始**，开工前先问所有者用哪三台、哪台当节点 1、哪台当发压机、已有服务停不停（spec 第 10 节第 9 条）。
- 明确不做：InfluxDB 高可用（所有者 2026-12-03 决定不做）；第 4 台扩容节点、从现有部署迁移数据、Kubernetes（spec 第 2 节非目标）。

## 2. 版本与状态（核实时间 2026-12-25）

- 代码已在 main（`053e155`，已推送），包含到 V0.7-C 的全部功能，数据库迁移到 V36。
- 静态校验 2026-12-25 用 `053e155` 重跑：`tests/render-configs.sh` 487 项通过、`tests/render-web.sh` 通过，只用一次性容器，测试机原有容器没有变化。
- 没有任何主机运行 `deploy/distributed`。现有拆分部署照常运行。

## 3. 已完成与证据

- 代码：总线复制确认 `conduit.bus.replica-acks`、Redis 死连接检测 `conduit.redis.dead-peer-timeout`、重放任务存 PostgreSQL（V13）、全集群平台吞吐、管理员并发初始化、web 镜像 `CONDUIT_API_UPSTREAM`。
- 部署包：`deploy/distributed/`（compose、`.env.example`、各组件模板、`check.py`、`tests/render-configs.sh`、README）。
- 证据：`docs/test-reports/2026-12-03-distributed-deployment.md`（各任务实际执行的测试与全量回归）。
- 文档：CLAUDE.md 1.2「部署形态」「deploy/distributed」「遥测重放」「平台吞吐」「消息总线」、第 4 节；README 部署形态；`docs/images/distributed-deployment.svg`；roadmap V0.8。

## 4. 未完成与不确定项

1. 三机部署、演练、吞吐对比：未执行。
2. `check.py` 中 patronictl、HAProxy CSV、XINFO / SENTINEL 的解析只用合成输入核对过（EMQX 成员解析已用真实输出核对）；首次部署时先看一眼输出是否匹配。
3. 只靠推断、未实测：EMQX 对端失联判定时间（`dist_net_ticktime`）、断电后 Redis 切换的整体时间线（估算 10～15 秒）、etcd 丢盘后的成员替换步骤。
4. keepalived 为抢占模式：高优先级节点恢复后抢回 VIP，经 VIP 的设备会再重连一次（演练时计入「恢复」）。
5. 经 HAProxy 的设备，`clientIp` 显示为 HAProxy 节点地址（未启用 PROXY protocol）。

## 5. 下一步（可直接执行）

1. 征得所有者同意并确定三台主机、节点 1、发压机后，在三台上准备 `deploy/` 目录（仓库检出或 `deploy/package.sh` 打包）。
2. 按包 README 第 2 节放行防火墙（含 4370、5369、VRRP 协议 112），确认三台时钟同步。
3. 按包 README 第 3 节编辑 `.env`、先节点 1（`docker compose --profile node1 up -d --build`）再节点 2、3。
4. 每台运行 `python check.py --env .env`，预期：VIP 只在一台、EMQX `running_nodes` 3、Patroni 一个 Leader、哨兵从库 2 / 哨兵 3、transport 身份 6 / 5 / 5、HAProxy 后端全 UP。
5. 按包 README 第 5 节演练（发压机不得是集群节点，设备经 VIP，一半带 `id`），逐项记录实际耗时与守恒结果。
6. 按包 README 第 7 节做吞吐对比（设备直连三个 EMQX，不经 VIP）。
7. 写演练报告，更新本交接为「已完成」并链接报告与提交。

回滚：各节点 `docker compose [--profile node1] down`；数据卷以 `conduit-dist_` 开头，确认不再需要后再删。不影响独立 / 拆分部署的容器与数据卷（端口须事先错开，见包 README 第 7 节）。

## 6. 所有者决定

- EMQX 5.10.5 镜像自带社区许可写明多节点集群（> 1 个节点）需要商业许可；实测技术上能组网（`license info` 为 `type: community`）。2026-12-03 所有者决定：项目不处理 EMQX 集群许可，部署包照常提供三节点集群配置；多节点集群的商业许可由使用者自行购买，不需要时可只用单节点。InfluxDB 维持单节点。

## 7. 凭据

- 不在仓库与本文件中记录任何口令、令牌、密钥或地址。
- 各节点的口令（PostgreSQL、Patroni REST、EMQX 控制台与 API key、`EMQX_NODE_COOKIE`、`CONDUIT_JWT_SECRET`、内部 token、VRRP 口令、平台管理员）都在该节点 `deploy/distributed/.env` 中，由所有者生成（例如 `openssl rand -hex 32`），三台除本节点三项外必须一致；在主机上就地读取，不外传、不打印。
- 主机访问方式（SSH 或 Docker API）向所有者确认。

## 8. 准备情况与建议方案（2026-12-25）

**现有三台虚拟机的问题**
- 一台承载拆分部署的 EMQX 和多个与本项目无关的服务：它的 EMQX 占着固定的集群端口 4370 / 5369，必须先停；对它断电会连带中断那些服务，还可能损坏它们的数据。
- 一台是演示环境与集成测试机，断电同样有数据风险。
- 三台各 8 GB，同时开超过宿主机（32 GB，日常只剩约 3～4 GB）能承受的范围，压测已证明宿主机争用会使结果失真。

**建议**：新建三台专用虚拟机（各 4 核；节点 1 内存 5 GB，节点 2、3 各 4 GB，合计 13 GB，磁盘合计约 60 GB），演练期间挂起现有虚拟机，结束后恢复。断电只影响新机器，也便于反复重做。

**演练用的 `.env` 调整**（内存小、负载低，正式部署仍用缺省值）：`REDIS_REPL_BACKLOG_SIZE=64mb`、`REDIS_REPLICA_OUTPUT_BUFFER_LIMIT=256mb 128mb 60`、`INFLUX_MEM_LIMIT=1536m`；先不开观测栈里的 Grafana 与 Prometheus，用 `check.py` 与接口探测记录耗时。缩小后的 Redis 缓冲会使「重启存活从库」那一步更容易走全量同步，报告里注明。

**分两次做**
1. 功能演练：1,000 台、每秒合计 1,000 条、一半带 `id`，三个节点各两种停法共 6 轮，加「重启存活从库」。安装与验证约 2 小时，演练约 2 小时。
2. 吞吐对比（1 节点对 3 节点）：三台虚拟机与发压程序挤在同一台电脑上，测的是这台电脑的上限，不能说明加机器的收益。建议不在本机做，等有三台真实主机时再做。
