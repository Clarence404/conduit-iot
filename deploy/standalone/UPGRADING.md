# 独立部署：版本升级与回退

部署方式见 [`README.md`](README.md)。常规升级：删除旧的 `artifacts/`，把新包解压到同一目录（`.env` 不在包内，会保留），`docker compose up -d --build`。
**跨越下列任一版本时，按对应小节的顺序与额外步骤执行**；按时间倒序排列，从旧版本连跳多个版本时由旧到新逐节检查。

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

## 升级到首页改版（2026-12-28）

只改 server 与 web，一起升级；没有数据库迁移。上报条数从升级后开始统计，「比昨日同时段」要等昨天有完整一天的数据才显示。回滚换回旧版即可，Redis 中多出的计数 3 天后自动过期。

## 升级到历史数据小时汇总（2026-12-28）

只改 server 与 web，一起升级；没有数据库迁移。升级后自动从最近一天往前补算 30 天，期间曲线照常能看，只是还没补到的日子仍慢。数据量大的平台可能要几小时，看日志里的 `Hourly rollup finished`。

- 超过约 3.5 天的曲线改为每小时一个点（原来 7 天是每 15 分钟一个点），要看细节请框选放大。
- 时序库多占一些空间：2.5 万台、30 个测点时 30 天约 4 GB。
- 不想用时设 `CONDUIT_ROLLUP_ENABLED=false`，全部查原始数据。

**回滚**：换回旧版 server 与 web，汇总留在时序库里不再使用，30 天后自动过期。**再次升级前**执行一次 `redis-cli set conduit:rollup:rebuild-before $(date +%s%3N)`：旧版不登记补传的数据，要让汇总全部重算。

## 升级到运维告警（V0.8-B，2026-12-28）

指标收集改为缺省启动，新增 `conduit-alertmanager`；没有数据库迁移。server 只多了发信加密的设置，transport、web 与 EMQX 不变。

1. **无外网的主机先导入镜像**：`prom/prometheus:v3.5.0`、`prom/alertmanager:v0.35.1`、`prom/node-exporter:v1.9.1`、`oliver006/redis_exporter:v1.74.0`，否则 `docker compose up` 会失败。
2. `.env` 增加 `OPS_ALERT_EMAILS`（收件人）与 `SMTP_TLS`（正式邮箱通常是 `starttls`），见 [`../monitoring/README.md`](../monitoring/README.md)。
3. 更新 server 后启动全部服务，再执行 `docker compose restart backup`：备份脚本更新后要重启才生效，不重启时会收到「看不到任何数据库备份」。
4. 按手册发一封测试邮件，确认能收到。

以前手动用 `--profile metrics` 启动的，指标数据沿用；`metrics` 现在只管看板。

**回滚**：`docker compose rm -sf alertmanager prometheus node-exporter redis-exporter`，再换回旧文件。

## 升级到自动备份（V0.8-A，2026-12-25）

新增 `conduit-backup` 容器，不改 server、web、transport 与 EMQX，没有数据库迁移。`docker compose up -d backup` 即开始备份，**先在 `.env` 设置 `BACKUP_DIR`**（另一块盘的绝对路径），说明见 [`deploy/backup/README.md`](../backup/README.md)。首次会把历史数据完整复制一份，先确认空间够。

**回滚**：`docker compose rm -sf backup`，备份文件保留。

## 升级到配置迁移（V0.7-C，2026-12-25）

只改 server 与 web，一起升级（`docker compose up -d --build`）；transport 与 EMQX 不变，没有数据库迁移与新变量。自行维护反向代理的，对 `/api/v1/config-import` 与 `/api/v1/config-import/preview` 放开请求体到 11 MB、读超时 300 秒。

**回滚**：回滚 server 与 web，已导入的配置照常使用。自定义角色里勾选过 `config.transfer` 的，旧版编辑该角色会 400，须先取消勾选。

## 升级到数据转发（V0.7-B 第二批，2026-12-25）

只改 server 与 web，一起升级（`docker compose up -d --build`）；transport 与 EMQX 不变。Flyway V36 新增 `data_forward`、`data_forward_batch`、`data_forward_stat` 三张表，没有演示数据。新增可选变量 `CONDUIT_FORWARD_MAX_BACKLOG`，见 README。

- 数据转发随规则引擎运行：`CONDUIT_RULES_RUNTIME_ENABLED=false` 的部署没有数据转发。
- **全部 server 升级完成后再新建转发**：滚动升级期间由旧 server 处理的数据不会转发。
- 转发到 Kafka 时，server 须能访问每一台 Kafka 服务器对外公布的地址，内网地址都要写进 `CONDUIT_PUSH_ALLOWED_NETWORKS`。

