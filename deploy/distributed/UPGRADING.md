# 分布式部署：版本升级与回滚

部署方式见 [`README.md`](README.md)。逐台升级，一台健康后再升下一台；**跨越下列任一版本时，按对应小节的顺序与额外步骤执行**。按时间倒序排列，连跳多个版本时由旧到新逐节检查。

这里只写分布式部署特有的步骤。没有列出的版本（如历史数据小时汇总、运维告警、自动备份），以及各版本的完整说明，见 [`../standalone/UPGRADING.md`](../standalone/UPGRADING.md)。文中的 spec 在仓库 `docs/superpowers/specs/`，离线包里没有。

## 升级到接入协议与 CoAP 上报（V1.1-D，2026-12-31）

**先升级 server，再升级 transport，最后升级 web 与模拟器**。Flyway V45 给产品加「接入协议」，V46 给演示租户加 3 台用 CoAP 上报的设备。

- 已有产品自动填：有采集点表的填 Modbus 或 OPC UA，改过离线时长的填 HTTP，其余填 MQTT。填得不对的，设备列表会提示「产品设置为…」，到产品里改一下即可，不影响收数据。
- CoAP 默认关闭，打开方法见 [`README.md`](README.md)「CoAP 上报」。web 镜像的连接数上限随之调大，没有打开 CoAP 时没有其他变化。
- 「配置迁移」导出的文件版本升为 6，旧版本读不了；旧文件仍能导入。

**回滚**：先关掉 CoAP，等这些设备变为离线，再换回旧版。旧版不认识 CoAP 设备的在线状态，会一直显示在线。`protocol` 列留在库中，再次升级后继续使用。

## 升级到 OPC UA 采集（V1.1-C，2026-12-30）

**先升级 server，再升级 web 与模拟器**，transport 不变（须已是 V1.1-B）。Flyway V43 加连接、点表与设备设置三张表，V44 给演示租户加 4 台经 OPC UA 采集的水泵。

- 现场的采集程序也要换成新版才能读 OPC UA：停掉它，用新包里的 `conduit-collector.jar` 替换旧的再启动，`collector.properties` 与 `data` 目录保留。没换的照常采集 Modbus，页面上会提示版本太旧。
- 「配置迁移」导出的文件版本升为 5（带 OPC UA 点表），旧版本读不了；旧文件仍能导入。

**回滚**：换回旧版即可。OPC UA 的设备停止采集并变为离线，Modbus 不受影响；三张表留在库中，再次升级后继续使用。

## 升级到 Modbus 采集（V1.1-B，2026-12-29）

**先升级 transport，再升级 server，最后升级 web 与模拟器**：旧 transport 不认识发给采集程序的新条目，会记一条错误并跳过。Flyway V41 加点表与采集地址两张表，V42 给演示租户加 1 台采集网关与 4 台模拟 Modbus 电表。

- 全部升级完再安装采集程序，见 [`../collector/README.md`](../collector/README.md)。不用 Modbus 的部署没有变化。
- 「配置迁移」导出的文件版本升为 4（带点表），旧版本读不了；旧文件仍能导入。

**回滚**：换回旧版即可。采集程序照常上报（走的是原有网关协议），只是改不了配置，也看不到读取情况；两张表留在库中，再次升级后继续使用。

## 升级到 HTTP 上报（V1.1-A，2026-12-29）

**先升级 server，再升级 transport，最后升级 web**，全部完成后才让设备用 HTTP 上报。Flyway V39 给产品加「多久没有上报算离线」，V40 给演示租户加 3 台用 HTTP 上报的设备。

- transport 新增两个变量 `CONDUIT_SERVER_URL`、`CONDUIT_INTERNAL_TOKEN`，编排里已接好，`.env` 不用改。
- HAProxy 新增一条转发，把上报分给三台 transport：三台都要重建 `haproxy` 容器，备机先、持有 VIP 的最后。
- 防火墙要允许三台之间访问 `TRANSPORT_NODE_PORT`（28081）；以前只有监控所在的节点需要访问它。
- 设备密钥随每个请求发送，对外使用前先打开加密接入（见 [`README.md`](README.md)「加密接入」）。
- 「配置迁移」导出的文件版本升为 3，旧版本读不了；旧文件仍能导入。

