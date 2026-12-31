# 设计与实施计划索引

本目录存放每次升级的设计（spec）与实施计划（plan），由 superpowers 的 brainstorming / writing-plans 流程生成，按项目约定每次升级都要有。

## 命名规则

| 类型 | 目录 | 文件名 | 说明 |
|---|---|---|---|
| 设计 | `specs/` | `YYYY-MM-DD-conduit-<主题>-design.md` | 日期取设计定稿当天 |
| 实施计划 | `plans/` | `YYYY-MM-DD-conduit-<主题>.md` | **日期与主题和对应设计相同**，一眼能配对；分阶段的加后缀，如 `-p1-backend-core`、`-b2-kernel` |
| 测试计划 | `plans/` | `YYYY-MM-DD-conduit-<主题>-test-plan.md` | 压测或验证的方法与判据，结果写测试报告 |
| 技术验证 | `plans/` | `YYYY-MM-DD-conduit-<主题>-spike.md` | 一次性的可行性验证 |

- `<主题>` 用小写英文与连字符，带版本号的写成 `v0.4a1-device-commands` 这样。
- 每份设计开头都有一行 `状态`：定稿待实施 / 已实施（日期）/ 部分实施 / 搁置，并链接测试报告。实施后、推翻后都要同步改这一行和下表。
- 测试结果不写在这里，写 `docs/test-reports/`；跨任务未完成的工作写 `docs/handoffs/`。

## 索引

状态以各设计开头的状态行为准，下表随之更新。测试报告在 `docs/test-reports/`。

### V0.1～V0.2：主链路、物模型、多租户、可靠性

| 日期 | 主题 | 设计 | 计划 | 状态 | 测试报告 |
|---|---|---|---|---|---|
| 10-14 | V0.1 主链路 | [设计](specs/2026-10-14-conduit-v0.1-design.md) | [P1 后端主干](plans/2026-10-14-conduit-v0.1-p1-backend-core.md) · [P2 server](plans/2026-10-14-conduit-v0.1-p2-server.md) · [P3 模拟器 / 前端 / 部署](plans/2026-10-14-conduit-v0.1-p3-simulator-frontend-deploy.md) | 已实施 | — |
| 10-15 | 前端体验优化 | [设计](specs/2026-10-15-conduit-ui-refresh-design.md) | [计划](plans/2026-10-15-conduit-ui-refresh.md) | 已实施 | — |
| 10-15 | V0.2-A 物模型与编解码 | [设计](specs/2026-10-15-conduit-v0.2a-thing-model-design.md) | [计划](plans/2026-10-15-conduit-v0.2a-thing-model.md) | 已实施 | — |
| 10-15 | V0.2-B 历史查询与曲线 | [设计](specs/2026-10-15-conduit-v0.2b-history-design.md) | [计划](plans/2026-10-15-conduit-v0.2b-history.md) | 已实施 | — |
| 10-16 | 部署包整理 | [设计](specs/2026-10-16-conduit-deploy-packages-design.md) | [计划](plans/2026-10-16-conduit-deploy-packages.md) | 已实施 | — |
| 10-16 | V0.2-C 多租户与用户 | [设计](specs/2026-10-16-conduit-v0.2c-tenants-users-design.md) | [计划](plans/2026-10-16-conduit-v0.2c-tenants-users.md) | 已实施 | — |
| 10-16 | V0.2-R 可靠性加固 | [设计](specs/2026-10-16-conduit-v0.2r-reliability-design.md) | [计划](plans/2026-10-16-conduit-v0.2r-reliability.md) | 已实施（磁盘持久会话部分已由 10-28 推翻） | — |
| 10-20 | 演示数据种子 | [设计](specs/2026-10-20-conduit-demo-seed-design.md) | — | 已实施 | [demo-seed](../test-reports/2026-10-20-demo-seed.md) |
| 10-20 | V0.2-R2 端到端可靠上报 | [设计](specs/2026-10-20-conduit-reliable-uplink-design.md) | — | 已实施 | [reliable-uplink](../test-reports/2026-10-20-reliable-uplink.md) |
| 10-20 | V0.2-R3 遥测重放 | [设计](specs/2026-10-20-conduit-telemetry-replay-design.md) | [计划](plans/2026-10-20-conduit-telemetry-replay.md) | 已实施（12-03 任务改存 PostgreSQL） | [telemetry-replay](../test-reports/2026-10-20-telemetry-replay.md) |