**回滚**：先在界面停用全部转发，再回滚 server 与 web。三张表留在库中不再使用；旧版删除被转发引用的产品、项目或站点时返回通用错误，须先在新版删除转发。

## 升级到数据推送（V0.7-B 第一批，2026-12-24）

只改 server 与 web，一起升级（`docker compose up -d --build`）；transport 与 EMQX 不变。Flyway V35 新增 `webhook`、`webhook_delivery` 两张表与告警时间线上的一个触发器，没有演示数据。新增可选变量 `CONDUIT_PUSH_ALLOWED_NETWORKS`，见 README。

- 平台管理员的「规则运行时」页改名为「规则引擎」，地址与接口不变。
- server 须能访问外网（或放行的内网地址）才能推送；不走系统代理。

**回滚**：回滚 server 与 web。两张表与触发器留在库中：旧版写告警时仍会为已有推送产生待发记录，但没有人发送，**回滚前请先停用或删除全部推送**；忘了停用时执行 `update webhook set enabled = false;`。自定义角色里勾选过 `push.manage` 的，旧版编辑该角色会 400，须先取消勾选。

## 升级到国际化 B：告警说明、邮件、报表与接入文档（2026-12-24）

只改 server 与 web，一起升级（`docker compose up -d --build`）；transport 与 EMQX 不变，不新增部署变量。Flyway V34 把 `alarm.recover_reason` 加宽到 256 个字符、给 `report_run` 加可空列 `locale`，没有演示数据。

行为变化：
- 选了英文界面的用户收到英文告警邮件；规则「另填邮箱」收到的语言跟随规则创建人，报表跟随负责人，邀请邮件跟随邀请人当时的界面。没选过语言的仍为中文。
- 带 `Accept-Language: en`（首选）的请求得到英文列名与状态的 CSV、英文的告警说明；**不带该头的脚本得到的内容与之前相同**。
- 英文界面的接入中心显示英文说明；OpenAPI 文档的标题与分组名随 `Accept-Language`，不带该头时与之前相同。
- 已有告警直接有英文说明，数据库内容不改写。
- 多台 server 滚动升级期间，新 server 生成的英文报表可能由旧 server 发出，邮件正文为中文、附件为英文；升级完成后不再出现。

**回滚**：回滚 server 与 web。新列与加宽的列留在库中，库里的文字一直是中文，不需要处理数据。

## 升级到平台密钥（V0.7-A 补充，2026-12-24）

只改 server 与 web，transport 与 EMQX 不变；Flyway V33 只含表结构（`platform_api_key`、`platform_api_call_log`）。使用说明见 `docs/guides/zh/platform-api.md`。

**server 与 web 一起升级**，换上新包后 `cd deploy/standalone && docker compose up -d --build` 即可。不新增部署变量。

- 全部 server 升级完成之前不要发放平台密钥：旧版不认识 `Bearer cdp_…`，返回 401。
- 本包的 web 镜像另带一处 nginx 修正（与平台密钥无关）：直接打开或刷新「资产」页（`/assets`）不再跳到错误地址；自行维护 nginx 配置的，把 `try_files $uri $uri/ /index.html` 改为 `try_files $uri /index.html`。
- 经公网使用必须在入口配 TLS：密钥在请求头里明文传输。

**回滚**：回滚 server 与 web。两张表留在库中不再使用，已发放的平台密钥全部失效；再次升级后，未过期、未吊销的恢复可用，不想恢复的先在新版吊销。

## 升级到国际化 A：界面与报错（2026-12-23）

只改 server 与 web，transport 与 EMQX 不变；Flyway V32 只给 `app_user` 加一列 `locale`（可空，取值 `zh-CN` / `en`），没有演示数据。设计见 `docs/superpowers/specs/2026-12-23-conduit-i18n-a-ui-errors-design.md`，错误响应说明见 `docs/guides/zh/open-api.md` 第 8 节。

**server 与 web 一起升级**（新界面调用 `PUT /api/v1/me {locale}`、按后端 `detail` 显示错误），`docker compose up -d --build` 即可。不新增部署变量，nginx 不改。

