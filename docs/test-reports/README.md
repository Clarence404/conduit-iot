# 测试报告索引

每次实际执行的测试、压测、演练与排查各有一份报告，文件名 `YYYY-MM-DD-<主题>.md`。报告记录的是当时的版本与结果，**现在的行为以仓库根 `CLAUDE.md` 为准**。

- 按功能找设计、计划与报告的对应关系，看 [`../superpowers/README.md`](../superpowers/README.md)；本页列出全部报告。
- 新写一份报告时，在下面对应分类里按日期加一行。
- 想知道现在能扛多大量：看 `CLAUDE.md`「容量结论」，再看它引用的报告；压测方法见 [`../script/loadtest/README.md`](../script/loadtest/README.md)。

## 功能测试与验收（按版本）

| 日期 | 报告 |
|---|---|
| 2026-10-20 | [V0.2-R2 端到端可靠上报](2026-10-20-reliable-uplink.md) |
| 2026-10-20 | [V0.2-R3 遥测重放](2026-10-20-telemetry-replay.md) |
| 2026-10-22 | [V0.3-A 租户隔离加固](2026-10-22-tenant-isolation.md) |
| 2026-10-26 | [V0.3-B1 组织模型](2026-10-26-v0.3b-b1-organization.md) |
| 2026-10-26 | [V0.3-B2 项目与站点授权](2026-10-26-authorization-kernel.md) |
| 2026-10-26 | [V0.3-B2 自定义角色与项目成员](2026-10-26-custom-roles-project-members.md) |
| 2026-10-26 | [历史曲线的缺测与零值修复](2026-10-26-history-null-zero.md) |
| 2026-10-27 | [V0.3-B3 会话与邀请](2026-10-27-identity-governance.md) |
| 2026-10-27 | [历史查询文件扫描上限：根因与实测](2026-10-27-history-scan-limit.md) |
| 2026-10-28 | [入库端到端延迟指标](2026-10-28-ingest-latency.md) |
| 2026-10-29 | [平台首页「实时吞吐」](2026-10-29-platform-throughput-overview.md) |
| 2026-10-30 | [MQTT 鉴权按原因计数](2026-10-30-mqtt-auth-deny-reasons.md) |
| 2026-10-30 | [模拟器排除压测产品](2026-10-30-simulator-exclude-loadtest-product.md) |
| 2026-11-25 | [V0.4-A1 设备指令](2026-11-25-v0.4a1-device-commands.md) |
| 2026-12-03 | [V0.4-A2 设备影子](2026-12-03-v0.4a2-device-shadow.md) |
| 2026-12-03 | [V0.4-A3 批量任务](2026-12-03-v0.4a3-batch-jobs.md) |
| 2026-12-04 | [V0.4-B 设备开通与凭据](2026-12-04-v0.4b-device-provisioning.md) |
| 2026-12-04 | [V0.4-C OTA 固件升级](2026-12-04-v0.4c-ota.md)（含「选中即上传」） |
| 2026-12-10 | [V0.5-A 按设备分区与规则运行时](2026-12-10-v0.5a-device-partitioning.md)（含回归压测） |
| 2026-12-11 | [V0.5-B 规则与告警](2026-12-11-v0.5b-rules-alarms.md) |
| 2026-12-14 | [V0.4-D 网关与子设备](2026-12-14-v0.4d-gateway-subdevices.md)（含回归压测） |
| 2026-12-15 | [V0.6-A 资产工作台与仪表盘](2026-12-15-v0.6a-assets-dashboards.md) |
| 2026-12-16 | [V0.6-B 告警处理与 CSV 导出](2026-12-16-v0.6b-alarm-workbench-export.md) |
| 2026-12-22 | [V0.6-C 报表计划](2026-12-22-v0.6c-report-schedules.md) |
| 2026-12-23 | [V0.7-A 开放 API](2026-12-23-v0.7a-open-api.md)（含接口文档页、接入中心） |
| 2026-12-23 | [国际化 A：界面与报错](2026-12-23-i18n-a.md) |
| 2026-12-24 | [V0.7-A 补充：平台密钥](2026-12-24-platform-api-keys.md) |
| 2026-12-24 | [国际化 B：告警说明、邮件、CSV、报表与接入文档](2026-12-24-i18n-b.md) |
| 2026-12-24 | [V0.7-B 第一批：事件推送](2026-12-24-v0.7b-webhooks.md) |
| 2026-12-25 | [V0.7-B 第二批：数据转发](2026-12-25-v0.7b-data-forwarding.md) |
| 2026-12-25 | [V0.7-C 配置迁移](2026-12-25-v0.7c-config-transfer.md) |
| 2026-12-25 | [侧栏菜单调整](2026-12-25-sidebar-menu.md) |
| 2026-12-25 | [V0.8-A 自动备份与恢复](2026-12-25-v0.8a-backup-restore.md) |
| 2026-12-25 | [V0.8-C Kubernetes 部署](2026-12-25-v0.8c-kubernetes.md) |
| 2026-12-28 | [V0.8-B 监控告警](2026-12-28-v0.8b-monitoring-alerts.md) |
| 2026-12-28 | [首页与平台首页改版](2026-12-28-home-overview.md) |
| 2026-12-31 | [V1.1-D 接入协议与 CoAP 上报](2026-12-31-v1.1d-coap-uplink.md) |
| 2026-12-30 | [V1.1-C OPC UA 采集](2026-12-30-v1.1c-opcua-collector.md) |
| 2026-12-29 | [V1.1-B Modbus 采集](2026-12-29-v1.1b-modbus-collector.md) |
| 2026-12-29 | [V1.1-A HTTP 上报](2026-12-29-v1.1a-http-uplink.md) |
| 2026-12-29 | [V0.8-D 稳固性：断开停用设备、在线核对、清理消费者、加密接入](2026-12-29-v0.8d-hardening.md) |
| 2026-12-29 | [V0.5-C 计算字段](2026-12-29-v0.5c-computed-fields.md) |