### V0.3：SaaS 基座与安全边界

| 日期 | 主题 | 设计 | 计划 | 状态 | 测试报告 |
|---|---|---|---|---|---|
| 10-19 | 计算字段（原 V0.3-A） | [设计](specs/2026-10-19-conduit-v0.3a-computed-properties-design.md) | — | 搁置，并入 V0.5 | — |
| 10-22 | V0.3-A 租户隔离加固 | [设计](specs/2026-10-22-conduit-tenant-isolation-design.md) | — | 已实施 | [tenant-isolation](../test-reports/2026-10-22-tenant-isolation.md) |
| 10-26 | V0.3-B 组织模型与 RBAC | [设计](specs/2026-10-26-conduit-v0.3b-organization-rbac-design.md) | [B2 授权内核](plans/2026-10-26-conduit-v0.3b-organization-rbac-b2-kernel.md) | B1～B3 已实施，B4 审计暂缓 | [B1 组织](../test-reports/2026-10-26-v0.3b-b1-organization.md) · [B2 授权](../test-reports/2026-10-26-authorization-kernel.md) · [自定义角色](../test-reports/2026-10-26-custom-roles-project-members.md) · [B3 身份治理](../test-reports/2026-10-27-identity-governance.md) |
| 10-26 | 历史查询扫描上限 | — | [计划](plans/2026-10-26-conduit-history-query-limits.md) | 第一、二阶段已实施 | [history-scan-limit](../test-reports/2026-10-27-history-scan-limit.md) |

### 接入链路、容量与部署

| 日期 | 主题 | 设计 | 计划 | 状态 | 测试报告 |
|---|---|---|---|---|---|
| 10-28 | EMQX 会话楔死修复 | [设计](specs/2026-10-28-conduit-emqx-session-wedge-fix-design.md) | [计划](plans/2026-10-28-conduit-emqx-session-wedge-fix.md) | 已实施 | [验证](../test-reports/2026-10-28-session-wedge-fix-verification.md) |
| 10-29 | transport 共享订阅 | [设计](specs/2026-10-29-conduit-transport-shared-subscription-design.md) | [计划](plans/2026-10-29-conduit-transport-shared-subscription.md) | 已实施，单活部分已被 11-19 多活取代 | [capacity-after-batching](../test-reports/2026-10-29-capacity-after-batching.md) |
| 10-30 | 每台每秒 1 条的设备阶梯 | — | [测试计划](plans/2026-10-30-conduit-device-ladder-1s-test-plan.md) | 暂停，留作后期对比 | [ladder-1s-higher](../test-reports/2026-11-01-ladder-1s-higher.md) |
| 10-30 | 1,000 台逐档提速测 QPS / TPS | — | [测试计划](plans/2026-10-30-conduit-qps-tps-1k-devices-test-plan.md) | 已执行 | [qps-tps-1k-devices](../test-reports/2026-11-12-qps-tps-1k-devices.md) |
| 11-02 | EMQX 宿主机网络对照 | [设计](specs/2026-11-02-conduit-emqx-host-network-design.md) | — | 已验证，未采用 | [emqx-host-network](../test-reports/2026-11-02-emqx-host-network.md) |
| 11-12 | 拆分部署 EMQX 会话改回有上限 | [设计](specs/2026-11-12-conduit-split-emqx-capped-session-design.md) | — | 已实施 | [stress-to-failure](../test-reports/2026-11-12-stress-to-failure.md) |
| 11-12 | 压测方法总计划（四种测法） | — | [测试计划](plans/2026-11-12-conduit-loadtest-methods-test-plan.md) | 已执行 | [loadtest-methods-3-4](../test-reports/2026-11-13-loadtest-methods-3-4.md) |
| 11-16 | transport 内部监听器 | [设计](specs/2026-11-16-conduit-transport-internal-listener-design.md) | [计划](plans/2026-11-16-conduit-transport-internal-listener.md) | 已实施 | [transport-internal-listener](../test-reports/2026-11-16-transport-internal-listener.md) |
| 11-17 | EMQX 直写 Kafka 验证 | — | [验证计划](plans/2026-11-17-conduit-emqx-kafka-sink-spike.md) | 已完成，结论为保留 transport | [emqx-kafka-sink-spike](../test-reports/2026-11-17-emqx-kafka-sink-spike.md) |
| 11-17 | transport 身份池多活 | [设计](specs/2026-11-17-conduit-transport-multi-active-design.md) | [计划](plans/2026-11-17-conduit-transport-multi-active.md) | 已实施（11-19） | [transport-multi-active](../test-reports/2026-11-19-transport-multi-active.md) |
| 12-03 | 三节点分布式部署 | [设计](specs/2026-12-03-conduit-distributed-deployment-design.md) | [计划](plans/2026-12-03-conduit-distributed-deployment.md) | 已实现，2026-12-25 演练通过 | [distributed-deployment](../test-reports/2026-12-03-distributed-deployment.md) |