行为变化（对调用接口的脚本与外部系统）：
- 每个错误响应都带 `code`（之前部分错误没有）；按 `code` 判断的集成不受影响，不带 `Accept-Language` 的调用方得到的中文 `detail` 与之前相同（Spring MVC 自带的校验与解析错误除外，见下条）。
- 带 `Accept-Language: en`（首选）的请求得到英文 `detail`；导入预览的行错误 `message` 同样随语言。
- Spring MVC 自带的校验与解析错误（请求体字段校验失败、JSON 无法解析或字段类型不符、缺参数、参数类型不符）由英文、无码的 `detail` 改为 400 `INVALID_REQUEST`（带字段 `path`）与中文 `detail`；分页等查询参数不合法由 500 改为 400。内建约束（不能为空、取值范围、长度、格式）的文字取自错误目录，不再随服务器 JVM 的系统语言变化。
- problem 的内容类型由 `application/problem+json` 变为 `application/problem+json;charset=UTF-8`（全部错误响应一致，不随请求的 `Accept` 变化）。
- 界面：没有上下文附加文字的模块错误提示改为直接显示后端文字，个别中文措辞与之前略有不同；英文界面的确认按钮为「OK」。邮件、CSV / 报表、接入说明与已存库的服务端文字（告警时间线备注、报表摘要等）仍为中文。

**回滚到国际化 A 之前**：回滚 server 与 web（旧包 `docker compose up -d --build`）。`app_user.locale` 列留在库中不再使用，不需要删；用户保存的语言在旧版界面不生效（旧版只有中文）。再次升级时 Flyway 不重跑 V32，保存的语言重新生效。

## 升级到开放 API（V0.7-A，2026-12-23）

只改 server 与 web，transport 与 EMQX 不变；Flyway V31 只含表结构（`api_key`、`api_call_log`），没有演示种子（密钥明文不能入库，演示用 `deploy/demo/api-demo.py`）。设计见 `docs/superpowers/specs/2026-12-23-conduit-v0.7a-open-api-design.md` 第 13 节，接入说明见 `docs/guides/zh/open-api.md`。

**server 与 web 一起升级**（新页面「开放集成 → API 密钥」依赖新接口），`docker compose up -d --build` 即可。

- 新增可选部署变量 `CONDUIT_API_TENANT_RATE_LIMIT`（同一租户全部 API 密钥合计的每秒请求数上限，缺省 200；单把密钥上限取它与 1000 的较小值），`.env` 不加即用缺省值。其余 `conduit.api.*` 都有缺省值。之后调小该值不会改写已有密钥保存的 `rate_limit`（列表里仍显示原值），但租户合计上限立即按新值生效，单把密钥实际也不会超过它；需要时由用户吊销重建。
- nginx 已原样透传 `Authorization` 头，不改。
- **公网暴露时必须在入口配置 TLS**：API 密钥经请求头明文传输，部署包默认是 HTTP。
- 升级窗口内旧 server 把 `Bearer cdk_…` 当 JWT 解析失败、返回 401：**server 升级完成之前不要发放密钥**。

**回滚到 V0.7-A 之前的 server**：

1. 回滚 server 与 web（旧包 `docker compose up -d --build`）。两张表与数据留在库中不再使用，已发放的密钥随之失效（旧版 401）；不需要删数据。
2. 自定义角色若勾选过 `apikey.manage`，这一权限行留在库中：旧版解析授权时不受影响，但在旧版界面编辑这类自定义角色会因权限码不在旧版词汇表中返回 400。要在旧版编辑它们，先删除这些行（重新升级后需重新勾选）：
   ```bash
   echo "delete from role_permission where permission_code = 'apikey.manage';" \
     | docker exec -i conduit-postgres sh -c 'psql -U "$POSTGRES_USER" "$POSTGRES_DB"'
   ```
3. 再次升级时 Flyway 不重跑 V31；回滚前发放的密钥（未吊销、未过期的）重新可用。

## 升级到报表计划（V0.6-C，2026-12-22）

只改 server 与 web，transport 与 EMQX 不变；Flyway V29（只含表结构：`report_schedule`、`report_schedule_recipient`、`report_run`）与 V30（演示租户的三条停用计划）随 server 启动执行。设计见 `docs/superpowers/specs/2026-12-16-conduit-v0.6c-report-schedules-design.md` 第 15 节。

**server 与 web 一起升级**（新菜单「报表」依赖新接口），`docker compose up -d --build` 即可。

- 不新增部署变量：报表邮件复用 `SMTP_HOST` / `SMTP_PORT` / `SMTP_FROM`（`spring.mail.*`），邮件里的详情链接复用 `CONDUIT_PUBLIC_URL`；nginx 不改（下载文件 ≤ 20 MiB，走普通 API 超时）。
- **发送报表需要 SMTP**：没有配置 SMTP 时报表照常定时生成、停在「待发送」，文件可在详情页下载，详情页提示「邮件通道未配置」；之后再配置 SMTP 时，生成超过 48 小时的不再补发。
- 新配置 `conduit.report.*` 都有缺省值，`.env` 无需改动。
- 升级窗口内旧 server 不认识新表：不执行报表；用旧 server 删除被报表计划引用的项目 / 站点时撞外键，返回通用错误。

