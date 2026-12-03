# Redis 配置模板（只读挂载）。容器首次启动时由 compose 中 redis 服务的入口用 sed 渲染到数据卷 /data/redis.conf，
# 之后不再覆盖：哨兵切换主从时会用 CONFIG REWRITE 把当前的 replicaof 写回该文件，重启后保持切换后的角色。
# 要按改过的 .env 重新渲染，先停容器、删掉数据卷中的 redis.conf（数据文件保留）再启动。
# 不设口令，与独立部署、拆分部署一致：网络边界由三台主机的防火墙负责（见 README）。

bind __NODE_ADDR__ 127.0.0.1
port __REDIS_PORT__
# 不设口令且监听非回环地址时必须关闭保护模式，否则其他节点与应用容器的连接全部被拒
protected-mode no
dir /data

# 持久化：写命令回复前刷盘，重写期间也 fsync（与独立部署相同）；已确认的总线消息不只留在页缓存
appendonly yes
appendfsync always
no-appendfsync-on-rewrite no

# 主从：从库对外宣告节点地址（host 网络下即真实地址），哨兵与客户端按它连接
replica-announce-ip __NODE_ADDR__
replica-announce-port __REDIS_PORT__
replica-read-only yes
# 没有任何从库在 10 秒内确认时主库拒绝写入：宁可报错，也不在只剩主库时接收之后可能随切换丢失的数据。
# 每台都设置，从库被提升后同样生效
min-replicas-to-write 1
min-replicas-max-lag 10
# 注意：上面这条拒绝的是**所有写命令**，不只是总线：身份租约续期、身份缓存、在线状态、最新值、死信都会报 NOREPLICAS。
# 正在全量同步（传 RDB）的从库不算可用从库：挂一台时剩下的那个从库一旦需要全量同步，同步期间整个平台写不进 Redis
# （transport 续期失败即停掉全部身份，入库全停）。下面两项就是为了让短暂断开后走增量同步、全量同步不被打断。

# 复制积压缓冲：从库断开后重连，只要缺的数据还在积压里就走增量同步（不传 RDB）。
# 估算：积压 ≥ 主库写入字节速率 × 想吸收的断开时长。约 10,000 条/秒（每条约 1 KB，含最新值等附带写入约 20 MB/秒）时，
# 512mb 约可吸收 25 秒断开；写入更快或要吸收更长断开时按比例调大。主库与每个从库各占一份（从库被提升后要用它），主机内存要预留。
repl-backlog-size __REDIS_REPL_BACKLOG_SIZE__
# 主库给每个从库的输出缓冲上限（硬上限 软上限 软上限持续秒数）。全量同步期间主库要把这段时间的全部写入缓存在这里，
# 超过即断开从库、全量同步重来，大流量下会反复同步永远追不上（Redis 缺省 256mb 64mb 60 太小）。
# 最坏时主库要为两个从库各占满一份硬上限：主机内存按「数据集 + 积压 + 2 × 硬上限」预留（Redis 容器不设 mem_limit）。
client-output-buffer-limit replica __REDIS_REPLICA_OUTPUT_BUFFER_LIMIT__

# 初始角色：节点 1 为主库（此行为空），节点 2、3 以 replicaof 节点 1 启动；之后的主从由哨兵决定
__REPLICAOF__