### V0.4：设备生命周期与控制

| 日期 | 主题 | 设计 | 计划 | 状态 | 测试报告 |
|---|---|---|---|---|---|
| 11-25 | V0.4-A1 单设备指令 | [设计](specs/2026-11-25-conduit-v0.4a1-device-commands-design.md) | [计划](plans/2026-11-25-conduit-v0.4a1-device-commands.md) | 已实施 | [v0.4a1-device-commands](../test-reports/2026-11-25-v0.4a1-device-commands.md) |
| 12-03 | V0.4-A2 设备影子 | [设计](specs/2026-12-03-conduit-v0.4a2-device-shadow-design.md) | [计划](plans/2026-12-03-conduit-v0.4a2-device-shadow.md) | 已实施 | [v0.4a2-device-shadow](../test-reports/2026-12-03-v0.4a2-device-shadow.md) |
| 12-03 | V0.4-A3 批量任务 | [设计](specs/2026-12-03-conduit-v0.4a3-batch-jobs-design.md) | [计划](plans/2026-12-03-conduit-v0.4a3-batch-jobs.md) | 已实施 | [v0.4a3-batch-jobs](../test-reports/2026-12-03-v0.4a3-batch-jobs.md) |
| 12-04 | V0.4-B 设备开通与凭据 | [设计](specs/2026-12-04-conduit-v0.4b-device-provisioning-design.md) | [计划](plans/2026-12-04-conduit-v0.4b-device-provisioning.md) | 已实施 | [v0.4b-device-provisioning](../test-reports/2026-12-04-v0.4b-device-provisioning.md) |
| 12-04 | V0.4-C OTA 固件升级 | [设计](specs/2026-12-04-conduit-v0.4c-ota-design.md) | [计划](plans/2026-12-04-conduit-v0.4c-ota.md) | 已实施 | [v0.4c-ota](../test-reports/2026-12-04-v0.4c-ota.md) |
| 12-07 | 固件包「选中即上传」 | [设计](specs/2026-12-07-conduit-ota-staged-upload-design.md) | [计划](plans/2026-12-07-conduit-ota-staged-upload.md) | 已实施 | [v0.4c-ota 第 5 节](../test-reports/2026-12-04-v0.4c-ota.md) |

### V0.5：规则引擎与告警

| 日期 | 主题 | 设计 | 计划 | 状态 | 测试报告 |
|---|---|---|---|---|---|
| 12-10 | V0.5-A 按设备分区与规则运行时 | [设计](specs/2026-12-10-conduit-v0.5a-device-partitioning-design.md) | [计划](plans/2026-12-10-conduit-v0.5a-device-partitioning.md) | 已实施（2026-12-10），压测待执行 | [v0.5a-device-partitioning](../test-reports/2026-12-10-v0.5a-device-partitioning.md) |
| 12-11 | V0.5-B 规则与告警 | [设计](specs/2026-12-11-conduit-v0.5b-rules-alarms-design.md) | [计划](plans/2026-12-11-conduit-v0.5b-rules-alarms.md) | 已实施（2026-12-14），2026-12-15 终审修复、实测并合入 main | [v0.5b-rules-alarms](../test-reports/2026-12-11-v0.5b-rules-alarms.md) |
| 12-14 | V0.4-D 网关与子设备 | [设计](specs/2026-12-14-conduit-v0.4d-gateway-subdevices-design.md) | [计划](plans/2026-12-14-conduit-v0.4d-gateway-subdevices.md) | 已实施（2026-12-14），2026-12-15 与 V0.5-B 合并（离线规则按接入来源），全量 e2e 18/18、演示部署与回归压测通过 | [v0.4d-gateway-subdevices](../test-reports/2026-12-14-v0.4d-gateway-subdevices.md) |

