# 压测脚本

对 Conduit IoT 做容量测试、压力测试与改造前后回归对比的脚本。

这些脚本在 2026-10-28/29 的压测中实际使用过，产出见
[`../../test-reports/2026-10-29-capacity-after-batching.md`](../../test-reports/2026-10-29-capacity-after-batching.md)。

## 文件

| 文件 | 作用 |
|---|---|
| `loadgen.py` | 多进程 MQTT 发压器：建设备、刷新密钥、按速率发布、统计 PUBACK 时延 |
| `ladder.py` | 阶梯压测：逐档加设备、按守恒与稳定性判据自动判定；支持多台电脑一起发压 |
| `capacity_test.py` | 容量测试：逐级加压，找积压不增长的最大稳态速率 |
| `tb_bench.py` | ThingsBoard 对照压测：建设备、复用 ladder 发压、数 `ts_kv` 行、采样容器指标（见下文「与 ThingsBoard 对照」） |
| `http_bench.py` | HTTP（V1.1-A）与 CoAP（V1.1-D，`--base coap://…`）上报压测：N 台设备按固定间隔 POST，没收到 200 就按原 `ts` 重发，最后核对入库条数 |
| `remote.py` | 压测机远程助手：SSH 执行、上传、查 Prometheus、数 InfluxDB 行数、数 EMQX 日志 |
| `config.example.json` | 配置模板 |
| `LOADGEN.md` | 发压器的设计说明（为什么是多进程） |

`config.json` 与 `devices.json` 含凭据，**已在 `.gitignore` 中，不得提交**。

## 准备

```bash
cd docs/script/loadtest
pip install paho-mqtt paramiko
cp config.example.json config.json     # 填入压测机地址、租户管理员账号、SSH 凭据
python loadgen.py provision --devices 600   # 建 600 台压测设备，密钥存入 devices.json
```

`provision --devices N` 把设备**补齐到 N 台**：产品已存在则复用，`devices.json` 中已有的设备保留，只并发新建差额
（`--concurrency`，默认 8），令牌过期自动重新登录，每 500 台落盘一次，中断后重跑会接着补。

## 海量低频设备（fleet 模式）

真实设备是每台隔几秒报一次（如 2 万台、每 10 秒一条），瓶颈在连接数而不是单连接速率，用 `--fleet`：

```bash
python loadgen.py run --devices 20000 --rate 0.1 --seconds 1800 --fleet
```

默认模式每条连接 `loop_start()` 一个线程，外加一对唤醒用的回环套接字（Windows 上占临时端口），几千台以上时发压机的
线程、内存与端口会先于服务端耗尽。fleet 模式每个进程（默认每 2,500 台一个）用单个事件循环 select 全部连接，
按 `--connect-rate`（每进程每秒，默认 200）匀速建连，`--connect-timeout`（默认 120 秒）内等齐 CONNACK。

**Windows 发压机的临时端口默认只有 16,384 个**（`netsh int ipv4 show dynamicport tcp`），超过约 1.6 万条连接会建连失败。
需以管理员身份扩大范围，压测后可改回默认：

```bash
netsh int ipv4 set dynamicport tcp start=10000 num=55535
netsh int ipv4 set dynamicport tcp start=49152 num=16384
```

## 每次压测前必须先刷新密钥

```bash
python loadgen.py refresh
```

**不跑这一步，测出来的可能是废数据。** 压测产品带物模型，旧版演示模拟器会把它当成演示产品
接管：`SIM_TENANTS=*` 使其扫描所有租户的物模型产品，并给每个产品的前
`SIM_MAX_DEVICES_PER_PRODUCT` 台设备重置密钥（压测机上是 100）。被重置的设备在
`devices.json` 里的密钥随即失效；反过来，`refresh` 也会作废模拟器手里的那 100 台，模拟器重连被拒。

2026-10-30 起模拟器默认 `SIM_EXCLUDE_PRODUCTS=压测产品`，不再碰压测产品，两边不再互相作废。
升级后先 `refresh` 一次即可；若 `.env` 把它配成空或改了压测产品名，冲突会回来。
看板「设备鉴权」图的「拒绝·wrong_secret」不为 0 即是密钥对不上。

失效的方式极其隐蔽——paho 的 `connect()` 只发起 TCP，CONNACK 在网络线程里才到，
**鉴权被拒不会抛异常**。脚本照样报「连接数 600」「客户端错误 0」，而那 100 台的
publish 全部堆进本地队列、一条也发不出去，断开时静默丢弃。

2026-10-29 为此付出过代价：名义目标 10,000/秒实际只喂进 8,333，EMQX 恰好收到 8,334，
于是被当成「约 8,300 条/秒的入口天花板」写进了测试报告与架构决定（见该日报告的更正）。

