#!/usr/bin/env bash
# web 镜像 nginx 模板渲染检查：用 nginx 官方镜像的 envsubst 入口脚本渲染 conduit-ui/nginx/ 下的模板，
# 分别验证「缺省上游」（取自 web.Dockerfile 的 ENV，应与原固定配置一致）与「自定义上游」，并对结果执行 nginx -t。
# 用法：deploy/distributed/tests/render-web.sh（使用当前 docker 指向的守护进程，不接受主机参数）
# 说明：上游用变量 + resolver 运行时解析，nginx -t 不解析主机名，所以无需网络或 --add-host。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
TEMPLATE="conduit-ui/nginx/locations.inc.template"
DOCKERFILE="deploy/standalone/docker/web.Dockerfile"
IMAGE="nginx:1.27.4-alpine"
CUSTOM="http://192.0.2.10:18091"

[ -f "$ROOT/$TEMPLATE" ] || { echo "FAIL: 缺少模板 $TEMPLATE" >&2; exit 1; }

# 缺省上游与过滤规则：以 Dockerfile 中的 ENV 为准
DEFAULT="$(sed -n 's/^ENV CONDUIT_API_UPSTREAM=//p' "$ROOT/$DOCKERFILE")"
INGEST="$(sed -n 's/^ENV CONDUIT_INGEST_UPSTREAM=//p' "$ROOT/$DOCKERFILE")"
FILTER="$(sed -n 's/^ENV NGINX_ENVSUBST_FILTER=//p' "$ROOT/$DOCKERFILE")"
[ -n "$DEFAULT" ] || { echo "FAIL: $DOCKERFILE 未设置 ENV CONDUIT_API_UPSTREAM" >&2; exit 1; }
[ -n "$INGEST" ] || { echo "FAIL: $DOCKERFILE 未设置 ENV CONDUIT_INGEST_UPSTREAM" >&2; exit 1; }
[ -n "$FILTER" ] || { echo "FAIL: $DOCKERFILE 未设置 ENV NGINX_ENVSUBST_FILTER" >&2; exit 1; }

# 渲染并 nginx -t，输出渲染后的配置
render() {
  docker run --rm -v "$ROOT:/repo:ro" -e CONDUIT_API_UPSTREAM="$1" -e CONDUIT_INGEST_UPSTREAM="$INGEST" -e NGINX_ENVSUBST_FILTER="$FILTER" \
    --entrypoint sh "$IMAGE" -c '
      mkdir -p /etc/nginx/templates
      cp /repo/conduit-ui/nginx/*.template /etc/nginx/templates/
      . /repo/conduit-ui/nginx/15-conduit-tls.envsh
      /docker-entrypoint.d/20-envsubst-on-templates.sh >/dev/null
      nginx -t >&2
      cat /etc/nginx/conf.d/locations.inc'
}

fail=0
check() { # 名称 渲染结果 固定串
  if grep -qF -- "$3" <<<"$2"; then echo "ok   $1: $3"; else echo "FAIL $1: 缺少 $3" >&2; fail=1; fi
}

for case in default custom; do
  if [ "$case" = default ]; then up="$DEFAULT"; else up="$CUSTOM"; fi
  out="$(render "$up")"
  check "$case" "$out" "set \$upstream $up;"
  check "$case" "$out" 'location /api/v1/device-data {'
  check "$case" "$out" "set \$upstream $INGEST;"
  check "$case" "$out" 'proxy_set_header Host $host;'
  check "$case" "$out" 'proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;'
  check "$case" "$out" 'resolver 127.0.0.11'
  check "$case" "$out" 'proxy_pass $upstream;'
done
# 缺省必须与原配置一致
[ "$DEFAULT" = "http://conduit-server:8080" ] || { echo "FAIL: 缺省上游不是 http://conduit-server:8080" >&2; fail=1; }

[ "$fail" = 0 ] && echo "PASS" || { echo "FAILED" >&2; exit 1; }