### V0.6：资产、仪表盘与运营工作台

| 日期 | 主题 | 设计 | 计划 | 状态 | 测试报告 |
|---|---|---|---|---|---|
| 12-15 | V0.6-A 资产工作台与仪表盘 | [设计](specs/2026-12-15-conduit-v0.6a-assets-dashboards-design.md) | [计划](plans/2026-12-15-conduit-v0.6a-assets-dashboards.md) | 已实施（2026-12-16），演示验收接口项通过、界面项待人工 | [v0.6a-assets-dashboards](../test-reports/2026-12-15-v0.6a-assets-dashboards.md) |
| 12-16 | V0.6-B 告警工作台与 CSV 导出 | [设计](specs/2026-12-16-conduit-v0.6b-alarm-workbench-export-design.md) | [计划](plans/2026-12-16-conduit-v0.6b-alarm-workbench-export.md) | 已实施（2026-12-16），演示验收接口项通过、界面观感项待人工 | [v0.6b-alarm-workbench-export](../test-reports/2026-12-16-v0.6b-alarm-workbench-export.md) |
| 12-16 | V0.6-C 报表计划 | [设计](specs/2026-12-16-conduit-v0.6c-report-schedules-design.md) | [计划](plans/2026-12-16-conduit-v0.6c-report-schedules.md) | 已实施（2026-12-22），演示验收接口项通过、界面观感项待人工 | [v0.6c-report-schedules](../test-reports/2026-12-22-v0.6c-report-schedules.md) |

### V0.7：开放平台与集成生态

