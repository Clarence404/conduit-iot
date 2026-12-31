# 部署包

## 选一种部署方式

除 `helm/` 外都用 Docker Compose（v2）启动，放到 Linux 上就能用。

| 目录 | 机器 | 用途 | 说明 |
|---|---|---|---|
| [`dev/`](dev/) | 1 台 | 日常开发的基础服务（PostgreSQL、Redis、InfluxDB 3、Explorer、EMQX），应用在 IDE 中运行 | [README](dev/README.md) |
| [`standalone/`](standalone/) | 1 台 | 独立部署：全部组件同机，演示与小规模私有部署；含镜像的 Dockerfile | [README](standalone/README.md) · [升级](standalone/UPGRADING.md) |
| [`split/`](split/) | 2 台 | 拆分部署：EMQX 单独一台（`emqx/`），其余在应用主机（`app/`） | [README](split/README.md) · [升级](split/UPGRADING.md) |
| [`distributed/`](distributed/) | 3 台 | 分布式部署：VIP、EMQX 集群、Patroni、Redis 哨兵（2026-12-25 故障演练通过） | [README](distributed/README.md) · [升级](distributed/UPGRADING.md) |
| [`helm/`](helm/) | ≥ 1 台 | Kubernetes 部署（Helm）：应用多副本、滚动升级；数据服务各一份 | [README](helm/README.md)（含升级） |

## 各部署共用的部分

不单独部署，由上面的包引用。

| 目录 | 用途 | 说明 |
|---|---|---|
| [`backup/`](backup/) | 各部署共用的自动备份与恢复脚本，随部署自动启用 | [README](backup/README.md) |
| [`monitoring/`](monitoring/) | 各部署共用的运维告警：规则、邮件模板与处理手册，随部署自动启用 | [README](monitoring/README.md) |
| [`collector/`](collector/) | 装在现场的采集程序（Modbus / OPC UA）：启动脚本、配置示例与打包脚本，不随平台部署 | [README](collector/README.md) |
| [`demo/`](demo/) | 演示数据初始化脚本，经正式 API 造数据，可重复执行 | [README](demo/README.md) |
| [`package.sh`](package.sh) | 在开发机从当前提交打出独立部署包 `target/conduit-standalone-<短提交>.tar.gz`（宿主机无外网时用） | 见脚本头注释 |

## 约定

- `dev`、`standalone`、`split` 的项目名都是 `conduit`、数据卷同名，同一台宿主机上三选一；`distributed` 用 `conduit-dist`，可与它们同机并存（端口须错开）。
- 包之间用 `extends` 复用服务定义：`standalone` 引用 `dev`；`split/app` 引用 `standalone`；`split/emqx` 引用 `dev` 的 EMQX；`distributed` 的 EMQX 引用 `dev`、server / transport / web 引用 `standalone`。改 `dev` 或 `standalone` 会影响后面的包。
- `helm` 不用 Compose，与其他包共用镜像、EMQX 模板、备份脚本和告警规则；改了 `dev/emqx`、`backup` 或 `monitoring` 要执行 `helm/sync-files.sh`。
- 每个包只提交 `.env.example`；真实 `.env` 含口令，已在 `.gitignore`，不得提交。
- 版本升级与回退（先升级哪个服务、要不要 kick 旧会话、能否回滚）写在包内的 `UPGRADING.md`，按时间倒序追加；README 只讲部署与配置。部署文档留在 `deploy/` 而不放 `docs/`：`package.sh` 打出的离线包只含 `deploy/`。
- 三种部署形态的取舍、容量与限制见仓库根 `README.md`「部署形态」与 `CLAUDE.md`「日志与部署」。
