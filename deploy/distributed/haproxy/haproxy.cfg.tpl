# HAProxy 配置模板（只读挂载，容器启动时由 compose 中 haproxy 服务的入口用 sed 渲染到 /tmp/haproxy.cfg）。
# 三台节点各运行一份，配置相同；虚拟 IP（keepalived）所在那台的 HAProxy 实际承接流量。
# 前端绑定 0.0.0.0：VIP 漂到哪台，哪台的 HAProxy 就能直接收到，不需要 ip_nonlocal_bind。
# 占位符只有地址与端口，不含任何口令。

global
    log stdout format raw local0 info
    # 设备长连接：每条经 HAProxy 的 MQTT 连接占两个文件描述符（容器 ulimit nofile 1048576）
    maxconn __HAPROXY_MAXCONN__

defaults
    log global
    option dontlognull
    timeout connect 5s
    # 后端节点失效时把请求改投其他节点（连接失败时重试 3 次，最后一次换节点）
    retries 3
    option redispatch

# ───────────── 状态页（只绑本机回环，供 check.py 读后端状态：http://127.0.0.1:<端口>/stats;csv）─────────────
frontend stats
    mode http
    bind 127.0.0.1:__HAPROXY_STATS_PORT__
    timeout client 10s
    stats enable
    stats uri /stats
    stats refresh 5s

# ───────────── 设备 MQTT（TCP）→ 三个 EMQX 的设备监听器 tcp:default ─────────────
frontend mqtt
    mode tcp
    bind __MQTT_PLAIN_BIND__:__DIST_MQTT_PORT__
    option tcplog
    option clitcpka
    # MQTT 连接长期空闲是常态：空闲上限须大于设备 keepalive 的 1.5 倍（设备 keepalive 须小于 10 分钟）
    timeout client 15m
    default_backend emqx

backend emqx
    mode tcp
    # 最少连接：失效节点的设备重连时均匀落到其余节点
    balance leastconn
    option srvtcpka
    timeout server 15m
    # TCP 健康检查，每 2 秒一次，连续 2 次失败摘除、2 次成功恢复
    default-server inter 2s fall 2 rise 2
    server emqx1 __NODE1_ADDR__:__EMQX_NODE_MQTT_PORT__ check
    server emqx2 __NODE2_ADDR__:__EMQX_NODE_MQTT_PORT__ check
    server emqx3 __NODE3_ADDR__:__EMQX_NODE_MQTT_PORT__ check

# ───────────── REST API 与 EMQX 鉴权回调（HTTP）→ 三个 conduit-server ─────────────
frontend api
    mode http
    bind 0.0.0.0:__DIST_API_PORT__
    option httplog
    option forwardfor
    # EMQX 的鉴权回调走少量 HTTP 长连接、空闲时不主动断开。HAProxy 先关闭空闲连接的瞬间 EMQX 若恰好复用它，
    # 请求发不出去、设备被判未授权（与 server 侧 Tomcat keep-alive 30m 的原因相同，2026-10-30 实测）。
    # 故客户端侧空闲上限与 Tomcat 一致取 30 分钟，连接只由 EMQX 一侧决定何时断开
    timeout client 30m
    timeout http-keep-alive 30m
    timeout http-request 30s
    # 设备用 HTTP 上报（V1.1-A）：由三个 transport 接收，不经 server
    use_backend ingest if { path_beg /api/v1/device-data }
    default_backend api

backend ingest
    mode http
    balance leastconn
    timeout server 20s
    # 只看端口：EMQX 故障时 transport 的健康检查是 DOWN，但 HTTP 上报不受影响
    default-server inter 2s fall 2 rise 2
    # 连不上或回 503 时换一台重试一次；重复提交按设备与时间覆盖，没有影响
    retry-on conn-failure empty-response 503
    retries 1
    option redispatch 1
    server ingest1 __NODE1_ADDR__:__TRANSPORT_NODE_PORT__ check
    server ingest2 __NODE2_ADDR__:__TRANSPORT_NODE_PORT__ check
    server ingest3 __NODE3_ADDR__:__TRANSPORT_NODE_PORT__ check

backend api
    mode http
    balance roundrobin
    timeout server 60s
    # CSV 导出（V0.6-B）：server 同步流式写出，计数与首批查询可能超过 60 秒；只对三个导出路径放宽到 300 秒，
    # 与 web 镜像 nginx 导出路径的 proxy_read_timeout 一致。浏览器经 backend web → nginx → 本 backend，两跳都要放宽
    http-request set-timeout server 300s if { path_reg ^/api/v1/(device-exports|alarms/export|telemetry/history/export|config-import|config-import/preview)$ }
    # 只查应用自身存活的 liveness 组（不含 Redis 与数据库）：Redis / PostgreSQL 切换的几秒内
    # 三个 server 的完整健康检查会同时变 DOWN，若据此摘除，鉴权回调会全部失败、正在重连的设备被拒
    option httpchk GET /actuator/health/liveness
    http-check expect status 200
    default-server inter 2s fall 2 rise 2
    server api1 __NODE1_ADDR__:__SERVER_NODE_PORT__ check
    server api2 __NODE2_ADDR__:__SERVER_NODE_PORT__ check
    server api3 __NODE3_ADDR__:__SERVER_NODE_PORT__ check

# ───────────── Web 控制台（HTTP）→ 三个 conduit-web ─────────────
frontend web
    mode http
    bind 0.0.0.0:__DIST_WEB_PORT__
    option httplog
    option forwardfor
    timeout client 60s
    timeout http-keep-alive 10s
    timeout http-request 30s
    # CSV 导出（V0.6-B）：浏览器侧空闲上限对三个导出路径放宽到 300 秒，与 backend web / backend api 的服务端超时一致
    http-request set-timeout client 300s if { path_reg ^/api/v1/(device-exports|alarms/export|telemetry/history/export|config-import|config-import/preview)$ }
    default_backend web

backend web
    mode http
    balance roundrobin
    timeout server 60s
    # CSV 导出（V0.6-B）：nginx 等 server 首字节最长 300 秒，这一跳同样放宽（见 backend api）
    http-request set-timeout server 300s if { path_reg ^/api/v1/(device-exports|alarms/export|telemetry/history/export|config-import|config-import/preview)$ }
    option httpchk
    # 打开加密后 web 会把明文请求跳转走，检查时声明已解密，免得被当成失效
    http-check send meth GET uri / hdr X-Forwarded-Proto https
    http-check expect status 200
    default-server inter 2s fall 2 rise 2
    server web1 __NODE1_ADDR__:__WEB_NODE_PORT__ check
    server web2 __NODE2_ADDR__:__WEB_NODE_PORT__ check
    server web3 __NODE3_ADDR__:__WEB_NODE_PORT__ check
