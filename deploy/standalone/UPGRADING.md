# 独立部署：版本升级与回退

部署方式见 [`README.md`](README.md)。常规升级：删除旧的 `artifacts/`，把新包解压到同一目录（`.env` 不在包内，会保留），`docker compose up -d --build`。
**跨越下列任一版本时，按对应小节的顺序与额外步骤执行**；按时间倒序排列，从旧版本连跳多个版本时由旧到新逐节检查。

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