**回滚到 V0.6-C 之前的 server**：

1. 回滚 server 与 web（旧包 `docker compose up -d --build`）。三张表与数据留在库中不再使用，定时报表随之停止；不需要删数据。
2. 自定义角色若勾选过 `report.read` / `report.manage`，这些权限行留在库中：旧版解析授权时不受影响，但在旧版界面编辑这类自定义角色会因权限码不在旧版词汇表中返回 400。要在旧版编辑它们，先删除这些行（重新升级后需重新勾选）：
   ```bash
   echo "delete from role_permission where permission_code in ('report.read', 'report.manage');" \
     | docker exec -i conduit-postgres sh -c 'psql -U "$POSTGRES_USER" "$POSTGRES_DB"'
   ```
3. 再次升级时 Flyway 不重跑 V29 / V30；停机期间错过的周期每个计划只补最近一个。

## 升级到告警工作台与 CSV 导出（V0.6-B，2026-12-16）

只改 server 与 web，transport 与 EMQX 不变；Flyway V28（只含表结构：告警指派、关闭人、新事件类型、发件箱 `ASSIGNED` 行的三列）随 server 启动执行。设计见 `docs/superpowers/specs/2026-12-16-conduit-v0.6b-alarm-workbench-export-design.md` 第 9 节。

升级顺序 server → web，`docker compose up -d --build` 即可。

- **全部 server 升级完成之前不要指派告警**：旧 server 的发件箱发送器不认识 `ASSIGNED` 行，会把它当「开启」邮件发给该告警的全部收件人，并参与合并。
- **web 镜像必须与 server 一起升级**：三个导出路径（`/api/v1/device-exports`、`/api/v1/alarms/export`、`/api/v1/telemetry/history/export`）的 `proxy_read_timeout 300s` 与 `proxy_buffering off` 在 web 镜像的 nginx 模板里；旧 web 按默认 60 秒超时，大导出会被截断。
- 新配置 `conduit.export.*`（`max-concurrent` 4、`max-rows` 50000、`max-history-rows` 200000）有缺省值，`.env` 无需改动。

**回滚到 V0.6-B 之前的 server**：

1. 停掉 server（`docker compose stop conduit-server`，之后不会再产生指派行），把待发的指派邮件行标为已发送，否则旧版发送器会把它们当开启邮件群发：
   ```bash
   echo "update alarm_notification set status = 'SENT', last_error = 'ROLLBACK', sent_at = now() where event = 'ASSIGNED' and status = 'PENDING';" \
     | docker exec -i conduit-postgres sh -c 'psql -U "$POSTGRES_USER" "$POSTGRES_DB"'
   ```
2. 再回滚 server 与 web（旧包 `docker compose up -d --build`）。
3. 新列与新事件留在库中不再使用；旧版告警详情对未知事件类型照常显示原文，手工关闭的告警按「已关闭」显示。

## 升级到网关与子设备（V0.4-D，2026-12-14）

- **先升级 server，再升级 transport**：新 server 认识新的死信原因与可选的下行字段 `fullTopic`；旧 transport 收到网关的 `up/sub/*` 只当作无法解析的 topic 丢弃，旧 server 不会收到拆分出的子设备消息。全部 transport 升级完成之前不要绑定子设备、不要让网关开始批量上报。
- Flyway V24（表结构）/ V25（演示数据）随 server 启动执行，无需手动操作；EMQX 配置不变。
- 回滚：见下面「回滚到 V0.4-D 之前的版本」；绑定列与节点类型不被旧版读取。
- **有多个 server 实例时（如分布式部署）尽快升完全部 server**：本版离线规则的状态改为格式 3（记下接入来源），V0.5-B 的 server 解码失败；滚动期间旧 server 接手某条流时，处理线程原地重试、一直持有该流的租约，这条流上的全部规则处理器停顿，直到它被新 server 接手。本部署包只有一个 server，升级时规则运行时整体停顿，不受影响。

升级已有部署：

```bash
docker compose up -d --build conduit-server
docker compose up -d --build
```

**回滚到 V0.4-D 之前的版本**（顺序与升级相反，先 transport 后 server）：

