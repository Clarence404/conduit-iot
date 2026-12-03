# keepalived（VRRP 虚拟 IP）：官方没有 Docker 镜像，这里在固定版本的 Alpine 上安装发行版自带的包，不引入第三方镜像。
# 构建上下文为本目录（deploy/distributed/docker）；构建时需要能访问 Alpine 软件源。
# 版本：alpine 3.24.3，keepalived 2.3.4（~ 表示只接受 2.3.4 的修订号变化，源里升到别的版本时构建失败而不是静默换版本）。
FROM alpine:3.24.3

RUN apk add --no-cache "keepalived~2.3.4"

# 以 root 运行：VRRP 需要原始套接字与修改网卡地址（compose 中授予 NET_ADMIN / NET_BROADCAST / NET_RAW，网络为 host）。
# 入口由 compose 指定：渲染 keepalived.conf 后 exec keepalived 前台运行
ENTRYPOINT []
CMD ["keepalived", "--version"]
