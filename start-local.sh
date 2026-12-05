#!/usr/bin/env bash
# 一键启动 Get Jobs：前台运行，日志直接输出到控制台；Ctrl+C 停止。
set -euo pipefail

# 检查进程归属；不按 Java/Node 名称或端口号盲目结束其他应用。
is_project_process() {
    local pid="$1" project_root="$2" executable command_line process_dir
    executable=$(ps -ww -p "${pid}" -o comm= 2>/dev/null) || return 1
    case "${executable##*/}" in
        java|javaw|node|next-server*) ;;
        *) return 1 ;;
    esac
    command_line=$(ps -ww -p "${pid}" -o args= 2>/dev/null) || return 1
    process_dir=$(lsof -a -p "${pid}" -d cwd -Fn 2>/dev/null | sed -n 's/^n//p') || return 1
    if [[ "$command_line" != *"$project_root/"* && "$process_dir" != "$project_root" && "$process_dir" != "$project_root/front" ]]; then
        return 1
    fi
    case "$command_line" in
        *com.getjobs.GetJobsApplication*|*get_jobs*.jar*|*GradleWrapperMain*bootRun*|*next-server*|*next/dist/bin/next*|*start-dev.mjs*|*start-prod.mjs*|*scripts/start-dev.js*|*scripts/start-prod.js*|*scripts/dev.js*) return 0 ;;
        *) return 1 ;;
    esac
}

# 同时覆盖占用端口的旧实例及尚未绑定端口的启动残留。
stop_previous_instances() {
    local project_root="$1" candidates pid port attempt
    local old_pids=""
    if ! command -v lsof >/dev/null 2>&1; then
        echo "[错误] 未找到 lsof，无法识别历史进程，请先安装 lsof。" >&2
        return 1
    fi
    candidates=$({
        lsof -nP -iTCP:9527 -iTCP:6866 -sTCP:LISTEN -t 2>/dev/null || true
        ps -ww -axo pid=,command= | awk '/com\.getjobs\.GetJobsApplication|get_jobs.*\.jar|GradleWrapperMain.*bootRun|next-server|next\/dist\/bin\/next|start-(dev|prod)\.mjs|scripts\/(start-dev|start-prod|dev)\.js/ {print $1}'
    } | sort -nu)
    for pid in $candidates; do
        if is_project_process "${pid}" "$project_root"; then
            old_pids="$old_pids ${pid}"
        fi
    done

    # 先检查全部占用者，发现其他项目就保留现场，避免只停掉一半本项目服务。
    for port in 9527 6866; do
        for pid in $(lsof -nP -iTCP:"$port" -sTCP:LISTEN -t 2>/dev/null || true); do
            if ! is_project_process "${pid}" "$project_root"; then
                echo "[错误] 端口 $port 被非本项目进程占用（PID ${pid}），未自动结束。" >&2
                return 1
            fi
        done
    done
    if [[ -n "$old_pids" ]]; then
        for pid in $old_pids; do
            if is_project_process "${pid}" "$project_root"; then
                echo "正在停止历史进程（PID ${pid}）..."
                kill -TERM "${pid}" 2>/dev/null || true
            fi
        done
        for ((attempt = 0; attempt < 10; attempt++)); do
            local remaining=""
            for pid in $old_pids; do
                if kill -0 "${pid}" 2>/dev/null && is_project_process "${pid}" "$project_root"; then
                    remaining="$remaining ${pid}"
                fi
            done
            old_pids="$remaining"
            [[ -z "$old_pids" ]] && break
            sleep 1
        done
        for pid in $old_pids; do
            # 强制结束之前再次核对归属，防止 PID 已被其他进程复用。
            if is_project_process "${pid}" "$project_root"; then
                echo "历史进程未在 10 秒内退出，强制结束（PID ${pid}）..."
                kill -KILL "${pid}" 2>/dev/null || true
            fi
        done
        # SIGKILL 后给内核及端口释放留出时间。
        if [[ -n "$old_pids" ]]; then sleep 1; fi
    fi
    for port in 9527 6866; do
        if lsof -nP -iTCP:"$port" -sTCP:LISTEN -t >/dev/null 2>&1; then
            echo "[错误] 端口 $port 仍被占用，历史进程未能清理，停止启动。" >&2
            return 1
        fi
    done
}

main() {
cd "$(dirname "${BASH_SOURCE[0]}")"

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

# 3. 先停止本项目的历史实例，再检查端口。
stop_previous_instances "$(pwd -P)"

# 4. 前台启动：Gradle 与 Spring Boot 日志全部打印到控制台
chmod +x gradlew
echo "正在启动 Get Jobs ..."
echo "  管理界面: http://localhost:6866"
echo "  后端接口: http://localhost:9527"
echo "  按 Ctrl+C 停止"
exec ./gradlew bootRun --console=plain "$@"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
    main "$@"
fi
