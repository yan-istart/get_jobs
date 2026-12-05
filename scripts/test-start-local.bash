#!/usr/bin/env bash
# 使用受控进程表验证启动清理，所有信号均由替身接收，不结束真实进程。
set -euo pipefail
source "$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/start-local.sh"

reset_fixture() {
    project_root='/tmp/get jobs'
    alive=([101]=0 [102]=0 [201]=0 [301]=0)
    executables=([101]='/usr/bin/java' [102]='/usr/bin/node' [201]='/usr/bin/java' [301]='/usr/bin/java')
    commands=([101]="java -cp $project_root/build/classes com.getjobs.GetJobsApplication" [102]='next-server (v16)' [201]='java -cp /tmp/other/build com.getjobs.GetJobsApplication' [301]='java org.gradle.wrapper.GradleWrapperMain bootRun')
    directories=([101]="$project_root" [102]="$project_root/front" [201]='/tmp/other' [301]="$project_root")
    backend_pids=''
    frontend_pids=''
    stubborn=0
    reused=0
    signals=''
    waits=0
}

# ps/lsof/kill/sleep 是本测试的外部边界替身。
ps() {
    if [[ "$1" == '-ww' ]]; then shift; fi
    local process_id
    if [[ "$1" == '-axo' ]]; then
        for process_id in 101 102 201 301; do
            [[ ${alive[$process_id]} -eq 1 ]] && echo "$process_id ${commands[$process_id]}"
        done
        return 0
    fi
    process_id="$2"
    [[ ${alive[$process_id]} -eq 1 ]] || return 1
    if [[ "$4" == 'comm=' ]]; then echo "${executables[$process_id]}"; else echo "${commands[$process_id]}"; fi
}
lsof() {
    local process_id selected='' found=0
    if [[ "$1" == '-a' ]]; then
        process_id="$3"
        [[ ${alive[$process_id]} -eq 1 ]] || return 1
        echo "n${directories[$process_id]}"
        return 0
    fi
    [[ "$*" == *'-iTCP:9527'* ]] && selected="$selected $backend_pids"
    [[ "$*" == *'-iTCP:6866'* ]] && selected="$selected $frontend_pids"
    for process_id in $selected; do
        if [[ ${alive[$process_id]} -eq 1 ]]; then echo "$process_id"; found=1; fi
    done
    [[ $found -eq 1 ]]
}
kill() {
    local signal="$1" process_id="$2"
    [[ ${alive[$process_id]} -eq 1 ]] || return 1
    [[ "$signal" == '-0' ]] && return 0
    signals="$signals$signal:$process_id "
    if [[ "$signal" == '-TERM' && $reused -eq 1 ]]; then
        directories[$process_id]='/tmp/other'
        commands[$process_id]='java -cp /tmp/other/build com.getjobs.GetJobsApplication'
    elif [[ "$signal" == '-KILL' || $stubborn -eq 0 ]]; then
        alive[$process_id]=0
    fi
}
sleep() { waits=$((waits + 1)); }

no_history() {
    stop_previous_instances "$project_root"
    [[ -z "$signals" && $waits -eq 0 ]]
}
same_process_on_both_ports() {
    alive[101]=1; backend_pids=101; frontend_pids=101
    stop_previous_instances "$project_root"
    [[ "$signals" == '-TERM:101 ' && $waits -eq 0 && ${alive[101]} -eq 0 ]]
}
force_after_grace_period() {
    alive[101]=1; backend_pids=101; stubborn=1
    stop_previous_instances "$project_root"
    [[ "$signals" == '-TERM:101 -KILL:101 ' && $waits -eq 11 && ${alive[101]} -eq 0 ]]
}
other_project_is_preserved() {
    alive[101]=1; alive[201]=1; backend_pids=101; frontend_pids=201
    if stop_previous_instances "$project_root"; then return 1; fi
    [[ -z "$signals" && ${alive[101]} -eq 1 && ${alive[201]} -eq 1 ]]
}
orphaned_boot_run_is_stopped() {
    alive[301]=1
    stop_previous_instances "$project_root"
    [[ "$signals" == '-TERM:301 ' && ${alive[301]} -eq 0 ]]
}
independent_frontend_is_stopped() {
    alive[101]=1; alive[102]=1; backend_pids=101; frontend_pids=102
    stop_previous_instances "$project_root"
    [[ "$signals" == '-TERM:101 -TERM:102 ' && ${alive[101]} -eq 0 && ${alive[102]} -eq 0 ]]
}
reused_pid_is_not_force_killed() {
    alive[101]=1; backend_pids=101; reused=1
    if stop_previous_instances "$project_root"; then return 1; fi
    [[ "$signals" == '-TERM:101 ' && ${alive[101]} -eq 1 ]]
}

for scenario in no_history same_process_on_both_ports force_after_grace_period other_project_is_preserved orphaned_boot_run_is_stopped independent_frontend_is_stopped reused_pid_is_not_force_killed; do
    (reset_fixture; "$scenario")
    echo "PASS: $scenario"
done
