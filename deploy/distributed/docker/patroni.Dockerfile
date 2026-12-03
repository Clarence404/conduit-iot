# PostgreSQL 16 + Patroni（etcd3 作为 DCS）：分布式部署包中每台节点一份，由 Patroni 负责初始化、复制与自动切换。
# 构建上下文为本目录（deploy/distributed/docker），不需要仓库源码；构建时需要能访问 apt 源与 PyPI。
# 版本全部固定：PostgreSQL 小版本与 deploy/dev 一致（16.8），Patroni 4.1.5（2026-08）。
FROM postgres:16.8

ARG PATRONI_VERSION=4.1.5

# Patroni 装在独立的 venv 中（Debian bookworm 的系统 Python 受 PEP 668 保护，不往系统目录装包）；
# psycopg3 extra 带二进制驱动 psycopg[binary]，etcd3 extra 是 Patroni 自带的 etcd v3 客户端所需依赖
RUN apt-get update \
    && apt-get install -y --no-install-recommends python3 python3-venv \
    && python3 -m venv /opt/patroni \
    && /opt/patroni/bin/pip install --no-cache-dir "patroni[etcd3,psycopg3]==${PATRONI_VERSION}" \
    && ln -s /opt/patroni/bin/patroni /usr/local/bin/patroni \
    && ln -s /opt/patroni/bin/patronictl /usr/local/bin/patronictl \
    && apt-get purge -y --auto-remove python3-venv \
    && rm -rf /var/lib/apt/lists/*

# Patroni 与 PostgreSQL 都以 postgres 用户运行（initdb 拒绝 root）。数据卷 /var/lib/postgresql/data 在镜像中归 postgres 所有，
# 命名卷首次创建时沿用该属主；实际数据目录是其子目录 pgdata（由 initdb 以 0700 创建）
USER postgres
# 官方镜像的 docker-entrypoint.sh（initdb + 单机启动）不再使用，入口由 compose 指定：渲染 patroni.yml 后 exec patroni
ENTRYPOINT []
CMD ["patroni", "--help"]