**回滚**：先回滚 web，再回滚 transport 与 server。用 HTTP 上报的设备会收到 404，数据留在设备本地；还在线的这类设备不会再自动变为离线，再次升级后恢复。

## 升级到断开停用设备与在线状态核对（V0.8-D，2026-12-29）

**先升级 transport，再升级 server**：旧 transport 不认识新的「断开」条目，会记一条错误并跳过，其他功能不受影响。没有数据库改动。

- EMQX 的 API 密钥由只读改为管理员角色，断开设备的接口需要它。要更新整个 `deploy/dev`（编排与 `emqx/` 下的密钥模板都改过），再重建 EMQX 容器，不用清数据；重建时设备会短暂断开。没有重建时，断开设备会失败（transport 日志里有 403），其他功能照常。
- Prometheus 不再需要这个密钥，随编排一起更新。
- server 启动 1 分钟后开始清理消息队列里不再使用的消费者；升级约 10 分钟后开始核对在线状态，第一次可能改正一批以前就错了的设备，离线规则会随之告警。

- 新增可选的加密接入，见 [`README.md`](README.md)「加密接入」。不打开时没有变化。
- 界面「连接参数」里的端口改由 server 给出，不再在打包时固定，`VITE_MQTT_PORT` 已去掉。

**回滚**：先去掉 `.env` 里的 `COMPOSE_FILE`（打开过加密时），再换回旧镜像。

## 升级到计算字段（V0.5-C，2026-12-29）

server、web 与模拟器一起升级；transport 与 EMQX 不变。Flyway V37 给 `product_property` 加公式列，V38 给演示租户加 5 个计算字段。

- 全部 server 升级完之前不要新建计算字段：旧版本不会计算，那段数据会缺。
- 模拟器要一起换：旧模拟器会上报计算字段，每条都被剔除并记入异常数据。
- 「配置迁移」导出的文件版本升为 2，旧版本读不了；旧文件仍能导入。

**回滚**：换回旧版即可。计算字段不再有新数据，已有历史保留；再次升级后自动恢复计算。

## 升级到配置迁移（V0.7-C，2026-12-25）

- 只改 server、web 与 HAProxy（导入路径的等待时间放宽到 300 秒），没有数据库迁移。逐台升级 server，再逐台升级 web，最后逐台重建 HAProxy。
- 回滚见 `deploy/standalone/UPGRADING.md`「升级到配置迁移」。

## 升级到数据转发（V0.7-B 第二批，2026-12-25）

- 只改 server 与 web（Flyway V36 三张表）。逐台升级 server，三台都健康后再逐台升级 web，命令同下；新增可选变量 `CONDUIT_FORWARD_MAX_BACKLOG`（三台写成一样）。三台 server 都升级完再新建转发。
- 积压存 PostgreSQL 主库并同步复制到从库，磁盘按「转发数 × 上限」在每台预留。
- 回滚前先停用全部转发，见 `deploy/standalone/UPGRADING.md`「升级到数据转发」。

## 升级到数据推送（V0.7-B 第一批，2026-12-24）

- 只改 server 与 web（Flyway V35：两张表与告警时间线触发器）。逐台升级 server，三台都健康后再逐台升级 web，命令同下；新增可选变量 `CONDUIT_PUSH_ALLOWED_NETWORKS`（三台写成一样），HAProxy 不改。
- 三台 server 共同发送，同一条由一台认领；请求从当时认领的那台主机发出，对方按来源 IP 放行时须写三台的出口地址。
- 回滚前先停用全部推送，见 `deploy/standalone/UPGRADING.md`「升级到数据推送」。

## 升级到国际化 B：告警说明、邮件、报表与接入文档（2026-12-24）

- 只改 server 与 web（Flyway V34 加宽一列、加一个可空列）。逐台升级 server，三台都健康后再逐台升级 web，命令同下；不新增部署变量，HAProxy 不改。
- 滚动升级期间旧 server 发的邮件与报表仍是中文；回滚不需要处理数据。完整说明见 `deploy/standalone/UPGRADING.md`「升级到国际化 B」。

