# Patroni 配置模板（只读挂载，容器启动时由 compose 中 postgres 服务的入口用 sed 渲染到 /tmp/patroni.yml）。
# 占位符只有地址、端口与名称；口令不进本文件，经 Patroni 原生环境变量注入
# （PATRONI_SUPERUSER_PASSWORD、PATRONI_REPLICATION_PASSWORD、PATRONI_RESTAPI_PASSWORD，见 docker-compose.yml），
# 因此口令中的任何字符都不需要 YAML 转义。
scope: conduit
namespace: /conduit-dist/
name: node__NODE_ID__

restapi:
  listen: __NODE_ADDR__:__PATRONI_PORT__
  connect_address: __NODE_ADDR__:__PATRONI_PORT__
  # 只读接口（/health、/primary、/cluster 等）不鉴权；切换、重启等写接口要 Basic 认证（用户名口令来自环境变量）

etcd3:
  hosts: __NODE1_ADDR__:__ETCD_CLIENT_PORT__,__NODE2_ADDR__:__ETCD_CLIENT_PORT__,__NODE3_ADDR__:__ETCD_CLIENT_PORT__

bootstrap:
  # 以下 dcs 段只在集群首次初始化时写入 etcd，之后修改须用 patronictl edit-config
  dcs:
    # 切换时限（spec 第 11 节：主库失效 30 秒内切换完成）：主库失联后最长 ttl 秒 leader 键过期，
    # 再经至多一个 loop_wait 由同步从库提升，合计约 20～25 秒。Patroni 要求 loop_wait + 2 × retry_timeout ≤ ttl（5 + 10 ≤ 20）
    ttl: 20
    loop_wait: 5
    retry_timeout: 5
    # 落后超过 1 MiB 的从库不参与自动提升（同步模式下只有同步从库能被提升，这里是额外保护）
    maximum_lag_on_failover: 1048576
    # 同步复制：至少一个同步从库确认后事务才提交，切换不丢已提交的数据（指令、用户、组织等）。
    # 非严格模式：两个从库都不在时主库降为异步继续服务，宁可暂时没有冗余也不让整个平台不可写
    synchronous_mode: true
    synchronous_node_count: 1
    postgresql:
      # 旧主库恢复后自动重新加入（spec 第 11 节「恢复无需人工操作」）：
      # 先用 pg_rewind 回退到与新主库分叉前的位置；rewind 失败或时间线无法衔接时删除本机数据目录、从新主库重新克隆。
      # 被删除的只是这台旧主库自己的副本：同步复制下已提交的数据都在新主库上，未同步的那一小段本来就不算已提交
      use_pg_rewind: true
      remove_data_directory_on_rewind_failure: true
      remove_data_directory_on_diverged_timelines: true
      use_slots: true
      parameters:
        wal_level: replica
        hot_standby: "on"
        max_connections: 200
        max_wal_senders: 10
        max_replication_slots: 10
        wal_keep_size: 1GB
        password_encryption: scram-sha-256

  initdb:
    - encoding: UTF8
    - locale: C.UTF-8
    # 数据校验和：pg_rewind 的前提之一（另一种是 wal_log_hints）
    - data-checksums

  # 集群首次初始化后执行一次：建应用用户与库（口令取自环境变量，见 post-bootstrap.sh）
  post_bootstrap: sh /conduit/post-bootstrap.sh

postgresql:
  listen: __NODE_ADDR__,127.0.0.1:__PG_PORT__
  connect_address: __NODE_ADDR__:__PG_PORT__
  data_dir: /var/lib/postgresql/data/pgdata
  bin_dir: /usr/lib/postgresql/16/bin
  pgpass: /tmp/pgpass
  parameters:
    unix_socket_directories: /var/run/postgresql
  # 认证：一律 scram-sha-256。来源地址不收窄：应用容器在桥接网络中，同机访问时源地址是 Docker 网桥地址，
  # 跨机访问时被伪装为对端主机地址；网络边界由三台主机的防火墙负责（见 README）
  pg_hba:
    - local all all trust
    - host replication __REPLICATION_USER__ 0.0.0.0/0 scram-sha-256
    - host all all 0.0.0.0/0 scram-sha-256
  authentication:
    superuser:
      username: postgres
    replication:
      username: __REPLICATION_USER__
    # 不单独配置 rewind 用户：pg_rewind 沿用超级用户（口令来自 PATRONI_SUPERUSER_PASSWORD）。
    # 若写了 rewind 段而不给口令，pg_rewind 经 TCP + scram 连新主库必然失败，旧主库只能人工重建

# 只是单机工具链里的看门狗：容器内没有 /dev/watchdog，显式关闭以免每轮打印告警
watchdog:
  mode: "off"

tags:
  nofailover: false
  noloadbalance: false
  clonefrom: false
  nosync: false
