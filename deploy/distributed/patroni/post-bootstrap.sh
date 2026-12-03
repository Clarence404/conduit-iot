#!/bin/sh
# Patroni post_bootstrap 钩子：集群首次初始化（只在完成 initdb 的那台主库上、只执行一次）后建应用用户与库。
# 参数 $1：Patroni 传入的超级用户连接串（口令经 PGPASSFILE 提供）。
# 环境变量：POSTGRES_USER / POSTGRES_DB / POSTGRES_PASSWORD（与 .env 同名，server 用同一组值连接）。
# 用户名、库名、口令都以 psql 变量传入并由 psql 负责引用（:"名称" 为标识符、:'名称' 为字符串），口令里有引号也不会破坏 SQL。
set -eu

: "${POSTGRES_USER:?POSTGRES_USER is required}"
: "${POSTGRES_DB:?POSTGRES_DB is required}"
: "${POSTGRES_PASSWORD:?POSTGRES_PASSWORD is required}"

psql "$1" -v ON_ERROR_STOP=1 -q \
  -v app_user="$POSTGRES_USER" -v app_db="$POSTGRES_DB" -v app_password="$POSTGRES_PASSWORD" <<'SQL'
CREATE ROLE :"app_user" LOGIN PASSWORD :'app_password';
CREATE DATABASE :"app_db" OWNER :"app_user";
SQL
echo "post_bootstrap: 已创建应用用户与库"
