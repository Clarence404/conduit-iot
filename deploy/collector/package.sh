#!/usr/bin/env bash
# 打采集程序的安装包：target/conduit-collector-<短提交>.zip（Windows 与 Linux 通用）。
# 用法：deploy/collector/package.sh [JRE 目录]
#   给出 JRE 目录（对应现场系统的 Java 21 运行环境，解压后含 bin/）时放进包里的 runtime/，现场不用另装 Java。
# 需要：JDK 21 上的 mvn、python3（打 zip）。
set -euo pipefail
ROOT=$(git rev-parse --show-toplevel); cd "$ROOT"
SHA=$(git rev-parse --short HEAD); JRE=${1:-}
[ -z "$JRE" ] || [ -d "$JRE/bin" ] || { echo "$JRE 里没有 bin/，不是 JRE 目录" >&2; exit 1; }
mvn -B -q -DskipTests -pl conduit-collector -am package
PY=$(command -v python3 || command -v python)
"$PY" - "target/conduit-collector-$SHA.zip" "$JRE" <<'P'
import os, sys, zipfile
out, jre = sys.argv[1:3]
os.makedirs('target', exist_ok=True)
with zipfile.ZipFile(out + '.tmp', 'w', zipfile.ZIP_DEFLATED) as z:
    def add(path, name, executable=False):
        info = zipfile.ZipInfo.from_file(path, 'conduit-collector/' + name)
        info.create_system, info.external_attr = 3, (0o100755 if executable else 0o100644) << 16
        info.compress_type = zipfile.ZIP_DEFLATED
        with open(path, 'rb') as f:
            z.writestr(info, f.read())
    add('conduit-collector/target/conduit-collector-exec.jar', 'conduit-collector.jar')
    for f in ('collector.properties.example', 'start.sh', 'start.bat', 'conduit-collector.service', 'README.md'):
        add('deploy/collector/' + f, f, f == 'start.sh')
    for base, _, files in os.walk(jre) if jre else ():
        for f in files:
            path = os.path.join(base, f)
            rel = os.path.relpath(path, jre).replace(os.sep, '/')
            add(path, 'runtime/' + rel, rel.startswith('bin/') or rel.startswith('lib/') and '.' not in f)
os.replace(out + '.tmp', out)
print('已生成', out, round(os.path.getsize(out) / 1e6, 1), 'MB')
P