## 升级到平台密钥（V0.7-A 补充，2026-12-24）

- 只改 server 与 web（Flyway V33 两张新表，无演示数据）。逐台升级 server，三台都健康后再逐台升级 web，命令同下；不新增部署变量，HAProxy 不改。
- 三台 server 全部升级完成之前不要发放平台密钥（旧版一律 401）。回滚后平台密钥失效，表留在库中。完整说明见 `deploy/standalone/UPGRADING.md`「升级到平台密钥」。

## 升级到国际化 A：界面与报错（2026-12-23）

- 只改 server 与 web（Flyway V32 只给 `app_user` 加一列 `locale`，无演示数据）。逐台 `docker compose up -d --build --no-deps conduit-server`，三台都健康后再逐台 `docker compose up -d --build --no-deps conduit-web`；server 与 web 一起升级。不新增部署变量，HAProxy 与 nginx 不改（`Accept-Language` 原样透传）。
- 行为变化：每个错误响应都带 `code`；`detail` 随请求头 `Accept-Language`（首选英文时英文，其余中文）；Spring MVC 校验 / 解析错误改为 400 `INVALID_REQUEST`（带 `path`、中文 `detail`），不合法的分页参数由 500 改为 400；problem 内容类型带 `charset=UTF-8`。滚动升级期间经 HAProxy 分到旧 server 的请求仍按旧行为返回（中文、部分无码），三台升级完再验收英文界面。
- 回滚：逐台回滚 server 与 web，`locale` 列留在库中不再使用。完整说明见 `deploy/standalone/UPGRADING.md`「升级到国际化 A」。

## 升级到开放 API（V0.7-A，2026-12-23）

- 只改 server 与 web（Flyway V31 只含表结构 `api_key`、`api_call_log`，无演示种子）。逐台 `docker compose up -d --build --no-deps conduit-server`，三台都健康后再逐台 `docker compose up -d --build --no-deps conduit-web`；server 与 web 一起升级（新页面依赖新接口）。HAProxy 与 nginx 不改（原样透传 `Authorization`）。
- **三台 server 都升级完成之前不要发放密钥**：旧 server 把 `Bearer cdk_…` 当 JWT 解析失败、返回 401，经 HAProxy 分到旧实例的调用会间歇 401。
- 回滚到 V0.7-A 之前的 server：逐台回滚 server 与 web，两张表与数据留在库中不再使用，已发放的密钥失效（401）。自定义角色若勾选过 `apikey.manage`，旧版界面编辑这类角色会 400；要在旧版编辑，先在 **Patroni 主库**删除这些行（重新升级后需重新勾选）：
  ```bash
  echo "delete from role_permission where permission_code = 'apikey.manage';" \
    | docker exec -i conduit-dist-postgres sh -c 'psql -h /var/run/postgresql -p "$PG_PORT" -U "$POSTGRES_USER" "$POSTGRES_DB"'
  ```
  完整说明见 `deploy/standalone/UPGRADING.md`「升级到开放 API」与 spec 第 13 节。

## 升级到报表计划（V0.6-C，2026-12-22）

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

## 升级到告警工作台与 CSV 导出（V0.6-B，2026-12-16）