1. 先解绑全部子设备（网关详情「子设备」标签，或 `POST /api/v1/devices/<网关>/sub-devices/unbind`），并停掉网关的批量上报。
2. **先回滚 transport**（旧包 `docker compose up -d --build --no-deps conduit-transport conduit-transport-2`）。
3. 等上行流与下行流排空：上行流按「回滚到 V0.5-A 之前的版本」第 2 步的命令，每条 `conduit:stream:up*` 都要 `pending=0` 且 `lag=0`（`lag=未知` 不算 0）；下行流 `conduit:stream:down` 的消费组 `conduit-transport-down` 同样 `pending=0`、`lag=0`：
   ```bash
   docker exec conduit-redis redis-cli XINFO GROUPS conduit:stream:down
   ```
4. **回滚 server 之前先清规则状态**：停掉 server（`docker compose stop conduit-server`），清空规则状态与存档：
   ```bash
   docker exec conduit-postgres sh -c 'psql -U "$POSTGRES_USER" "$POSTGRES_DB" -c "truncate rule_slot_state, rule_stream_checkpoint"'
   ```
   原因：离线规则状态已是格式 3，V0.5-B 的 server 读到即解码失败，该流原地重试、持有租约不放，流上全部规则停顿。清空后旧 server 从各流现存最早的条目重算规则状态（追上之前规则积压偏高；与清空前相同的开启 / 恢复按确定性的效果键去重，不会重复写告警、重复发邮件）。**代价**：告警进度丢失——持续计时、离线定时器与当日累计从头开始；清空前已开着的告警要等条件再次触发、恢复判定重新累计后才会恢复（离线告警要等设备之后某次离线满 N 分钟再上线或来数据），也可在「告警中心」确认，或停用再启用规则。
5. **再回滚 server**（旧包 `docker compose up -d --build`）。
6. 之后**要再次升级到 V0.4-D 时，升级前**先删掉在线状态里残留的 `via` 字段（只用 `SCAN`，不得用 `KEYS`，不阻塞 Redis）：
   ```bash
   docker exec conduit-redis sh -c "redis-cli --scan --pattern 'conduit:presence:*' --count 1000 \
     | awk '{print \"HDEL\", \$0, \"via\"}' | redis-cli > /dev/null"
   ```

为什么是这个顺序：旧 server 不认识绑定，收到经网关的 `up/sub/shadow` 等子设备消息时只按 deviceKey 认身份，不校验网关是否有权代理，所以 server 必须在新 transport 停止拆分、流里拆分出的子设备消息处理完之后才回滚。旧版的在线状态脚本不认识 `via`，不会清除也不会更新它；残留的 `via` 在重新升级后会被当作设备当前的接入来源（例如直连设备的断开被当作「来源不同」而忽略），所以重新升级前要先删掉。
## 升级到规则与告警（V0.5-B，2026-12-14）

只改 server 与 web，transport 不变；Flyway V22（告警表结构）、V23（演示规则）随 server 启动执行。设计见 `docs/superpowers/specs/2026-12-11-conduit-v0.5b-rules-alarms-design.md` 第 11 节。

常规升级即可：`docker compose up -d --build`（新界面在 server 升级完成前访问告警页会报错，升级后刷新即可）。

注意：
- **有多个 server 实例时（如分布式部署）尽快升完全部 server**：V0.5-A 的 server 不认识告警处理器 `rule.*`，滚动期间它接手某条流时，会把存档里的告警状态与定时器丢掉（下一次存档就不在了）。新 server 再接手时从头开始：进行中的持续计时、离线定时器与当日累计丢失，告警可能推迟或漏开一次。本部署包只有一个 server，升级时规则运行时整体停顿，不受影响。
- 回滚到 V0.5-A：告警数据留在库中不再使用。回滚后再升级：回滚期间规则状态已丢失，**开着的阈值告警要等条件再次触发、恢复判定重新累计后才会恢复**；离线告警要等设备之后某次离线满 N 分钟再上线（或来数据）时才恢复；也可在「告警中心」确认，或停用再启用规则（清理任务按规则停用恢复）。

## 升级到按设备分区（V0.5-A，2026-12-10）

上行总线从一条流 `conduit:stream:up` 改为按设备分成 S 条流 `conduit:stream:up:e{epoch}:{i}`（起步 16），server 内新增规则运行时。设计见 `docs/superpowers/specs/2026-12-10-conduit-v0.5a-device-partitioning-design.md` 第 9 节。

**先升级 server，再升级 transport**（与 V0.4 各版本的顺序相反）：

```bash
docker compose up -d --build --no-deps conduit-server
# 等 conduit-server 健康（docker compose ps），再逐个升级 transport
docker compose up -d --build --no-deps conduit-transport
docker compose up -d --build --no-deps conduit-transport-2
docker compose up -d --build
```

