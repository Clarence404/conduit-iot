# 运维告警手册

平台自己出问题时，给运维人员发邮件。租户的设备告警在界面的「告警中心」，与这里无关。

Prometheus 每 15 秒收集一次各服务的指标，按 [`alerts.yml`](alerts.yml) 判断；Alertmanager 合并、去重并发邮件。

## 先做这件事：填收件人

| | Compose（`.env`） | Kubernetes（`values.yaml`） |
|---|---|---|
| 收件人，逗号分隔 | `OPS_ALERT_EMAILS` | `monitoring.emails` |
| 语言 | `OPS_ALERT_LANG`：`zh` / `en` | `monitoring.language` |
| 发信服务器 | `SMTP_HOST`、`SMTP_PORT`、`SMTP_USERNAME`、`SMTP_PASSWORD`、`SMTP_FROM` | `smtp.*`，密码放在 Secret 的 `smtp-password` |
| 加密 | `SMTP_TLS`：587 端口填 `starttls`，465 端口填 `ssl` | `smtp.tls` |
| 外部检查（可选） | `OPS_HEARTBEAT_URL` | `monitoring.heartbeatUrl` |

发信设置与平台的邀请、告警、报表邮件共用。缺省发到演示收件箱，不会真的发出去。没填收件人时不发邮件，Alertmanager 启动日志里会写明。

**发一封测试邮件**（约 1 分钟后收到，再过 5 分钟左右收到恢复）：

```bash
docker exec conduit-alertmanager amtool --alertmanager.url=http://localhost:9093 alert add TestMail severity=warning \
  --annotation=title_zh=测试邮件 --annotation=impact_zh=无 --annotation=check_zh=无 \
  --annotation=title_en=Test --annotation=impact_en=None --annotation=check_en=None --end=$(date -u -d '+2 minutes' +%Y-%m-%dT%H:%M:%SZ)
```

分布式部署的容器名是 `conduit-dist-alertmanager`；Kubernetes 用 `kubectl -n conduit exec deploy/conduit-monitoring -c alertmanager -- amtool …`。

## 邮件怎么发

- 紧急和注意分开发，各自 1 分钟内的放进一封。之后有新的或有恢复的，紧急隔 2 分钟、注意隔 5 分钟再发一封，列出当时全部情况。
- 一直没恢复的，每 12 小时提醒一次。恢复后发一封「已恢复」。
- 机器失联时，不再为它上面的服务另发「少了一份」；服务或数据库停了时，不再另发由此引起的入库、规则告警。

## 计划内停机：先静音

```bash
# 静音全部告警 2 小时
docker exec conduit-alertmanager amtool --alertmanager.url=http://localhost:9093 silence add 'severity=~"critical|warning"' --duration=2h --author=运维 --comment=计划内停机
# 查看与取消
docker exec conduit-alertmanager amtool --alertmanager.url=http://localhost:9093 silence query
docker exec conduit-alertmanager amtool --alertmanager.url=http://localhost:9093 silence expire <编号>
```

正常升级（每个服务重启不到 2 分钟）不会触发，不用静音。

## 监控自己坏了怎么办

监控所在的机器断电时，它发不出邮件。

- 独立、拆分部署：应用主机坏了发不出，请用外部检查。
- 分布式部署：节点 1、2 各一套，坏一台时另一台照常发；网络正好断开时两台可能各发一封。
- Kubernetes：约 1～2 分钟后在另一台机器上重新启动。它看到的历史重新开始，因此那台机器失联的邮件会再晚两三分钟。

**外部检查**：找一个支持「心跳」的服务，建一个检查项，把它给的地址填到 `OPS_HEARTBEAT_URL`。平台每分钟访问一次，对方几分钟收不到就由对方通知你。请求里只有「监控还活着」，没有业务数据。

## 每条告警怎么处理

命令以独立、拆分部署为例。分布式部署的容器名以 `conduit-dist-` 开头；Kubernetes 把 `docker logs conduit-X` 换成 `kubectl -n conduit logs deploy/conduit-X`。

### HostDown 机器失联（紧急）

1. 机器是否开机、能否 ping 通、能否登录。
2. 都正常时，看 `docker ps` 里 `conduit-node-exporter` 是否在运行，防火墙是否挡住了它的端口（拆分部署 9100，分布式 29100）。

### ServiceDown 服务不可用（紧急）

1. `docker ps -a | grep conduit` 看是停了还是在反复重启。
2. `docker logs --tail 100 conduit-server`（换成对应的服务）看最后的报错。
3. 常见原因：磁盘满、内存不够被系统结束、它依赖的服务先坏了。先处理数据库、Redis，再处理应用。

### DatabaseUnavailable 数据库连不上（紧急）

1. `docker logs --tail 100 conduit-postgres`，磁盘是否满。
2. 分布式部署：`docker exec conduit-dist-postgres patronictl list` 看有没有主库。
3. 数据库恢复后，应用会自己重新连上，不用重启。

### ReplicaMissing 少了一份（注意）

服务还能用。找出停掉的那一份并恢复。分布式部署可以运行 `python check.py --env .env` 看全部状态。