- 只改 server 与 web（Flyway V28 只含表结构）。逐台 `docker compose up -d --build --no-deps conduit-server`，三台都健康后再逐台 `docker compose up -d --build --no-deps conduit-web`。
- **三台 server 都升级完成之前不要指派告警**：旧 server 的发件箱发送器不认识 `ASSIGNED` 行，认领到它时会当作「开启」邮件发给该告警的全部收件人（并参与合并）。只有多个 server 滚动升级时存在这个窗口，本包正是这种情况。
- **web 必须随 server 一起升级**：三个导出路径（`/api/v1/device-exports`、`/api/v1/alarms/export`、`/api/v1/telemetry/history/export`）的 `proxy_read_timeout 300s` 与 `proxy_buffering off` 在 web 镜像的 nginx 模板里，旧 web 按默认 60 秒超时。本包的 HAProxy 也对这三个路径放宽到 300 秒（`backend api` / `backend web` 的服务端超时与 `frontend web` 的客户端超时，`haproxy.cfg.tpl` 中 `set-timeout` 三行），改了模板要重建 haproxy 容器（`docker compose up -d --force-recreate --no-deps haproxy`，逐台进行，先做非 VIP 所在的两台）。
- 回滚到 V0.6-B 之前的 server：先停掉三台 server（之后不会再产生指派行），在 **Patroni 主库**（`patronictl list` 中 Leader 所在节点）把待发的指派邮件行标为已发送，否则旧版发送器会把它们当开启邮件群发；再逐台回滚 server 与 web：
  ```bash
  echo "update alarm_notification set status = 'SENT', last_error = 'ROLLBACK', sent_at = now() where event = 'ASSIGNED' and status = 'PENDING';" \
    | docker exec -i conduit-dist-postgres sh -c 'psql -h /var/run/postgresql -p "$PG_PORT" -U "$POSTGRES_USER" "$POSTGRES_DB"'
  ```
  完整说明见 `deploy/standalone/UPGRADING.md`「升级到告警工作台与 CSV 导出」与 spec 第 9 节。

## 升级到按设备分区与规则运行时（V0.5-A，2026-12-10）

- **升级顺序：先三台 server，再三台 transport**（与 V0.4 各版本相反）。逐台执行 `docker compose up -d --build --no-deps conduit-server`，三台都健康后再逐台 `docker compose up -d --build --no-deps conduit-transport`，最后 `docker compose [--profile node1] up -d --build`。新 server 执行 Flyway V21，因旧单流存在而把布局初始化为 `epoch=1, S=16, prevEpoch=0`，入库同时读旧单流与新流；旧 transport 继续写旧单流，新 transport 每 2 秒读布局、改写新流，新旧可以混跑。全部存活 transport 都切换且满 30 秒后旧单流封口，入库确认完毕再过 24 小时自动删除（`check.py` 第 7 项可看封口状态）。
- 先升级了 transport 也不丢数据：没有布局时它继续写旧单流（每分钟一条 WARN）。
- 新 transport 每轮先读布局再做身份分配：第一次读布局成功（读到布局，或确认还没有布局）之前不抢 MQTT 身份，此时的写入失败、不回 PUBACK（每分钟一条 WARN），EMQX 会话里的积压留到读到布局之后再接手；读不到布局（如 Redis 不可用）时该实例不接管任何身份。
- **旧单流封口之后，不得再启动 V0.5-A 之前的 transport 镜像**：旧版只写旧单流 `conduit:stream:up`，封口后没有 server 读它，写入的消息被 PUBACK 后静默丢失。需要回到旧版时按下面「回滚」整体进行。
- **回滚**（只能在旧单流尚未删除时）：停三台 transport → 等全部上行流的入库积压为 0（`check.py` 第 7 项显示「入库已排空：是」；有「lag 未知」的流不算排空，按提示比较 last-delivered-id 与 last-generated-id）→ 回滚三台 server → 回滚 transport → 在 Redis 主库删除 `conduit:bus:layout*`（布局与切换 / 封口记录）。之后再次升级前必须清空 V21 的规则运行时表（`rule_runtime_member`、`rule_stream_lease`、`rule_stream_checkpoint`、`rule_slot_state`、`rule_runtime_probe_effect`）与残留的新流，否则运行时会从过期存档续读、可能报一次 `gap`。完整说明见 `deploy/standalone/UPGRADING.md`「升级到按设备分区」与 spec 第 9 节。

## 升级到 OTA 固件升级（V0.4-C，2026-12-04）

- **先升级 transport，再升级 server**：滚动期间旧 transport 对不认识的 OTA 下行条目记 ERROR 后 ack 跳过，旧 server 把 `up/ota` 按 `MALFORMED_ENVELOPE` 进死信，只影响升级窗口内发起的升级（2 分钟后记为结果未知，重新发起即可）。全部 server 升级完成之前不要发起升级或创建批量升级任务。
- 回滚到 V18 之前的 server：先取消全部进行中的升级；一旦创建过批量升级任务（`UPGRADE_FIRMWARE`）不得回滚（旧版不认识该类型）。
