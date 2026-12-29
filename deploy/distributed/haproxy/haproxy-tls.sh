#!/bin/sh
# 打开加密时 HAProxy 的入口：把证书与私钥合并成 HAProxy 要的一个文件，再渲染两份配置并启动。换证书后重启本容器。
set -eu
umask 077
{ cat /certs/tls.crt; echo; cat /certs/tls.key; } > /tmp/site.pem
exec sh /conduit/render.sh /conduit/haproxy.cfg.tpl /tmp/haproxy.cfg /conduit/haproxy-tls.cfg.tpl /tmp/haproxy-tls.cfg -- \
  haproxy -W -db -f /tmp/haproxy.cfg -f /tmp/haproxy-tls.cfg