会发生什么：
1. 新 server 启动后执行 Flyway V21（规则运行时的 5 张平台级表、`telemetry_replay_job.cursors`），因旧单流已存在，把布局初始化为 `epoch=1, S=16, prevEpoch=0`。入库同时读旧单流与 16 条新流；规则运行时只处理新流，旧单流里的数据不经规则处理（升级前没有规则状态）。
2. 仍在运行的旧 transport 继续写旧单流，入库照常。新 transport 每 2 秒读一次布局，读到后改写新流并登记到 `conduit:bus:layout:switched:1`。新旧 transport 可以混跑（只是写不同的流）。
3. 全部存活的 transport 都已切换且距切换满 `conduit.bus.seal-grace`（30 秒）后，旧单流封口；入库读完并确认、再过 `conduit.bus.prev-retention`（24 小时，供遥测重放）后自动删除。

验证：平台管理员打开「系统管理 → 规则引擎」，布局为 epoch 1、16 条流，切换状态由「进行中」变为「已封口」，16 条流都有持有实例、积压接近 0；任选一台模拟设备查「设备自检」，计数随刷新增长。

- 若先升级了 transport：没有布局时它继续写旧单流（每分钟一条 WARN），不丢数据；升级 server 后按上面第 2 步切换。
- 新 transport 每轮先读布局再做身份分配：第一次读布局成功（读到布局，或确认还没有布局）之前不抢 MQTT 身份，此时的写入失败、不回 PUBACK（每分钟一条 WARN），EMQX 会话里的积压留到读到布局之后再接手；读不到布局（如 Redis 不可用）时该实例不接管任何身份。
- **旧单流封口之后，不得再启动 V0.5-A 之前的 transport 镜像**：旧版只写旧单流 `conduit:stream:up`，封口后没有 server 读它，写入的消息被 PUBACK 后静默丢失。需要回到旧版时按下面「回滚」整体进行。
- 规则运行时可在 `.env` 设 `CONDUIT_RULES_RUNTIME_ENABLED=false` 后 `docker compose up -d conduit-server` 关闭（不领流，入库与接口照常，缺省开启）。
- 观测栈（profile `metrics`）的 redis-exporter 改为按模式检查 `conduit:stream:up:*`，Grafana「Redis 总线」面板按全部流求和并可按流展开；已部署的观测栈执行 `docker compose --profile metrics up -d` 重建即可。

**回滚到 V0.5-A 之前的版本**：只能在旧单流尚未删除时做（封口后 24 小时内）。新流里的条目旧版 server 读不到，必须先由新版排空：

1. 停全部 transport：`docker compose stop conduit-transport conduit-transport-2`（设备消息排在 EMQX 会话队列里）；
2. 等新版 server 把入库积压读完：下面命令列出的每条上行流都要 `pending=0` 且 `lag=0`；
   ```bash
   for k in $(docker exec conduit-redis redis-cli --scan --pattern 'conduit:stream:up*'); do
     g=$(docker exec conduit-redis redis-cli XINFO STREAM "$k" | grep -A1 -x last-generated-id | tail -1)
     docker exec conduit-redis redis-cli XINFO GROUPS "$k" | awk -v k="$k" -v g="$g" '
       prev == "pending" { p = $0 }
       prev == "lag" { l = ($0 == "" ? "未知" : $0) }
       prev == "last-delivered-id" { d = $0 }
       { prev = $0 }
       END { if (l == "") l = "未知"; print k, "pending=" p, "lag=" l, "last-delivered-id=" d, "last-generated-id=" g }'
   done
   ```
   `lag=未知` 表示 Redis 算不出未读条数（流里有条目被删除或裁剪过，或该流还没有消费组 `conduit-server`），**不能当作 0**：要等 `last-delivered-id` 与 `last-generated-id` 相同（全部条目都已读出）且 `pending=0` 才算排空；没有消费组的流先确认它确实没有新写入。
3. 回滚 server，再回滚 transport（旧包 `docker compose up -d --build`）；
4. 删除布局键 `conduit:bus:layout` 及其切换 / 封口记录：`docker exec conduit-redis sh -c "redis-cli --scan --pattern 'conduit:bus:layout*' | xargs -r redis-cli DEL"`（旧版不读它们；不删的话之后重新升级时会沿用过期的布局与封口记录）。

已排空的新流 `conduit:stream:up:e*` 与 V21 的表在旧版下留着无害。**之后再次升级前**，必须清空规则运行时的表（`truncate rule_runtime_member, rule_stream_lease, rule_stream_checkpoint, rule_slot_state, rule_runtime_probe_effect`）并删除残留的（已排空的）新流 `conduit:stream:up:e*`，否则规则运行时会从过期的存档位置续读，可能报 `gap`。

