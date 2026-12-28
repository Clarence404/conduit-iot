# 前端镜像（nginx 托管构建好的 Vue 应用，并把 /api/ 反向代理到 conduit-server），构建上下文为仓库根目录。
# 运行时环境变量：CONDUIT_API_UPSTREAM  /api/ 的上游地址（缺省 http://conduit-server:8080）
# 构建参数：
#   BUILD_FROM      产物来源：prebuilt（默认，复制 deploy/standalone/artifacts/ui/）或 source（在镜像内 npm ci + npm run build，需联网）
#   VITE_MQTT_PORT  「连接信息」中显示的 MQTT 端口（source 用；prebuilt 的端口在打包时已固定）
ARG BUILD_FROM=prebuilt

# 预编译产物：deploy/package.sh 把 conduit-ui/dist 的内容放到 deploy/standalone/artifacts/ui/
FROM scratch AS prebuilt
COPY deploy/standalone/artifacts/ui /out/html

# 从源码编译：先装依赖再复制源码，源码变化时复用依赖层
FROM node:22.14.0-alpine AS source
ARG VITE_MQTT_PORT=1883
# 目录结构与仓库一致（/src/conduit-ui、/src/docs）：接入中心在构建时导入 docs/guides/ 下的两份接入文档（中英文）与示意图
WORKDIR /src/conduit-ui
COPY conduit-ui/package.json conduit-ui/package-lock.json ./
RUN npm ci --no-audit --no-fund --loglevel=error
COPY docs/guides/zh/device-integration.md docs/guides/zh/open-api.md /src/docs/guides/zh/
COPY docs/guides/en/device-integration.md docs/guides/en/open-api.md /src/docs/guides/en/
COPY docs/images/reliable-uplink.svg /src/docs/images/
COPY conduit-ui/ ./
ENV VITE_MQTT_PORT=${VITE_MQTT_PORT}
RUN npm run build && mkdir -p /out && cp -r dist /out/html

FROM ${BUILD_FROM} AS app

FROM nginx:1.27.4-alpine
# 模板由 nginx 官方入口脚本在启动时渲染为 conf.d/default.conf；只替换 CONDUIT_ 开头的变量，保留 $host 等 nginx 变量
COPY conduit-ui/nginx.conf.template /etc/nginx/templates/default.conf.template
# API 上游：缺省为同网络的 conduit-server；分布式部署改为 HAProxy VIP，如 http://192.0.2.10:8091
ENV CONDUIT_API_UPSTREAM=http://conduit-server:8080
ENV NGINX_ENVSUBST_FILTER=^CONDUIT_
COPY --from=app /out/html /usr/share/nginx/html