**识别特征：接入量永远恰好是名义目标的某个固定比例**（当时是 5/6）。真正的容量上限
是一个绝对值，不会随你给多少而按比例缩放。看到固定比值，先查负载端。

现在 `run` 会等 CONNACK 到齐，只要有设备未通过鉴权就直接报错退出（退出码 2），
不会再把结果算出来。

## 阶梯压测（推荐）

```bash
python ladder.py run --plan 2000,5000,8000,10000,12000,15000,18000,20000 --rate 1 --hold 300
```

另一种用法是**设备数固定、逐档提速**，专测消息吞吐（接入 QPS / 入库 TPS），计划见
[`2026-10-30-conduit-qps-tps-1k-devices-test-plan.md`](../../superpowers/plans/2026-10-30-conduit-qps-tps-1k-devices-test-plan.md)：

```bash
python ladder.py run --devices 1000 --rate-plan 2,5,8,10,12,15,18,20 --hold 300
```

第三种用法是**按真实设备画像**长时间运行（对外承诺的容量以它为准，见
[`2026-11-12-conduit-loadtest-methods-test-plan.md`](../../superpowers/plans/2026-11-12-conduit-loadtest-methods-test-plan.md) 测法四）：

```bash
python ladder.py run --plan 10000 --hold 1800 --mix 60:0.7,15:0.25,1:0.05 --points 30 --id-ratio 0.5 --per-process 2500
```

- `--points N`：每条报文的测点数（1～30，默认 3）。压测产品的物模型共 30 个三相电表测点，`provision` 会补齐缺少的属性。
- `--mix 间隔:占比,…`：按占比给设备分配上报间隔（秒），每台设备的间隔按设备序号确定性分配，重跑不变。
  给出 `--mix` 时每台速率由混合比例算出，不再用 `--rate`；上例每台平均每秒 0.07833 条，1 万台约 783 条/秒。
- `--id-ratio R`：比例为 R 的设备在报文中带 `id`（可靠上报），并像真实设备一样订阅 `down/ack` 回执；
  结果另列「可靠上报回执 / 带 id 发出」。不订阅的话，平台的 QoS 0 回执没有接收者，EMQX 会计入丢弃，导致守恒判定误报。
- 这三项只在 fleet 模式（`--plan`）下生效。

上面第一条命令是每台设备每秒 1 条，逐档加设备；每档全部设备连上后稳态保持 `--hold` 秒，停止后等 30 秒排空，再自动判定，
首个不合格的档位即停。结果（每档一个 JSON）与 `summary.md` 写在 `results/<开始时间>/`（不入库，见 `.gitignore`）。

**判据**（任一不满足即不合格）：

1. 全部设备通过鉴权。首次被拒或超时的设备会像真实设备一样退避重连（2、4、8… 秒，`--connect-retries` 轮，默认 1），重连后仍被拒才算；首次被拒数照实列出。
2. 守恒：客户端收到 PUBACK 的条数 = InfluxDB 中压测产品在本档时间窗的**实际行数**，EMQX 丢弃与死信均为 0。
   压测产品只有发压器在报（模拟器默认排除它），所以行数就是真值；不用 Prometheus 中两个计数器相减——两端抓取时刻不同，
   且「入库」含模拟器流量，实测会差几百条。
3. 运行中没有设备掉线（按设备去重）。
4. PUBACK 时延 p99 ≤ 1 秒（`--p99-limit`）。时延是在全部已确认消息中等概率抽样的，不是只看开头。
5. 稳态结束时总线积压（lag + 待确认）与 transport 会话队列都不超过 5 秒的流量——超过说明入库跟不上、在越堆越多。
6. EMQX 日志中没有连接被强杀 / 队列满 / emfile，也没有过载告警（`alarm_is_activated`，如 `runq_overload`）。
7. 结果可信，两项都要满足，否则本档判为「结果不可信」并停止：
   - 最忙的发压进程不超过单核 85%：每个进程在稳态期间用 `time.process_time()` 自己计时；超过说明发压端自己成了瓶颈。
   - 宿主机整机 CPU 平均不超过 85%：Windows 上每档用自带 `typeperf` 采样；超过说明物理机打满，同机的被测 VM 抢不到 CPU。
   整机 CPU 包含同机的 VMware 虚拟机与系统开销，**不等于发压程序的占用**，VMware 的占用另列一栏。
   2026-11-12 实测 8,000 条/秒时：8 个发压进程合计约 2.2 个核（整机 8%），VMware 约 22%，整机约 45%。
   2026-11-12 以前的报告里「发压机 CPU」一列其实是整机 CPU。

EMQX 与应用分机部署（`deploy/split`）时，在 `config.json` 中加 `"emqx_docker": "tcp://<EMQX 主机>:2375"`，
`ssh.env_file` 指向应用主机上部署包的 `.env`（读 InfluxDB token，就地使用、不回传）。

