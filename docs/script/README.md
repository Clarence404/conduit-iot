# 测试工具

压测、持久性验证和排查用的脚本，按用途分目录。演示数据脚本在 [`deploy/demo/`](../../deploy/demo/README.md)。

| 目录 | 用途 | 说明 |
|---|---|---|
| [`loadtest/`](loadtest/) | **压测**：容量测试、压力测试、改造前后回归对比 | 见 [`loadtest/README.md`](loadtest/README.md) |
| [`durability/`](durability/) | **持久性验证**：Redis AOF 与 EMQX 的故障注入实验，以及 `appendfsync` 的 `everysec` / `always` 对照；`influx_backup_check.py` 验证边写边备份 InfluxDB 能否完整恢复 | 用法见 [持久性验证报告](../test-reports/2026-10-19-durability-validation.md)「复现入口」，原始结果 `durability/2026-10-19-durability-results.json` |
| [`bus/`](bus/) | **总线分区**：`bus_slot.py` 按 `BusSlots` 同算法算设备槽号（MurmurHash3 x86_32 取模 1024） | `python3 docs/script/bus/bus_slot.py <deviceKey>...`；`--self-test` 自检 |

## 凭据

`loadtest/config.json` 与 `loadtest/devices.json` 含地址、账号口令与设备密钥，
**已在 `.gitignore` 中，不得提交**。其余脚本的凭据一律从环境变量或命令行参数读取
（例如 `durability/verify.py` 读 `CONDUIT_SSH_PASSWORD`）。

仓库是公开的：不要把 IP、本机路径、用户名、口令、token 写进任何受版本控制的文件。

## 这些脚本各自产出过什么

| 目录 | 对应的测试报告 |
|---|---|
| `loadtest/` | 全部见 [测试报告索引](../test-reports/README.md)「压测与性能」，例如 [2026-11-13 真实设备画像](../test-reports/2026-11-13-loadtest-methods-3-4.md)；早期的 [2026-10-29 容量测试](../test-reports/2026-10-29-capacity-after-batching.md)（容量结论已作废）、[2026-10-28 瓶颈定位](../test-reports/2026-10-28-pipeline-redis-roundtrips.md) |
| `durability/` | [持久性验证](../test-reports/2026-10-19-durability-validation.md) |
