#!/usr/bin/env bash
# 一键启动 Get Jobs：前台运行，日志直接输出到控制台；Ctrl+C 停止。
set -euo pipefail

cd "$(dirname "$0")"

# 1. 检查 Java 21+
if ! command -v java >/dev/null 2>&1; then
    echo "[错误] 未找到 java，请安装 JDK 21 并配置 JAVA_HOME。" >&2
    exit 1
fi
JAVA_MAJOR=$(java -version 2>&1 | head -n 1 | sed -E 's/.*version "([0-9]+).*/\1/')
if [[ -z "${JAVA_MAJOR}" || "${JAVA_MAJOR}" -lt 21 ]]; then
    echo "[错误] 当前 Java 版本为 ${JAVA_MAJOR:-未知}，需要 JDK 21 及以上。" >&2
    exit 1
fi

# 2. 检查数据库（项目不会自动建表，缺库无法启动）
if [[ ! -f db/getjobs.db ]]; then
    cat >&2 <<'EOF'
[错误] 缺少 db/getjobs.db，程序无法启动。
请到 https://github.com/loks666/get_jobs/releases/latest 下载 getjobs.db.template，
重命名为 getjobs.db 后放到 db/ 目录下。
EOF
    exit 1
fi

# 3. 检查端口是否已被旧实例占用
for port in 9527 6866; do
    if lsof -nP -iTCP:"${port}" -sTCP:LISTEN >/dev/null 2>&1; then
        pid=$(lsof -nP -iTCP:"${port}" -sTCP:LISTEN -t | head -n 1)
        echo "[错误] 端口 ${port} 已被占用（PID ${pid}），可能已有实例在运行。" >&2
        echo "        停止旧实例: kill ${pid}" >&2
        exit 1
    fi
done

# 4. 前台启动：Gradle 与 Spring Boot 日志全部打印到控制台
chmod +x gradlew
echo "正在启动 Get Jobs ..."
echo "  管理界面: http://localhost:6866"
echo "  后端接口: http://localhost:9527"
echo "  按 Ctrl+C 停止"
exec ./gradlew bootRun --console=plain "$@"