### 集中上线与断网补传（测法五）

```bash
# 集中上线：不限速建连（每进程能多快就多快），看 CONNACK 时延与鉴权
python ladder.py run --plan 25000 --hold 120 --mix 60:0.7,15:0.25,1:0.05 --points 30 --id-ratio 0.5 --per-process 2500 --connect-rate 0 --connect-retries 4
# 断网补传：稳态第 300 秒起全部设备断网 300 秒，恢复后每台按 1 条/秒补传
python ladder.py run --plan 25000 --hold 1200 --mix 60:0.7,15:0.25,1:0.05 --points 30 --id-ratio 0.5 --per-process 2500 --outage 300:300:1.0 --replay-rate 1
```

- `--connect-rate N`：每个发压进程每秒建连数，`0` 为不限速。结果另列 connect() 到 CONNACK 的 p50 / p99 / 最长，以及本档鉴权按「原因/结论」的计数增量（含演示模拟器自身的重连）。
- `--connect-retries N`：被拒或超时的设备退避重连的最多轮数。
- `--outage 开始秒:时长秒:占比`：稳态开始后到「开始秒」，按占比选出的设备先停发、等在途 PUBACK 收完再断开，这样「已发未确认」的条目不会让 PUBACK 与入库行数对不上。断网期间照常按画像生成报文，原样存进本地队列，ts 与 id 都不变。到点后这些设备同时重连。
- `--replay-rate N`：重连后每台每秒补传 N 条积压。补传期间新产生的报文排在积压之后，补完转为正常上报；稳态结束时没补完的继续补，最多再等 900 秒。
- 判据在上面七条之外再加一条：断网设备全部连回，积压全部补完。结果另列断网台数、本地积压条数、重连次数、重连 CONNACK p99、补完积压的最长用时。

### 多台电脑一起发压

单台电脑发压时，发压程序与被测服务常抢同一台物理机的 CPU 和内存（本地 VM 压测实测宿主机可用内存降到 330 MB），
测到的会是发压机的上限。把负载分到几台电脑上：

1. 每台电脑：装 Python 3 与 `pip install paho-mqtt`；拷入本目录，以及 `config.json`、`devices.json`
   （含设备密钥，私下传递，不要提交或发到公开渠道）。`config.json` 的 `mqtt_host` 填这台电脑能连到的 EMQX 地址。
   EMQX 跑在某台电脑的 VMware NAT 网络里时，别的电脑连不进去：在那台电脑的 VMware「虚拟网络编辑器 → NAT 设置 → 端口转发」
   把宿主机 1883 转发到 EMQX 虚拟机的 1883，并在宿主机防火墙放行；或把 EMQX 虚拟机改为桥接网卡。
2. `devices.json` 至少要有 n × ceil(最大档位 / n) 台：`python loadgen.py provision --devices <台数>`（在任一台上建好再分发）。
3. 各电脑用**同一组** `--plan` / `--rate` / `--hold` / `--start-at`，各给不同的 `--shard`。第 k 台用 devices.json 中
   第 (k-1) × ceil(最大档位 / n) 台起的一段，互不重叠：

   ```bash
   python ladder.py run --plan 2000,5000,10000 --rate 1 --hold 300 --start-at 15:00 --shard 1/3
   python ladder.py run --plan 2000,5000,10000 --rate 1 --hold 300 --start-at 15:00 --shard 2/3   # 第二台
   python ladder.py run --plan 2000,5000,10000 --rate 1 --hold 300 --start-at 15:00 --shard 3/3   # 第三台
   ```

   各机按约定时刻同步换档（第 k 档在开始时刻 + k ×（建连预留 120 + hold + 间隔 60）秒开始），所以各电脑时钟要准
   （Windows 默认的网络对时即可）。多机模式只发压、不判定。
4. 结束后把各电脑的 `results/<时间>/` 目录拷到一台能 SSH 到应用主机的电脑上，合并判定：

   ```bash
   python ladder.py check results-a results-b results-c
   ```

## 跑一次容量测试

```bash
python capacity_test.py --levels 3000 4000 5000 6000 --devices 600 --seconds 180
```

逐级加压，每级 180 秒，输出每级的接入 QPS、入库 TPS、两个队列深度，最后给出
「可持续稳态容量」。默认会先停掉演示模拟器以取干净基线，结束后自动恢复
（不想停就加 `--keep-simulator`）。

## 只发压、不做判定

```bash
python loadgen.py run --devices 600 --rate 10 --seconds 180
python loadgen.py run --devices 600 --rate 16.7 --seconds 120 --workers 28
```