## 压测与性能

| 日期 | 报告 |
|---|---|
| 2026-10-27 | [吞吐上限定位、根因与修复](2026-10-27-load-test-and-pipeline-ceiling.md) |
| 2026-10-28 | [阶梯加压至失效](2026-10-28-capacity-and-bottleneck.md)（第 6 节有自我更正） |
| 2026-10-28 | [出口侧瓶颈对照与内存上限缺陷](2026-10-28-throughput-ab.md) |
| 2026-10-28 | [容量参数与内存上限改动验证](2026-10-28-capacity-fix-verification.md) |
| 2026-10-28 | [入库瓶颈：每条消息两次 Redis 往返](2026-10-28-pipeline-redis-roundtrips.md) |
| 2026-10-28 | [Redis 往返批量化验证](2026-10-28-pipeline-batch-redis.md) |
| 2026-10-29 | [批量化之后的入库能力](2026-10-29-capacity-after-batching.md)（**容量结论当日已作废**） |
| 2026-10-29 | [单机压测机不崩溃的最大吞吐](2026-10-29-vm-max-throughput.md) |
| 2026-10-30 | [12,000 条/秒时 CPU 花在哪里](2026-10-30-cpu-breakdown-12k.md) |
| 2026-10-30 | [900 台持续压测：文件描述符上限与 CPU 瓶颈](2026-10-30-soak-900-devices.md) |
| 2026-10-30 | [拆分部署设备数阶梯，每台每 10 秒 1 条](2026-10-30-device-ladder-split.md) |
| 2026-10-30 | [拆分部署设备数阶梯，每台每秒 1 条](2026-10-30-ladder-1s.md) |
| 2026-10-30 | [网卡接收环与鉴权超时调整后的复测](2026-10-30-ring-timeout-retest.md) |
| 2026-11-01 | [每台每秒 1 条，继续向上探测](2026-11-01-ladder-1s-higher.md) |
| 2026-11-02 | [EMQX host 网络：配置验证与过程记录](2026-11-02-emqx-host-network.md)（结论见下一份） |
| 2026-11-02 | [EMQX host 与 bridge 网络对照：最终报告](2026-11-02-emqx-network-ab-results.md) |
| 2026-11-12 | [1,000 台逐档提速，测接入 QPS 与入库 TPS](2026-11-12-qps-tps-1k-devices.md) |
| 2026-11-12 | [1,000 台持续提速直到崩溃](2026-11-12-stress-to-failure.md) |
| 2026-11-13 | [独立部署的 EMQX 会话上限](2026-11-13-standalone-session-limits.md) |
| 2026-11-13 | [连接形态对照与真实设备画像](2026-11-13-loadtest-methods-3-4.md)（对外容量口径） |
| 2026-11-14 | [与 ThingsBoard 同机对照](2026-11-14-thingsboard-comparison.md) |
| 2026-11-16 | [集中上线、断网补传与 RPS 对照](2026-11-16-connect-storm-outage-replay.md) |
| 2026-11-16 | [transport 内部监听器验收](2026-11-16-transport-internal-listener.md) |
| 2026-11-19 | [transport 身份池多活验收](2026-11-19-transport-multi-active.md) |
| 2026-12-02 | [G1、Redis 连接池与身份数 K 对照](2026-12-02-perf-gc-redis-pool-k.md) |
| 2026-12-28 | [历史数据小时汇总：速度、2.5 万台压测与发现的问题](2026-12-28-history-rollup.md) |
| 2026-12-28 | [近 30 天历史曲线很慢：原因与第一步改进](2026-12-28-history-query-speed.md) |