| 日期 | 主题 | 设计 | 计划 | 状态 | 测试报告 |
|---|---|---|---|---|---|
| 12-23 | V0.7-A 开放 API | [设计](specs/2026-12-23-conduit-v0.7a-open-api-design.md) | [计划](plans/2026-12-23-conduit-v0.7a-open-api.md) | 已实施（2026-12-23），演示验收接口项通过、界面观感项待人工 | [v0.7a-open-api](../test-reports/2026-12-23-v0.7a-open-api.md) |
| 12-23 | V0.7-A 补充：内置接口文档页 | [设计](specs/2026-12-23-conduit-v0.7a-api-docs-page-design.md) | [计划](plans/2026-12-23-conduit-v0.7a-api-docs-page.md) | 已实施（2026-12-23），已并入接入中心「接口文档」标签；单测与构建通过、演示项待部署后核对 | [v0.7a-open-api「内置接口文档页」](../test-reports/2026-12-23-v0.7a-open-api.md) |
| 12-23 | V0.7-A 补充：接入中心 | [设计](specs/2026-12-23-conduit-v0.7a-access-center-design.md) | [计划](plans/2026-12-23-conduit-v0.7a-access-center.md) | 已实施（2026-12-23），单测与构建通过、演示项待部署后核对 | [v0.7a-open-api「接入中心」](../test-reports/2026-12-23-v0.7a-open-api.md) |
| 12-23 | 国际化 A：界面与报错 | [设计](specs/2026-12-23-conduit-i18n-a-ui-errors-design.md) | [计划](plans/2026-12-23-conduit-i18n-a-ui-errors.md) | 已实施（2026-12-23），全量回归通过（既有偶发用例单独重跑通过）、演示验收接口项与界面项通过 | [i18n-a](../test-reports/2026-12-23-i18n-a.md) |
| 12-24 | V0.7-A 补充：平台密钥 | [设计](specs/2026-12-24-conduit-v0.7a-platform-api-keys-design.md) | [计划](plans/2026-12-24-conduit-v0.7a-platform-api-keys.md) | 已实施（2026-12-24），演示与界面验收通过 | [platform-api-keys](../test-reports/2026-12-24-platform-api-keys.md) |
| 12-24 | 国际化 B：告警说明、邮件、导出、报表与文档 | [设计](specs/2026-12-24-conduit-i18n-b-content-design.md) | [计划](plans/2026-12-24-conduit-i18n-b-content.md) | 已实施 | [报告](../test-reports/2026-12-24-i18n-b.md) |
| 12-24 | V0.7-B 第一批：事件推送（Webhook） | [设计](specs/2026-12-24-conduit-v0.7b-webhooks-design.md) | [计划](plans/2026-12-24-conduit-v0.7b-webhooks.md) | 已实施，12-25 合并 | [报告](../test-reports/2026-12-24-v0.7b-webhooks.md) |
| 12-25 | V0.7-B 第二批：设备数据转发（HTTP、Kafka 与 MQTT） | [设计](specs/2026-12-25-conduit-v0.7b-data-forwarding-design.md) | [计划](plans/2026-12-25-conduit-v0.7b-data-forwarding.md) | 已实施，已合并 | [报告](../test-reports/2026-12-25-v0.7b-data-forwarding.md) |
| 12-25 | V0.7-C：配置导入导出 | [设计](specs/2026-12-25-conduit-v0.7c-config-transfer-design.md) | [计划](plans/2026-12-25-conduit-v0.7c-config-transfer.md) | 已实施，已合并 | [报告](../test-reports/2026-12-25-v0.7c-config-transfer.md) |
| 12-25 | V0.8-A：自动备份与恢复 | [设计](specs/2026-12-25-conduit-v0.8a-backup-restore-design.md) | — | 已实施 | [报告](../test-reports/2026-12-25-v0.8a-backup-restore.md) |
| 12-25 | V0.8-C：Kubernetes 部署 | [设计](specs/2026-12-25-conduit-v0.8c-kubernetes-design.md) | — | 已实施 | [报告](../test-reports/2026-12-25-v0.8c-kubernetes.md) |
| 12-28 | V0.8-B：监控告警 | [设计](specs/2026-12-28-conduit-v0.8b-monitoring-alerts-design.md) | — | 已实施 | [报告](../test-reports/2026-12-28-v0.8b-monitoring-alerts.md) |
| 12-28 | 历史数据小时汇总（长时间范围查询提速） | [设计](specs/2026-12-28-conduit-history-rollup-design.md) | — | 已实施 | [第一步](../test-reports/2026-12-28-history-query-speed.md) · [小时汇总](../test-reports/2026-12-28-history-rollup.md) |
| 12-28 | 首页改版 | [设计](specs/2026-12-28-conduit-home-overview-design.md) | — | 已实施 | [home-overview](../test-reports/2026-12-28-home-overview.md) |
| 12-29 | V0.5-C：计算字段、群通知与告警升级 | [设计](specs/2026-12-29-conduit-v0.5c-computed-fields-notify-design.md) | [计划](plans/2026-12-29-conduit-v0.5c-computed-fields-notify.md) | 计算字段已实施；群通知与告警升级不做 | [报告](../test-reports/2026-12-29-v0.5c-computed-fields.md) |
| 12-29 | V0.8-D：稳固性（加密接入、断开停用设备、在线状态核对、清理消费者） | [设计](specs/2026-12-29-conduit-v0.8d-hardening-design.md) | 见设计第 8 节 | 已实施，加密接入的开销未测 | [报告](../test-reports/2026-12-29-v0.8d-hardening.md) |
| 12-29 | V1.1-B：Modbus 采集 | [设计](specs/2026-12-29-conduit-v1.1b-modbus-collector-design.md) | 见设计第 7 节 | 已实施，待真实设备验证 | [报告](../test-reports/2026-12-29-v1.1b-modbus-collector.md) |
| 12-30 | V1.1-C：OPC UA 采集 | [设计](specs/2026-12-30-conduit-v1.1c-opcua-collector-design.md) | 见设计第 10 节 | 已实施，待真实设备验证 | [报告](../test-reports/2026-12-30-v1.1c-opcua-collector.md) |
| 12-31 | V1.1-D：CoAP、LwM2M、MQTT-SN 与私有 TCP | [设计](specs/2026-12-31-conduit-v1.1d-more-protocols-design.md) | 见设计第 12 节 | 接入协议与 CoAP 已实施；LwM2M 待做；MQTT-SN、私有 TCP 等客户或报文 | [报告](../test-reports/2026-12-31-v1.1d-coap-uplink.md) |
| 12-29 | V1.1-A：HTTP 上报 | [设计](specs/2026-12-29-conduit-v1.1a-http-uplink-design.md) | 见设计第 8 节 | 已实施；与 MQTT 同时压零丢失，延迟未达标待复测 | [报告](../test-reports/2026-12-29-v1.1a-http-uplink.md) |