## 升级到 OTA 固件升级（V0.4-C，2026-12-04）

升级前先按 README「OTA 固件升级配置」在 `.env` 设置 `CONDUIT_OTA_DOWNLOAD_BASE_URL`。

- **先升级 transport，再升级 server**：滚动期间旧 transport 对不认识的 OTA 下行条目记 ERROR 后 ack 跳过，旧 server 把 `up/ota` 按 `MALFORMED_ENVELOPE` 进死信，只影响升级窗口内发起的升级（2 分钟后记为结果未知，重新发起即可）。全部 server 升级完成之前不要发起升级或创建批量升级任务。
- 回滚到 V18 之前的 server：先取消全部进行中的升级；一旦创建过批量升级任务（`UPGRADE_FIRMWARE`）不得回滚（旧版不认识该类型）。

升级已有部署：

```bash
docker compose up -d --build conduit-transport conduit-transport-2
docker compose up -d --build
```

## 升级到设备影子（V0.4-A2，2026-12-03）

**先升级 transport 再升级 server**——换上新包后先 `docker compose up -d --build conduit-transport conduit-transport-2`，再 `docker compose up -d --build`。两者之间的短暂窗口里，旧 server 把设备的 `up/shadow` 上行按 `MALFORMED_ENVELOPE` 进死信；若先升 server，旧 transport 会把影子下行条目当指令处理，产生 `UNKNOWN_COMMAND` 死信。都是暂时的，升级完成后由重发清扫补发，无需人工处理。Flyway V14 会在 InfluxDB 共用的 `property` 表引入测点 `powerLimit`（INT）与 `alarmThreshold`（DOUBLE）：已有环境升级前确认没有其他产品以不同类型上报这两个名字。

## 从 K = 64 改为 16（2026-12-02）

另：2026-12-02 起部署包的 InfluxDB 内存上限默认 4g（原 2g）。旧部署在 `.env` 设 `INFLUX_MEM_LIMIT=4g` 后执行 `docker compose up -d influxdb`（部署目录），回读 `docker inspect conduit-influxdb --format '{{.HostConfig.Memory}}'` 为 4294967296。与改 K 无依赖，可单独做。

2026-12-02 起默认 K 为 16、zone `transport` 单连接队列为 6 万（依据 `docs/test-reports/2026-12-02-perf-gc-redis-pool-k.md` 第 10 节）。
已有部署不受影响：Redis 键 `conduit:transport:pool-size` 优先于 `.env`，且 K 只增不减，继续用 64 是安全的。
要改成 16 就必须清掉多出的会话（运行中不支持缩小 K），选设备流量低的时候做：

1. `docker compose stop conduit-transport conduit-transport-2`。
2. `.env` 设 `EMQX_TRANSPORT_MAX_MQUEUE_LEN=60000`，重建 EMQX（全部会话连同排队的消息丢弃，设备断开重连）：`docker compose up -d --force-recreate emqx`。
   不要改用只 kick 身份 16～63：身份 0～15 的会话沿用 1.5 万的队列上限，总缓冲只有 24 万。
3. `docker exec conduit-redis redis-cli DEL conduit:transport:pool-size`。
4. `.env` 设 `TRANSPORT_POOL_SIZE=16`，`docker compose up -d`。
5. 回读：

   ```bash
   docker exec conduit-redis redis-cli GET conduit:transport:pool-size                        # 16
   docker exec conduit-emqx emqx ctl conf show zones | grep -A3 max_mqueue_len             # transport zone 为 60000
   docker exec conduit-emqx emqx ctl broker stats | grep subscriptions.shared.count            # 16
   for c in conduit-transport-1 conduit-transport-2; do
     docker exec $c bash -c 'exec 3<>/dev/tcp/127.0.0.1/8081; printf "GET /actuator/health HTTP/1.0\r\n\r\n" >&3; cat <&3' | tail -1
   done   # 两个实例 held 之和为 16
   ```

## 升级到 transport 身份池多活（2026-11-19）

新版两个 transport 同时工作，经 Redis 租约分摊 MQTT 身份（旧版只有主实例连 8 条；默认 K = 16，2026-12-02 之前为 64）。**新旧版本不能混跑**；
新版检测到旧选主键 `conduit:transport:leader` 时不会抢身份（每分钟记一次 ERROR），直到旧实例全部停止且该键过期（TTL 15 秒）；
旧实例全部停止后若 `redis-cli TTL conduit:transport:leader` 返回 -1（没有过期时间），直接 `DEL` 该键。
设计见 [`2026-11-17-conduit-transport-multi-active-design.md`](../../docs/superpowers/specs/2026-11-17-conduit-transport-multi-active-design.md)。
EMQX 要重建，设备会断开重连，选设备流量低的时候做。

