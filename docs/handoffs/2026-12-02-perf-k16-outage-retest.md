# 交接：K = 16 断网补传补测与性能后续（2026-12-02）

状态：已完成（2026-12-02 晚；后续候选优化见报告第 11 节「仍未做」）

## 已完成
- G1 + Lettuce 连接池（`38e0cb8`）、G1 下堆降为 60%（`c5acc9f`），已合入 main 并推送（`073299b`）。
- 每秒 1 条 8,000 台：基线不合格 → G1 + 池合格；K = 16 / 8 四轮合格且 CPU 更低。
- InfluxDB 4 GB 后断网补传（K = 64）计数守恒，仍因 p99 / 掉线不合格。
- K = 16 断网补测完成：守恒、零丢弃、零掉线、p99 3,120 ms（K = 64 为 11,004 ms）；所有者批准默认 K 改为 16、zone 队列改为 6 万（本分支 `perf/k16-default`）。
- 证据：`docs/test-reports/2026-12-02-perf-gc-redis-pool-k.md` 第 4～10 节。

## 未完成
1. ~~K = 16 断网补传补测~~ 已完成（报告第 10 节）。
2. ~~默认 K~~ 已决定为 16（队列 6 万）；部署包默认 `INFLUX_MEM_LIMIT` 已改为 4g（`9e713df`）。
3. 代码级优化：经 JFR 剖析已做两项（Lua 文本型脚本源 `d9a29a9`、身份批量回源 `e0e24f1`，报告第 11 节）；其余候选（合并两个 Lua、InfluxDB 分块并行写、流里存原始字节）未做，断网补传在优化后未复测。

## 当前部署
- 应用主机：`e0e24f1` 的 server / transport / simulator；`.env` 中 `INFLUX_MEM_LIMIT=4g`、`TRANSPORT_POOL_SIZE=16`；Redis `conduit:transport:pool-size` = 16。
- EMQX 主机：`EMQX_TRANSPORT_MAX_MQUEUE_LEN=60000`（两边 `.env` 一致），共享订阅 16 个。
- 压测主机已是新默认（K = 16、队列 6 万）。若要回到 K = 64：停 transport → 改 zone 队列为 15000 并重建 EMQX → 删 `conduit:transport:pool-size` → `TRANSPORT_POOL_SIZE=64` → 起 transport。

## 下一步
- 停 EMQX 主机上的无关开发服务前先征得所有者同意（所有者在用）。
- 压测命令见报告第 8 节；每轮结束等总线积压排空后用 `ladder.py check` 复核守恒。

## 凭据
- 平台管理员与 EMQX API key 在应用主机部署目录的 `.env` 中，脚本在主机上就地读取，不外传、不打印。
