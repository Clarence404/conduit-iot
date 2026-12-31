# Conduit 独立部署包

基础服务（PostgreSQL、Redis、InfluxDB 3、InfluxDB 3 Explorer、EMQX，定义在 `../dev/docker-compose.yml`，以 `extends` 引用）+ conduit-server、两个同时工作的 transport（身份池多活）、conduit-web、演示模拟器与 Mailpit 演示收件箱。需要 Docker 与 Docker Compose v2。

邮件邀请需先在 `.env` 设置 `CONDUIT_PUBLIC_URL` 为收件人可打开的 Web 地址。演示邮件可在 `http://<docker-host>:8025` 查看；真实 SMTP 的替换方式、演示脚本与升级后会话行为见[身份治理说明](../../docs/reference/identity-governance.md)。

项目/站点授权采用扩展迁移与分阶段开关：`CONDUIT_AUTHORIZATION_MODE=shadow`（默认观察）、`enforce`（正式执行）、`read-only`（保留范围的只读保护）。启用前备份 PostgreSQL；已依赖范围授权后不能回退旧应用恢复全租户权限。配置和演示初始化见 [授权说明](../../docs/reference/authorization.md)。新功能演示关系数据通过版本化 `deploy/demo/authorization-demo.py` 复现，动态遥测仍由模拟器生成。

EMQX 单连接进程堆上限由 `EMQX_CONNECTION_MAX_HEAP_SIZE` 配置，默认 `256MB`，用于持久会话恢复；仍保留内存保护，不等于每连接预留256MB。已存在 Dashboard/CLI 运行时覆盖配置时，应以 `emqx ctl conf show force_shutdown` 检查实际生效值。调高不会自动修复既有会话的确认序号异常，运维处理须独立验证，不能通过静默清空持久会话掩盖积压丢失。

## 方式一：预编译产物（宿主机无外网）

在开发机上（需 git、JDK 21 上的 Maven、Node.js 22）：

```bash
deploy/package.sh       # 生成 target/conduit-standalone-<短提交>.tar.gz
```

把包复制到 Linux 宿主机后：

```bash
mkdir -p conduit && tar -xzf conduit-standalone-<短提交>.tar.gz -C conduit
cd conduit/deploy/standalone
cp .env.example .env    # 替换全部 change-me-* 口令（登录账号演示缺省口令 123456，对外使用须改）；BUILD_FROM 保持 prebuilt
docker compose up -d --build
```

宿主机上需已有镜像 `eclipse-temurin:21.0.6_7-jre`、`nginx:1.27.4-alpine`、`axllent/mailpit:v1.27.4` 以及基础服务的镜像（`postgres:16.8`、`redis:7.4.2`、`influxdb:3.12.0-core`、`influxdata/influxdb3-ui:1.11.0`、`emqx/emqx:5.10.5`）。包里只有部署文件与产物，没有源码；`.env` 不在包内。

## 方式二：从源码构建（宿主机能联网）

```bash
git clone <仓库地址> conduit && cd conduit/deploy/standalone
cp .env.example .env    # 替换口令，并设置 BUILD_FROM=source
docker compose up -d --build
```

镜像内用 `maven:3.9.9-eclipse-temurin-21` 与 `node:22.14.0-alpine` 编译，需要能下载 Maven 与 npm 依赖。

## 说明

- 项目名 `conduit`，数据卷与开发环境包 `deploy/dev` 相同（`conduit_pg-data` 等），同一台宿主机上二选一；从开发环境包切换过来时数据沿用。从一个包切换到另一个包时，先在旧包目录执行 `docker compose down`（不加 `-v`），并在新包的 `.env` 中沿用相同的共用口令与密钥（`POSTGRES_PASSWORD`、`INFLUX_TOKEN`、`INFLUX_EXPLORER_SESSION_KEY`、`CONDUIT_INTERNAL_TOKEN`、`EMQX_DASHBOARD_PASSWORD`）。
- 构建上下文是包（或仓库）的根目录，`deploy/dev` 与 `deploy/standalone` 的相对位置不能改变。
- EMQX 的鉴权回调固定为 `http://conduit-server:8080`。
- 浏览器打开 `http://<docker-host>:8090`（`WEB_PORT`），用 `CONDUIT_ADMIN_USERNAME` / `CONDUIT_ADMIN_PASSWORD` 登录；平台管理员用 `CONDUIT_PLATFORM_ADMIN_USERNAME` / `CONDUIT_PLATFORM_ADMIN_PASSWORD`。
- 升级：先删除旧的 `deploy/standalone/artifacts/`，再把新包解压到同一目录（`.env` 不在包内，会保留），然后 `docker compose up -d --build`。**升级前先看 [`UPGRADING.md`](UPGRADING.md)**：跨越其中任一版本时，按那里的顺序与额外步骤执行。
- 更换 InfluxDB token：token 在首次启动时写入库中，之后要改需 `docker compose down`、`docker volume rm conduit_influx3-data`（会丢失时序数据）再启动。
- **自动备份**：随部署启用，数据库每小时、历史数据每天。正式环境必须把 `BACKUP_DIR` 指到另一块盘；查看、恢复见 [`../backup/README.md`](../backup/README.md)。
- 日志在命名卷 `conduit_conduit-logs`（第二个 transport 在其 `transport-2` 子目录）。

## 加密接入

默认不加密：设备密钥、登录密码、API 密钥在网络上都是明文。**正式环境必须打开**，只在可信内网里演示时可以不开。

1. 把证书 `tls.crt` 和私钥 `tls.key` 放进一个目录，例如 `/opt/conduit-tls`。
2. 在 `.env` 里加两行：

   ```
   TLS_DIR=/opt/conduit-tls
   COMPOSE_FILE=docker-compose.yml:docker-compose.tls.yml
   ```