1. 改保留下来的 `.env`（`.env` 不随包更新，旧值会一直生效）：
   - `EMQX_TRANSPORT_MAX_MQUEUE_LEN=60000`。**不得沿用旧的 100000**：它是每个会话的上限，旧版 8 个会话合计 80 万条，新版 16 个会话就是 160 万条，按每条 1.9～5.4 KB 约 3～9 GB，积压时会耗尽主机内存。
   - `EMQX_SHARED_SUBSCRIPTION_STRATEGY=round_robin`。
   - 删除 `TRANSPORT_MQTT_CONNECTIONS`，设 `TRANSPORT_POOL_SIZE=16`。
2. 先停掉旧 transport（`docker compose stop conduit-transport conduit-transport-2`），再按本文开头的常规升级方式换上新包（删除旧的 `artifacts/` 后解压到同一目录）或新检出。

3. 重建 EMQX，让会话按新的队列上限重新创建（会话参数在创建时固定，接管旧会话不会换成新值），然后启动全部服务：

   ```bash
   docker compose up -d --force-recreate emqx
   docker compose up -d --build
   ```

4. 回读：

   ```bash
   docker exec conduit-emqx emqx ctl conf show mqtt  | grep shared_subscription_strategy   # round_robin
   docker exec conduit-emqx emqx ctl conf show zones | grep -A3 max_mqueue_len             # transport zone 为 60000
   docker exec conduit-redis redis-cli GET conduit:transport:pool-size                        # 16
   docker exec conduit-emqx emqx ctl broker stats | grep subscriptions.shared.count            # 16
   for c in conduit-transport-1 conduit-transport-2; do
     docker exec $c bash -c 'exec 3<>/dev/tcp/127.0.0.1/8081; printf "GET /actuator/health HTTP/1.0\r\n\r\n" >&3; cat <&3' | tail -1
   done   # 两个实例 held 各 8、members 为 2、poolSize 为 16
   ```

调大 K 与估算 EMQX 内存的做法见 [拆分部署说明](../split/README.md) 第 4 节「调大身份池 K」（`redis-cli SET conduit:transport:pool-size <新 K>`，只能调大）。
缩小 K 不支持。改 `EMQX_TRANSPORT_MAX_MQUEUE_LEN` 只对新建的会话生效，需重建 EMQX 才对已有会话生效。

## 回退：K = 1 或旧版（单活多备）

不能只改配置重启：身份 `conduit-transport-1` … `conduit-transport-{K-1}` 的会话是共享订阅组的持久成员，保留 24 小时，
EMQX 会继续把消息分给这些离线成员。回退到 K = 1 时它们各排满 6 万条后丢弃（K = 16 时 15 个会话），占 EMQX 约 1.7～4.9 GB 内存；
回退到旧版（8 个身份）时身份 8～15 分走 8/16 的上行（以 K = 16 为例），这部分不会入库。步骤（被清掉的会话里排队的消息随之丢弃，选流量低的时候做）：

1. `docker compose stop conduit-transport conduit-transport-2`。
2. 清掉多出的会话：重建 EMQX（全部会话丢弃）——回退到旧版时**先**把 `.env` 的 `EMQX_TRANSPORT_MAX_MQUEUE_LEN` 改回 100000（旧版 8 × 10 万），再 `docker compose up -d --force-recreate emqx`，只重建这一次；或只 kick 目标 K 以上的身份（不重建时已有会话的队列上限不变）：

   ```bash
   K=16; FROM=1   # FROM：回退到 K = 1 时为 1，回退到旧版时为 8
   for i in $(seq $FROM $((K - 1))); do docker exec conduit-emqx emqx ctl clients kick conduit-transport-$i; done
   ```

   K = 1 时身份 0 的会话里还留着共享订阅，每条消息会投递两次（写入幂等，但写总线量翻倍）；要避免就一并 kick `conduit-transport` 或重建 EMQX。
3. `docker exec conduit-redis redis-cli DEL conduit:transport:pool-size`（K = 1 会把它写成 1，K 只增不减）。
4. K = 1：`.env` 设 `TRANSPORT_POOL_SIZE=1` 后 `docker compose up -d`。旧版：换回旧包与旧 `.env` 再启动；队列上限已在第 2 步处理，这里不要再重建 EMQX（会再丢一次会话与积压）。
5. 回读：`docker exec conduit-emqx emqx ctl clients list | grep -c conduit-transport` 为目标身份数（K = 1 为 1、旧版为 8）。