`--rate` 是**每台设备每秒**的条数，总目标 = 设备数 × rate。
`--workers` 默认取 CPU 核数。

## 读数的口径（最重要的一节）

### 速率证明不了不丢，计数才行

**合格的判据是计数守恒，不是速率峰值。** 过载时 EMQX 先 PUBACK 再丢弃，入库 TPS
看着照样不低，但消息已经少了一截。一次合格的容量测试要比对五个独立口径，全部相等：

| 口径 | 来源 |
|---|---|
| 客户端 publish 次数 | loadgen 的「实际发送」 |
| 客户端 PUBACK 数 | loadgen 的「已确认」 |
| EMQX 接收数 | `emqx_messages_received` 的**计数差**（不是 rate） |
| 流水线入库数 | `conduit_pipeline_processed_total{type="property"}` 的计数差 |
| **InfluxDB 实际行数** | 直接 SQL `count(1)`，不经过应用的内存计数器，最有分量 |

同时要求：`emqx_messages_dropped` 增量为 0、死信增量为 0、EMQX 失效日志
（`mailbox_overflow` / `maximum heap size` / `mqueue_is_full`）为 0。

截取失效日志必须按**本档起始时刻**锚定（`docker logs --since <VM 的 RFC3339 时刻>`），
用 `--since 12m` 会把上一档过载的日志数进来，把合格的档位误判成不合格。

### PUBACK 的含义

**客户端只能证明「平台已持久接收」（PUBACK），不能证明已入库。**

过载时 EMQX 会先向设备 PUBACK，再在订阅端队列满时丢弃——不携带消息 `id`
的设备会拿到确认而数据并未进入平台，且无从得知（2026-10-28 实测一轮丢弃 51,671 条）。

| 要回答的问题 | 看哪个数 |
|---|---|
| 接入 QPS | 服务端 `emqx_messages_received`，或客户端的 PUBACK 速率 |
| **入库 TPS（对外承诺只能用这个）** | 服务端 `conduit_pipeline_processed_total` |
| 是否超容量 | `conduit_transport_session_mqueue_len` 与消费组 `lag` 是否**持续单调上涨** |
| 数据多久能查到 | `conduit_pipeline_ingest_latency_seconds_bucket` 的分位数 |

## 三类测试（`CLAUDE.md` 的约定）

压测报告必须写明属于哪一类：

| 类型 | 目的 | 速率 |
|---|---|---|
| **容量测试** | 找积压不增长的最大稳态速率 | 逐级上调到队列持续增长，回退一档 |
| **压力测试** | 刻画失效模式与恢复能力 | 刻意过载，**必须同时核对失效日志** |
| **回归对比** | 改造前后比吞吐 | 固定在容量以下的同一速率 |

## 两条方法纪律（都是踩过坑换来的）

**一、速率由 Prometheus 的 `rate()` 计算，不要在外面对计数器做差分。**
抓取间隔 15 秒加上 SSH 往返耗时不固定，自行差分噪声极大——实测同一档位单点值
从 1,570 跳到 3,799，中位数被压到 2,400，据此一度误判结论有问题。

**二、判「容量以内」之前，先确认实际喂进去的量达到了目标。**
若负载端没打满，队列同样不涨，会把「客户端打不动」误判成「系统游刃有余」。
`capacity_test.py` 要求接入 QPS 中位达到目标的 85%，否则标注「结论不可用」。

还有一条操作纪律：**测量期间不要在压测机上做别的事**。曾因一边测一边推面板、
重启 Grafana，把中位数压到 397 而峰值是 3,624，整组数据作废。

## 与 ThingsBoard 对照

`tb_bench.py` 用同一个发压器、同一套判据压 ThingsBoard，结果见 `docs/test-reports/2026-11-14-thingsboard-comparison.md`。

- `provision --devices N`：在 Demo 租户下逐台建设备（令牌即 access token），写入 `tb-devices.json`；账号读环境变量 `TB_USER` / `TB_PASSWORD`。
- `run`：每档调用 `ladder.py run --no-check`，经环境变量 `LOADGEN_DEVICES`、`LOADGEN_MQTT_HOST` 把发压器指向 ThingsBoard；负载结束后自己判定守恒、积压、掉线、p99。
- `TB_STACK=kc`：切换到 Kafka + Cassandra 部署，设备文件为 `tb-devices-kc.json`，在 Cassandra 中逐设备数行，积压取 Kafka 消费组滞后。
- 设备文件含 access token，已在 `.gitignore` 中。
- ThingsBoard 没有业务回执，fleet 模式对 ThingsBoard 设备不发 `id`。

## 已知限制

- 单机发压有上限；要再往上需要多台机器并发。
- `remote.py` 用口令登录 SSH，仅适用于实验室内的压测机；生产环境应改用密钥。
