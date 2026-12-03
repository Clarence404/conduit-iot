# Redis 哨兵配置模板（只读挂载）。容器首次启动时由 compose 中 sentinel 服务的入口用 sed 渲染到数据卷 /data/sentinel.conf，
# 之后不再覆盖：哨兵运行中会把当前主库、已知从库与其他哨兵、配置纪元写回该文件，重启后据此继续，
# 而不是退回到「节点 1 是主库」的初始状态。要按改过的 .env 重新渲染，先停容器、删掉数据卷中的 sentinel.conf 再启动。

bind __NODE_ADDR__ 127.0.0.1
port __SENTINEL_PORT__
protected-mode no
dir /data

# 对其他哨兵与客户端宣告本机地址（host 网络下即真实地址）
sentinel announce-ip __NODE_ADDR__
sentinel announce-port __SENTINEL_PORT__

# 主库名 conduit（应用的 SPRING_DATA_REDIS_SENTINEL_MASTER），初始主库为节点 1；quorum 2：三个哨兵中两个认定主库下线才切换
sentinel monitor conduit __NODE1_ADDR__ __REDIS_PORT__ 2
# 切换时限（spec 第 11 节：30 秒内完成）：失联 5 秒判主观下线，随即投票、提升从库，通常 10 秒内完成
sentinel down-after-milliseconds conduit 5000
sentinel failover-timeout conduit 20000
sentinel parallel-syncs conduit 1
