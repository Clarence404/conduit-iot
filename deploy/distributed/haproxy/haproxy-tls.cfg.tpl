# 加密入口，打开加密时与 haproxy.cfg 一起加载（见 ../docker-compose.tls.yml）。证书在容器启动时合并成 /tmp/site.pem
frontend mqtt_tls
    mode tcp
    bind 0.0.0.0:__DIST_MQTT_TLS_PORT__ ssl crt /tmp/site.pem ssl-min-ver TLSv1.2
    option tcplog
    option clitcpka
    timeout client 15m
    default_backend emqx

frontend web_tls
    mode http
    bind 0.0.0.0:__DIST_WEB_TLS_PORT__ ssl crt /tmp/site.pem ssl-min-ver TLSv1.2
    option httplog
    option forwardfor
    http-request set-header X-Forwarded-Proto https
    timeout client 60s
    timeout http-keep-alive 10s
    timeout http-request 30s
    # 与 haproxy.cfg 的 frontend web 相同：导出与配置导入放宽到 300 秒
    http-request set-timeout client 300s if { path_reg ^/api/v1/(device-exports|alarms/export|telemetry/history/export|config-import|config-import/preview)$ }
    default_backend web
