# Prometheus 抓取配置模板（分布式部署包，只在节点 1 运行；只读挂载，启动时由 compose 中 prometheus 服务的入口渲染到容器内 /tmp）。
# 与 deploy/dev/prometheus/prometheus.yml.tpl 的区别：server、transport、EMQX、Redis 各抓三个节点（经节点地址与发布的端口），
# 而不是同一 compose 网络内的单个容器。占位符 __CONDUIT_EMQX_API_KEY__ / __CONDUIT_EMQX_API_SECRET__ / __CONDUIT_INTERNAL_TOKEN__
# 渲染为 .env 中的只读 API key 与内部令牌，渲染结果只存在于容器内 /tmp。
global:
  scrape_interval: 15s
  scrape_timeout: 10s

# 告警：节点 1、2 各运行一套 Prometheus 与 Alertmanager，每套都发给两个 Alertmanager，由它们互相去重
rule_files: ["/conduit/rules/*.yml"]
alerting:
  alertmanagers:
    - static_configs:
        - targets: ["__NODE1_ADDR__:__ALERTMANAGER_PORT__", "__NODE2_ADDR__:__ALERTMANAGER_PORT__"]

scrape_configs:
  # conduit-server：抓专用端点 /internal/metrics（校验与 EMQX 鉴权回调相同的内部令牌）
  - job_name: conduit-server
    metrics_path: /internal/metrics
    http_headers:
      X-Conduit-Internal-Token:
        values: ["__CONDUIT_INTERNAL_TOKEN__"]
    static_configs:
      - targets: ["__NODE1_ADDR__:__SERVER_NODE_PORT__"]
        labels: { instance: conduit-server-1 }
      - targets: ["__NODE2_ADDR__:__SERVER_NODE_PORT__"]
        labels: { instance: conduit-server-2 }
      - targets: ["__NODE3_ADDR__:__SERVER_NODE_PORT__"]
        labels: { instance: conduit-server-3 }

  # transport 的 /actuator 端点匿名（与独立部署一致），各节点发布在 TRANSPORT_NODE_PORT
  - job_name: conduit-transport
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ["__NODE1_ADDR__:__TRANSPORT_NODE_PORT__"]
        labels: { instance: conduit-transport-1 }
      - targets: ["__NODE2_ADDR__:__TRANSPORT_NODE_PORT__"]
        labels: { instance: conduit-transport-2 }
      - targets: ["__NODE3_ADDR__:__TRANSPORT_NODE_PORT__"]
        labels: { instance: conduit-transport-3 }

  # EMQX 三个节点各自的统计（集群内各节点数据不同，逐个抓取）
  - job_name: emqx
    metrics_path: /api/v5/prometheus/stats
    basic_auth:
      username: "__CONDUIT_EMQX_API_KEY__"
      password: "__CONDUIT_EMQX_API_SECRET__"
    static_configs:
      - targets: ["__NODE1_ADDR__:__EMQX_NODE_DASHBOARD_PORT__", "__NODE2_ADDR__:__EMQX_NODE_DASHBOARD_PORT__", "__NODE3_ADDR__:__EMQX_NODE_DASHBOARD_PORT__"]

  # 只观测节点 1 的宿主机资源（node-exporter 只在节点 1 运行）
  - job_name: node
    static_configs:
      - targets: ["__NODE1_ADDR__:__NODE_EXPORTER_PORT__"]
        labels: { instance: node1 }

  # 与上面分开：看板的整机面板只看节点 1
  - job_name: node-extra
    static_configs:
      - targets: ["__NODE2_ADDR__:__NODE_EXPORTER_PORT__"]
        labels: { instance: node2 }
      - targets: ["__NODE3_ADDR__:__NODE_EXPORTER_PORT__"]
        labels: { instance: node3 }

  # 数据库：Patroni 自带的指标
  - job_name: postgres
    static_configs:
      - targets: ["__NODE1_ADDR__:__PATRONI_PORT__", "__NODE2_ADDR__:__PATRONI_PORT__", "__NODE3_ADDR__:__PATRONI_PORT__"]

  # Redis：一个 redis_exporter 以多目标方式抓三台（/scrape?target=...），主库切换后仍能看到新主库上的流积压
  - job_name: redis
    metrics_path: /scrape
    static_configs:
      - targets: ["redis://__NODE1_ADDR__:__REDIS_PORT__", "redis://__NODE2_ADDR__:__REDIS_PORT__", "redis://__NODE3_ADDR__:__REDIS_PORT__"]
    relabel_configs:
      - source_labels: [__address__]
        target_label: __param_target
      - source_labels: [__param_target]
        target_label: instance
      - target_label: __address__
        replacement: redis-exporter:9121

  # InfluxDB 只在节点 1，与 Prometheus 同一 compose 网络
  - job_name: influxdb
    static_configs:
      - targets: ["__NODE1_ADDR__:__INFLUX_PORT__"]