## 可靠性、故障排查与技术验证

| 日期 | 报告 |
|---|---|
| 2026-10-19 | [Redis、EMQX、InfluxDB 断电与强杀后丢不丢数据](2026-10-19-durability-validation.md)（工具见 [`script/durability/`](../script/durability/)） |
| 2026-10-26 | [演示环境数据停止更新的排查与恢复](2026-10-26-telemetry-freshness.md) |
| 2026-10-28 | [EMQX 磁盘持久会话卡死：机制与对比实验](2026-10-28-emqx-durable-session-wedge.md) |
| 2026-10-28 | [上一项的修复验证](2026-10-28-session-wedge-fix-verification.md) |
| 2026-10-30 | [鉴权回调「长连接半开」排查](2026-10-30-auth-timeout-investigation.md) |
| 2026-11-17 | [EMQX 直写 Kafka 能否替代 transport](2026-11-17-emqx-kafka-sink-spike.md) |
| 2026-11-17 | [直写 Kafka 与直写 Redis 对照](2026-11-17-transport-necessity.md)（最终决定保留 transport） |
| 2026-12-25 | [EMQX 5.8.9 交接与故障场景验证](2026-12-25-emqx-589-handover.md) |
| 2026-12-28 | [规则流停止处理但租约不放：原因与修复](2026-12-28-rule-stream-stall.md) |

## 部署、演练与演示数据

| 日期 | 报告 |
|---|---|
| 2026-10-20 | [演示数据种子](2026-10-20-demo-seed.md) |
| 2026-10-20 | [演示数据版本发布与烟测](2026-10-20-demo-release.md) |
| 2026-10-26 | [组织演示种子](2026-10-26-organization-demo-seed.md) |
| 2026-10-26 | [缺测与零值对照演示](2026-10-26-null-zero-demo.md) |
| 2026-10-29 | [性能看板重排](2026-10-29-grafana-dashboard-regroup.md) |
| 2026-10-30 | [拆分部署验证](2026-10-30-split-deployment.md) |
| 2026-12-03 | [分布式部署：代码与部署包测试](2026-12-03-distributed-deployment.md) |
| 2026-12-25 | [分布式部署三机故障演练](2026-12-25-distributed-drill.md) |

## 仓库与工具

| 日期 | 报告 |
|---|---|
| 2026-10-20 | [Maven 命名](2026-10-20-maven-branding.md) |
| 2026-10-20 | [README 架构图换成 SVG](2026-10-20-readme-svg.md) |
| 2026-10-29 | [本机多 CLI 编排工具 Hive 试装](2026-10-29-hive-local-orchestration.md) |
