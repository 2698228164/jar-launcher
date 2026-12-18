#!/bin/bash
cd "$(dirname "$0")" || exit 1
JAVA="java"
if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  JAVA="$JAVA_HOME/bin/java"
fi
if ! "$JAVA" -version >/dev/null 2>&1; then
  echo "未找到 Java，请先安装 JDK 17 或更高版本，或设置 JAVA_HOME。"
  read -r -p "按回车关闭..."
  exit 1
fi
exec "$JAVA" JarLauncher.java
