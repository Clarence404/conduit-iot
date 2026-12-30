#!/bin/sh
# 在程序目录里运行采集程序；有 runtime/ 时用自带的 Java，否则用系统的（需要 21 以上）
cd "$(dirname "$0")" || exit 1
JAVA=java
[ -x runtime/bin/java ] && JAVA=runtime/bin/java
exec "$JAVA" -Xmx256m -XX:+ExitOnOutOfMemoryError -jar conduit-collector.jar
