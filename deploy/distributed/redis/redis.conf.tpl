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

# 初始角色：节点 1 为主库（此行为空），节点 2、3 以 replicaof 节点 1 启动；之后的主从由哨兵决定
__REPLICAOF__
