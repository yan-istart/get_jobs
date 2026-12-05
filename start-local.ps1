# 启动本地应用前，优先结束本项目历史实例。
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

# 只识别此工作区的应用、bootRun 启动器和前端服务，不结束其他项目。
function Test-ProjectProcess($ProcessInfo) {
    if (-not $ProcessInfo -or $ProcessInfo.Name -notmatch '^(java|javaw|node)(\.exe)?$') { return $false }
    $commandLine = ([string]$ProcessInfo.CommandLine).Replace('\', '/')
    $projectRoot = $PSScriptRoot.Replace('\', '/').TrimEnd('/') + '/'
    if ($commandLine.IndexOf($projectRoot, [StringComparison]::OrdinalIgnoreCase) -lt 0) { return $false }
    return $commandLine -match 'com\.getjobs\.GetJobsApplication|get_jobs[^ ]*\.jar|GradleWrapperMain.*bootRun|next-server|next/dist/bin/next|start-dev\.mjs|start-prod\.mjs|scripts/(start-dev|start-prod|dev)\.js'
}

function Stop-PreviousInstances {
    $ports = @(9527, 6866)
    $processes = @(Get-CimInstance Win32_Process)
    $listeners = @(Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
        Where-Object { $_.LocalPort -in $ports })
    # 全部检查通过之后再结束旧实例，非本项目占用者保留现场。
    foreach ($listener in $listeners) {
        $processInfo = $processes | Where-Object { $_.ProcessId -eq $listener.OwningProcess } | Select-Object -First 1
        if (-not (Test-ProjectProcess $processInfo)) {
            throw "Port $($listener.LocalPort) is occupied by another application (PID $($listener.OwningProcess)); it was not stopped."
        }
    }
    $oldProcesses = @($processes | Where-Object { Test-ProjectProcess $_ })
    foreach ($oldProcess in $oldProcesses) {
        # 再查一次创建时间和命令行，防止 PID 已被其他进程复用。
        $current = Get-CimInstance Win32_Process -Filter "ProcessId = $($oldProcess.ProcessId)" -ErrorAction SilentlyContinue
        if ($current -and $current.CreationDate -eq $oldProcess.CreationDate -and (Test-ProjectProcess $current)) {
            Write-Host "Stopping previous Get Jobs process (PID $($oldProcess.ProcessId))..."
            Stop-Process -Id $oldProcess.ProcessId -Force -ErrorAction SilentlyContinue
        }
    }
    if ($oldProcesses.Count -gt 0) { Start-Sleep -Seconds 1 }
    $remaining = @(Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
        Where-Object { $_.LocalPort -in $ports })
    if ($remaining.Count -gt 0) { throw 'The application ports are still occupied; startup was cancelled.' }
}

if (-not $env:JAVA_HOME -or -not (Test-Path "$env:JAVA_HOME/bin/java.exe")) {
    $jdk = Get-ChildItem "$env:USERPROFILE/.gradle/jdks" -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path "$($_.FullName)/bin/java.exe" } | Select-Object -First 1
    if (-not $jdk) { throw 'Please install JDK 21 and configure JAVA_HOME.' }
    $env:JAVA_HOME = $jdk.FullName
}
$env:Path = "$env:JAVA_HOME/bin;$env:Path"
$env:SERVER_ADDRESS = '127.0.0.1'
if ($env:JAVA_TOOL_OPTIONS -notmatch 'jdk.net.unixdomain.tmpdir') {
    $env:JAVA_TOOL_OPTIONS = "$env:JAVA_TOOL_OPTIONS -Djdk.net.unixdomain.tmpdir=$env:SystemRoot\Temp".Trim()
}
if (-not (Test-Path 'db/getjobs.db')) {
    throw 'Missing db/getjobs.db. Download getjobs.db.template from Releases and rename it; see README.'
}
Stop-PreviousInstances
& ./gradlew.bat bootRun @args
exit $LASTEXITCODE
