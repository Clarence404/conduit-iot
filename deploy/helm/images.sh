#!/usr/bin/env bash
# Conduit 四个镜像的构建、导出与导入（有 Docker 的 Linux 上执行）。
#   bash images.sh build  <标签>            从 deploy/standalone/artifacts 的产物构建（先用 deploy/package.sh 得到产物）
#   bash images.sh save   <标签> <文件.tar>  连同用到的公共镜像一起导出，供没有外网的集群使用
#   bash images.sh push   <标签> <仓库前缀>  推到自己的镜像仓库，安装时加 --set image.registry=<仓库前缀>
#   bash images.sh import <文件.tar>         在 k3s 的每台机器上执行，导入到 k3s
set -euo pipefail
cd "$(dirname "$0")/../.."
APPS=(server transport simulator web)
PUBLIC=(postgres:16.8 redis:7.4.2 influxdb:3.12.0-core emqx/emqx:5.10.5 axllent/mailpit:v1.27.4
        prom/prometheus:v3.5.0 prom/alertmanager:v0.35.1 prom/node-exporter:v1.9.1 oliver006/redis_exporter:v1.74.0)
usage() { sed -n '3,6p' deploy/helm/images.sh; exit 2; }
case "${1:-}" in
  build)
    T=${2:?缺少标签}
    for m in server transport simulator; do
      jar=conduit-$m; [ $m = simulator ] && jar=conduit-simulator-exec
      docker build -t "conduit-$m:$T" -f deploy/standalone/docker/java.Dockerfile --build-arg BUILD_FROM=prebuilt --build-arg MODULE="conduit-$m" --build-arg JAR_NAME="$jar" .
    done
    docker build -t "conduit-web:$T" -f deploy/standalone/docker/web.Dockerfile --build-arg BUILD_FROM=prebuilt . ;;
  save) T=${2:?缺少标签}
    docker save "${PUBLIC[@]}" $(printf "conduit-%s:$T " "${APPS[@]}") -o "${3:?缺少文件名}" ;;
  push) for a in "${APPS[@]}"; do docker tag "conduit-$a:${2:?}" "${3:?缺少仓库前缀}/conduit-$a:$2"; docker push "$3/conduit-$a:$2"; done ;;
  import) ${K3S:-k3s} ctr images import "${2:?缺少文件名}" ;;
  *) usage ;;
esac