### IngestStalled 设备在上报，但没有数据入库（紧急）

1. `docker logs --tail 100 conduit-transport-1`：是否连着 EMQX、写 Redis 是否报错。
2. `docker logs --tail 100 conduit-server`：写时序库是否报错。
3. 恢复后，排队的数据会自动入库。

### BacklogHigh 数据积压（注意）

1. 设备断网后集中补传时会短暂出现，看数字是否在下降。
2. 一直上涨时，看机器 CPU、内存、磁盘读写，和时序库日志。

### BacklogNearLimit 快要丢数据（紧急）

总线合计最多保留约 100 万条，超过后最早的会被清掉。先恢复 conduit-server 和时序库；一时恢复不了，让上报最频繁的设备先停一停。
改过总线保留条数（`conduit.bus.max-len`）的部署，要同时改规则里的 `1000000`。

### RulesNotProcessing 部分设备的告警规则没有在判断（紧急）

1. 「系统管理 → 规则引擎」看哪些流没有持有者或存档时间很旧。
2. 重启 conduit-server：`docker restart conduit-server`。它会从停下的位置补判还留着的数据，可能集中发出一批旧告警。

### RulesLagging 告警规则处理严重落后（紧急）

看数据库写入是否变慢、conduit-server 的 CPU 是否用满。重启后补判期间会短暂出现，看是否在下降。

### MessagesDropped 正在丢弃设备数据（紧急）

EMQX 里排队满了，说明 conduit-transport 取得不够快或停了。看它的日志和 Redis 写入速度。带消息编号（`id`）的设备会自己重发。

### DeadLettersHigh 无法处理的设备数据变多（注意）

首页「死信」按原因列出。常见的是某批设备格式不对、已停用，或没有绑定网关。

### RollupStale 历史数据汇总没算好（注意）

每天零点半起汇总前一天的数据，长时间范围的曲线靠它变快。没算好时曲线照常能看，只是慢。

1. `docker logs conduit-server 2>&1 | grep -i rollup | tail`，看报什么错。常见的是时序库太忙或报错，恢复后会自动补算。
2. 刚升级的大平台第一次补 30 天可能要几小时，看日志里是否在一天天往前算。

### PushAbnormal 推送或转发送不到（注意）

「数据推送」页看是哪个目标、报什么错，联系对应租户检查接收地址。平台会继续重试并在恢复后补发。

### BackupFailed 备份失败（紧急）

`docker logs --tail 50 conduit-backup`。常见原因是备份盘满了或没挂上。处理后执行 `docker exec conduit-backup backup now`，成功后告警自动恢复。详见[备份手册](../backup/README.md)。

### BackupStale 太久没有备份成功（紧急）

备份容器是否在运行，其余同上。改过备份间隔（`BACKUP_DB_INTERVAL_SECONDS`）的，要同时改规则里的小时数。

### BackupMissing 看不到任何数据库备份（紧急）

备份容器从没成功过，或者监控读不到备份结果。先看 `docker exec conduit-backup backup list` 有没有备份；有的话，检查 `BACKUP_DIR` 下的 `status` 目录是否挂给了 `conduit-node-exporter`。

### CertificateExpiring 证书快到期（注意）

加密入口正在用的证书 14 天内到期。把新的 `tls.crt`、`tls.key` 放进 `TLS_DIR` 覆盖旧的：网页 6 小时内自动用上，EMQX 几分钟内用上，分布式部署要重启 `haproxy` 容器。已经换过还在告警，重启告警里写的那个服务。平台每小时检查一次，换完后最多一小时恢复。

### DiskLow 磁盘快满（注意）

`df -h` 看是哪块盘，再找占空间的目录。常见的是旧镜像（`docker image prune` 前先看清楚会删什么）、日志、备份。

### DiskCritical 磁盘即将写满（紧急）

马上清理或扩容。不要手动删除数据库目录里的文件。

### MemoryLow 内存快用完（注意）

`docker stats --no-stream` 看谁占得多，也看有没有别的程序在同一台机器上。

## 改门槛

直接改 [`alerts.yml`](alerts.yml) 里对应规则的数字和 `for`（持续多久才算），然后：

- Compose：`docker compose up -d --force-recreate prometheus`
- Kubernetes：执行 `deploy/helm/sync-files.sh` 后 `helm upgrade`

升级部署包时这个文件会被覆盖，请记下改过的地方。

## 看现在有哪些告警

Prometheus 没有登录页，端口缺省只对本机开放。用 SSH 转发后在浏览器打开 `http://localhost:9090/alerts`：

```bash
ssh -L 9090:127.0.0.1:9090 <应用主机>
```

## 不用运维告警

`docker compose up -d --scale prometheus=0 --scale alertmanager=0 --scale node-exporter=0 --scale redis-exporter=0`，Kubernetes 设 `monitoring.enabled=false`。

## 测试

`bash deploy/monitoring/tests/run.sh`（需要 docker 与 python3）：规则语法、每条规则的触发与不触发、中英文说明与本手册小节是否齐全、发信配置。
