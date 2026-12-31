# Kubernetes 部署（Helm）

一条命令把整套 Conduit 装进 Kubernetes。k3s、标准 Kubernetes、云厂商的集群都能用（1.27 及以上）。

## 先看适不适合

| | 这个部署包 | 分布式部署（`deploy/distributed`） |
|---|---|---|
| server、transport、web 坏了一个 | 自动补上，业务不中断 | 自动补上 |
| 不放数据的机器坏了 | 约 1 分钟内有一部分网页请求失败，之后自动恢复 | 自动恢复 |
| **放数据的机器坏了** | **业务停止，等它恢复，或用备份恢复到别的机器** | 自动切换（时序库除外） |
| 扩容、升级 | 改一个数字；逐个替换，不中断 | 手工改编排 |

PostgreSQL、Redis、InfluxDB、EMQX 在这里各只跑一份。要求任意一台断电都自动恢复的，用分布式部署，或者把这四个换成外部的高可用服务。

## 安装

需要 `kubectl`、`helm`，集群里有缺省的存储（k3s 自带）。

```bash
# 1. 镜像：有镜像仓库就推上去；没有就导出，在每台机器上导入
bash images.sh build v0.8.0
bash images.sh push v0.8.0 registry.example.com/conduit      # 有仓库
bash images.sh save v0.8.0 conduit-images.tar                # 没有仓库
bash images.sh import conduit-images.tar                     # k3s 的每台机器上都执行

# 2. 生成口令。最后会打印两个管理员的初始口令，只打印这一次
bash create-secret.sh conduit conduit-secrets

# 3. 安装
helm install conduit ./conduit -n conduit --set existingSecret=conduit-secrets --set image.tag=v0.8.0
```

有仓库时第 3 步加 `--set image.registry=registry.example.com/conduit`。约 2 分钟后全部就绪：`kubectl -n conduit get pods`。

- 网页：`http://<任一机器地址>:30090`
- 设备接入（MQTT）：`<任一机器地址>:30883`
- 想先看演示数据和模拟设备：加 `--set demo.enabled=true`，正式环境不要开。

k3s 的安装见[官方文档](https://docs.k3s.io/installation)。没有外网时用它的离线安装包。

## 常用设置

全部参数和说明在 [`conduit/values.yaml`](conduit/values.yaml)。改动多时写成自己的文件，用 `-f my-values.yaml`。

| 想做什么 | 参数 |
|---|---|
| 能升级固件 | `server.otaDownloadBaseUrl`，填设备能访问的网页地址 |
| 发告警邮件 | `smtp.host`、`smtp.port`、`smtp.from`；密码放在口令 Secret 的 `smtp-password` |
| 用域名和 HTTPS | `web.ingress.*`，证书 Secret 填 `web.ingress.tlsSecret`。只从域名访问时把 `web.service.type` 改为 `ClusterIP`，否则 30090 仍能明文打开、但登录后会掉线 |
| CoAP 上报 | 设 `transport.coap.enabled=true`，设备连 UDP 30683；填 `transport.coap.tlsSecret` 后另有加密端口 30684。同时把 `transport.resources.limits.memory` 提到 768Mi。这个部署方式下 CoAP 没有实际跑过 |
| 设备加密接入 | 先 `kubectl -n conduit create secret tls conduit-tls --cert=tls.crt --key=tls.key`，再设 `emqx.tlsSecret=conduit-tls`，设备连 30884。更新 Secret 后几分钟内新连接就用新证书 |
| 用云上的数据库 | `postgresql.enabled=false`，填 `postgresql.external.*`；Redis、InfluxDB、EMQX 同理 |
| 数据放到指定机器 | `postgresql.nodeSelector` 等四项，**k3s 自带存储时必须想好**：数据在哪台建的，以后就固定在哪台 |

## 扩容

```bash
kubectl -n conduit scale deploy conduit-server --replicas=3
```

临时扩用上面这条；要长期保留，用 `helm upgrade` 改 `server.replicas`，否则下次升级会变回去。transport 不要超过 8 个（MQTT 身份数的一半）。

## 升级与回退

```bash
helm upgrade conduit ./conduit -n conduit -f my-values.yaml --set image.tag=v0.9.0
helm rollback conduit -n conduit
```

- **升级前先备份**：`kubectl -n conduit exec deploy/conduit-backup -- backup now`。
- 服务逐个替换，不中断。每个版本的特别注意事项（先升哪个、能否回退）见 [`../standalone/UPGRADING.md`](../standalone/UPGRADING.md)，同样适用。数据库改动不会随回退撤销。
- 只换应用版本时，数据库、Redis、时序库和 EMQX 不会重启。从 2026-12-28 之前的版本升上来的那一次会重启它们，网页和接口会中断一两分钟。
- 开着演示数据时，升级完再重启一次模拟器：`kubectl -n conduit rollout restart deploy/conduit-simulator`。它可能先于新 server 启动，读到旧的物模型。
- 改了 `../dev/emqx`、`../backup` 或 `../monitoring` 的文件后，执行 `bash sync-files.sh` 再升级。

## 备份与恢复

自动备份缺省开启：数据库每小时，历史数据每天。**正式环境要放到别的盘或 NAS**，例如：

```yaml
backup:
  volume: { nfs: { server: 192.0.2.20, path: /backup/conduit } }
```

```bash
kubectl -n conduit exec deploy/conduit-backup -- backup list
bash restore.sh 20261225-140000            # 说明将要做什么
bash restore.sh 20261225-140000 --apply    # 真正恢复，原来的数据改名留着
```

恢复后会看到的现象见 [`../backup/README.md`](../backup/README.md)。恢复到新集群时，先用**原来的口令 Secret** 装好，再把备份文件放进备份卷。

用了外部数据库或时序库时，自动备份不启用，由外部服务自己备份。

## 卸载

`helm uninstall conduit -n conduit`。数据卷、备份和口令都会保留；确认不要了再自己删 `kubectl -n conduit delete pvc --all`。

## 运维告警

缺省开启。**正式环境要填收件人和发信服务器**：`monitoring.emails`、`smtp.*`，见[运维告警手册](../monitoring/README.md)。

- 只需要本命名空间 Pod 名单的只读权限；每台机器上的采集程序要只读挂载根目录，集群禁止挂载主机目录时设 `monitoring.enabled=false`。
- 指标只存在临时空间，监控换机器后重新开始。
- 集群已有自己的 Prometheus 时可以关掉，把 `conduit/files/monitoring/alerts.yml` 导入过去；「应有份数」`conduit:expected` 要自己定义。

## 网页控制台（可选）

部署包不带控制台。推荐 [Headlamp](https://headlamp.dev/)，占内存少，有中文，能看状态、日志，也能重启和扩容：

```bash
kubectl apply -f headlamp.yaml            # 打开 http://<任一机器地址>:30080
kubectl -n headlamp create token console-admin --duration=720h   # 登录令牌，有管理员权限，别发给别人
```

## 已知限制

- 机器突然断电后，集群约 50 秒才判定它失联，这期间约一半的网页和接口请求会失败或变慢；设备上报不丢。再过 30 秒（`failoverSeconds`）把服务移到别的机器。
- 每台机器的打开文件数上限要够大（每条设备连接占一个）。EMQX 启动日志第一行会打印实际值，应为几十万以上。
- 机器恢复后，已经移走的服务不会自动移回来；想重新分散，执行 `kubectl -n conduit rollout restart deploy conduit-server conduit-transport conduit-web`。
- 机器之间的时钟要同步。
- 没有做容量测试；数值沿用 Compose 部署压测过的设置。
- 不支持 Redis Cluster。
