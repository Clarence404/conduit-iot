# 自动备份与恢复

独立、拆分（应用主机）、分布式（节点 1）部署都自带备份容器，`docker compose up -d` 后自动运行，不停服务。

| 数据 | 频率 | 缺省保留 |
|---|---|---|
| PostgreSQL：租户、用户、设备、规则、告警、报表、固件 | 每小时 | 最近 48 份，另加 14 天每天一份 |
| InfluxDB：设备历史数据 | 每天 2 点 | 最近 7 天每天一份，另加最近 3 份；没变的文件不重复占空间 |

**不在备份里的**
- **`.env`**：口令和密钥，请另外保管，恢复到新机器时要用原来那份。缺了 `CONDUIT_JWT_SECRET`，已保存的推送密钥解不开。
- Redis：最新值、在线状态，设备重新上报后自动恢复。
- 数据转发还没送出去的数据。

## 先做这件事：换一块盘

备份缺省放在 `deploy/backups`，和数据在同一块盘上，**盘坏了会一起丢**。正式环境请在 `.env` 里指到另一块盘或 NAS，用绝对路径：

```
BACKUP_DIR=/mnt/backup/conduit
```

改完执行 `docker compose up -d backup`。目录只有 root 能读。NAS 不支持硬链接时，历史数据每份都会完整复制，空间按「份数 × 历史数据大小」准备。

其他设置（间隔、份数、几点备份）见 `.env.example`。

## 看备份是否正常

```
docker exec conduit-backup backup list     # 有哪些备份
docker exec conduit-backup backup now      # 立即备份一次，升级前建议执行
docker logs conduit-backup                 # 每次的结果
```

分布式部署的容器名是 `conduit-dist-backup`。太久没有备份成功时，`docker ps` 里显示 `unhealthy`。失败后 10 分钟自动重试，已有的备份不受影响。

## 恢复

在部署目录（`docker-compose.yml` 所在目录）执行：

```
bash ../backup/restore.sh                              # 列出备份；拆分部署是 ../../backup/restore.sh
bash ../backup/restore.sh 20261225-140000              # 说明将要做什么，不改任何东西
bash ../backup/restore.sh 20261225-140000 --apply      # 真正恢复
```

取不晚于这个时间的最近一份。只恢复一种时加 `--only db` 或 `--only history`。

大部分工作在停机之前做完，停机通常一两分钟。**原来的数据改名留着，不删除**，需要的空间约为数据库与历史数据各一份；确认没问题后按脚本最后打印的命令删除。

**恢复到新机器**
1. 放好同一版本（或更新版本）的部署包和**原来的 `.env`**，`docker compose up -d`，等它启动好。
2. 把备份目录里的 `db/`、`history/` 复制到新机器的备份目录（保留属主，例如 `tar xpf`）。
3. 执行上面的恢复。新机器自己也会备份空库，**看清设备数再选时间**。

**分布式部署**：在节点 1 执行；先在另外两台执行 `docker compose stop conduit-server conduit-transport`，恢复完再启动。忘了停时脚本会发现并中止，不会改动数据。

**换回原来的数据**：停掉 server、transport 和模拟器，把名字换回来，再启动。`<时间>` 见恢复时打印的名字：

```
docker exec conduit-backup psql -d postgres -c 'alter database conduit rename to conduit_restored' -c 'alter database conduit_before_<时间> rename to conduit'
```

历史数据同理：停掉 influxdb，把数据卷里的 `data` 移开，`data-before-<时间>` 改名为 `data`。

## 恢复之后会看到什么

- 备份之后改的配置没有了，要重新改。备份之后的历史数据用「系统管理 → 数据重放」补，能补多少取决于总线里还留着多少（合计约 100 万条，每次最多 6 小时）。
- Redis 还在时，规则会把备份之后的数据重新算一遍，**那段时间的告警会自动补出来**，告警邮件、事件推送和数据转发可能重复发一次。
- 备份时正在执行的批量任务会变成「已暂停」，确认哪些设备已经做过再决定继续还是取消，避免重复下发。
- 备份之后新建的设备不见了；换过密钥的设备连不上，要重置密钥。
- 恢复历史数据后，7 天、30 天的曲线会先变慢：小时汇总全部重算，算完之前直接查原始数据，结果不受影响。
- 设备影子：设备记住的版本可能比平台新，之后的期望值会被设备忽略，需要清除设备上保存的版本，见设备接入指南第 7 节。

## 测试

`bash deploy/backup/tests/run.sh`（需要 Docker，约 1 分钟）验证连不上数据库、磁盘写满、中途被杀等情况，不碰已有的容器。