3. 执行 `docker compose up -d`。端口缺省 443 与 8883，要改就设 `WEB_TLS_PORT`、`MQTT_TLS_PORT`。

打开后，设备连 8883 端口，网页和接口用 `https://`，原来的网页地址会自动跳转。明文的 1883 端口仍然能用，已有的设备不用马上改。

- **证书**：`tls.crt` 里先放站点证书、再放中间证书；证书里的域名或 IP 要与设备、浏览器填的地址一致。没有正式证书时可以用自己签的，但设备和浏览器都要先信任它。
- **私钥权限**：EMQX 以用户 1000 运行，要让它读得到：`chown 1000 tls.key && chmod 400 tls.key`。
- **固件升级**：把 `CONDUIT_OTA_DOWNLOAD_BASE_URL` 改成 `https://` 地址。明文的下载地址不跳转，已经发给设备的照常能用。
- **关掉明文口**：设备都换到加密端口后，设 `MQTT_PLAIN_BIND=127.0.0.1` 与 `MQTT_PUBLIC_PORT=`（留空，界面不再显示明文端口），再执行一次 `docker compose up -d`。
- **换证书**：覆盖 `TLS_DIR` 里的两个文件。EMQX 几分钟内用上，网页 6 小时内用上，急用时 `docker exec conduit-web nginx -s reload`。
- **到期提醒**：14 天内到期时发告警邮件。
- **没有覆盖的**：加密只管设备到平台、浏览器到平台这两段。平台内部各服务之间仍是明文。

## CoAP 上报

给电池供电、经 NB-IoT 联网的设备用，默认关闭。在 `.env` 里加：

```
COMPOSE_FILE=docker-compose.yml:docker-compose.coap.yml
```

已经打开加密接入的写成 `docker-compose.yml:docker-compose.tls.yml:docker-compose.coap.yml`，CoAP 随之多一个加密端口，用同一份证书。再执行 `docker compose up -d`，并在防火墙放行 **UDP** 5683（加密 5684）。要改端口就设 `COAP_PORT`、`COAP_TLS_PORT`。

- 设备连网页所在的地址，由网页入口转给 transport。设备怎么上报见接入中心的「设备接入」4.5 节。
- 每个 transport 的内存上限随之提到 768 MB，要改就设 `TRANSPORT_COAP_MEM_LIMIT`（`TRANSPORT_MEM_LIMIT` 此时不起作用）。
- 不加密时设备密钥是明文，正式环境请同时打开加密接入。换证书后要重启 transport 才用上。

## OTA 固件升级配置

- **`CONDUIT_OTA_DOWNLOAD_BASE_URL`** 是写进升级通知的下载地址前缀，必须是**设备能访问到的 web 入口**（如 `http://<主机>:8090`），下载地址为它 + `/api/v1/ota/download/<升级 id>`。**部署包不兜底**：未设置时发起升级返回 503 `OTA_NOT_CONFIGURED`，批量升级在创建与预览时同样返回 503（不建任务）；若任务创建后去掉了该配置，之后开始的设备记 FAILED(`OTA_NOT_CONFIGURED`)。演示模拟器在容器内经 `http://conduit-web` 下载，但发起升级同样需要设置此值。
- 固件包上传经 web 镜像的 nginx（该路径 `client_max_body_size 70m`、关闭请求缓冲），server 侧上限 64 MiB；固件文件存 PostgreSQL，备份体积随之增大。

升级步骤见 [`UPGRADING.md`](UPGRADING.md)。

## 开放 API 配置（V0.7-A）

- 租户用户在「开放集成 → API 密钥」创建密钥，外部系统以 `Authorization: Bearer cdk_…` 调用业务接口，接入说明见 [`docs/guides/zh/open-api.md`](../../docs/guides/zh/open-api.md)（离线包不含 `docs/` 时见仓库）。
- **`CONDUIT_API_TENANT_RATE_LIMIT`**（缺省 200）：同一租户全部 API 密钥合计的每秒请求数上限；单把密钥可设的上限取它与 1000 的较小值。
- **`CONDUIT_PUSH_ALLOWED_NETWORKS`**（缺省为空）：数据推送（事件推送与数据转发）允许的内网网段（CIDR，逗号分隔）。缺省只能推到公网 `https` 地址；客户系统在内网时写它的地址，如 `10.2.0.8/32`。不要放行容器网段或本平台主机：租户管理员能借推送访问这些地址上的端口。写错格式时 server 启动失败。
- **`CONDUIT_FORWARD_MAX_BACKLOG`**（缺省 `1GB`）：每个数据转发最多占用的数据库空间（压缩后，积压与失败的数据合计），超出时丢弃最早的。对方长时间收不到时才会用到；磁盘按「转发数 × 上限」预留，每租户最多 5 个。调大后对方宕机时能补发更久。
- **更换 `CONDUIT_JWT_SECRET`** 后，已有数据推送的签名密钥与 `Authorization` 无法解密，推送会显示「异常」，须逐个重新生成密钥并重填。
- **安全提示：公网暴露时必须在入口配置 TLS（HTTPS）**。API 密钥经请求头明文传输，平台不做请求签名；部署包的 web 入口是 HTTP，由使用者在前面加 TLS 终结。调用记录中的来源 IP 是 web 入口 nginx 的地址（不解析转发头）。

## 规则运行时配置（V0.5-A）

- **`CONDUIT_RULES_RUNTIME_ENABLED`**（缺省 `true`）：server 内的规则运行时开关。设为 `false` 时该实例不领上行流、不做规则处理，入库与接口照常；所有实例都关闭时，扩容 S 不检查运行时积压。查看与扩容在平台管理员的「系统管理 → 规则引擎」。
