#Requires -Version 5.1
<#
.SYNOPSIS
  只停止 Echo 项目自身启动的服务进程，避免误杀 IDE、其他 Java/Node 程序。
.PARAMETER DryRun
  只列出将结束的进程，不实际执行停止。
#>
param(
    [switch]$DryRun
)

$ErrorActionPreference = 'SilentlyContinue'

$targetPids = New-Object 'System.Collections.Generic.HashSet[int]'
$allProcs = @(Get-CimInstance Win32_Process)

function Add-ByCmdLine {
    param([string]$Pattern, [string]$Label)
    foreach ($p in $allProcs) {
        if ($p.CommandLine -and ($p.CommandLine -match $Pattern)) {
            if ($targetPids.Add([int]$p.ProcessId)) {
                Write-Host ("  [匹配] {0} (PID={1}, {2})" -f $Label, $p.ProcessId, $p.Name)
            }
        }
    }
}

function Add-ByListenPort {
    param([int]$Port, [string]$Label)
    $conns = @(Get-NetTCPConnection -LocalPort $Port -State Listen)
    foreach ($c in $conns) {
        if ($targetPids.Add([int]$c.OwningProcess)) {
            $proc = $allProcs | Where-Object { $_.ProcessId -eq $c.OwningProcess } | Select-Object -First 1
            Write-Host ("  [端口:{0}] {1} (PID={2})" -f $Port, $proc.Name, $c.OwningProcess)
        }
    }
}

# 后端 Spring Boot（按启动参数端口或 jar 路径）
Add-ByCmdLine -Pattern 'server\.port=8081' -Label 'Echo 后端 Java'
Add-ByCmdLine -Pattern 'D:\\echo\\echo.*\.jar|echo-[0-9][^ ]*\.jar' -Label 'Echo 后端 jar'
Add-ByListenPort -Port 8081 -Label 'Echo 后端端口 8081'

# RocketMQ Java 进程（只匹配 NamesrvStartup / BrokerStartup，不再全杀 java.exe）
Add-ByCmdLine -Pattern 'NamesrvStartup' -Label 'RocketMQ NameServer'
Add-ByCmdLine -Pattern 'BrokerStartup' -Label 'RocketMQ Broker'

# 前端 Vite / npm（限定 Echo 前端目录或监听端口）
Add-ByCmdLine -Pattern 'D:\\echo\\admin\\node_modules' -Label 'Admin 前端 Node'
Add-ByCmdLine -Pattern 'D:\\echo\\user\\node_modules' -Label 'User 前端 Node'
Add-ByListenPort -Port 3001 -Label 'Admin 前端端口 3001'
Add-ByListenPort -Port 3002 -Label 'User 前端端口 3002'

# 中间件与监控：只匹配 D:\echo 或一键启动脚本配置的安装目录
foreach ($p in $allProcs) {
    $cmd = $p.CommandLine
    $exe = $p.ExecutablePath
    if (($cmd -and $cmd -like '*D:\echo\monitor*') -or ($exe -and $exe -like 'D:\echo\monitor*')) {
        if ($targetPids.Add([int]$p.ProcessId)) {
            Write-Host ("  [监控] {0} (PID={1})" -f $p.Name, $p.ProcessId)
        }
    }
    if ($exe -and $exe -like 'D:\study\Redis-7.0.13*') {
        if ($targetPids.Add([int]$p.ProcessId)) {
            Write-Host ("  [Redis] {0} (PID={1})" -f $p.Name, $p.ProcessId)
        }
    }
}

# 排除当前 PowerShell 自身，避免自杀
$targetPids.Remove([int]$PID) | Out-Null

if ($targetPids.Count -eq 0) {
    Write-Host '  未发现正在运行的 Echo 相关服务进程'
    return
}

Write-Host ("共匹配到 {0} 个 Echo 相关进程" -f $targetPids.Count)
if (-not $DryRun) {
    foreach ($procId in $targetPids) {
        & taskkill /f /t /pid $procId 2>$null | Out-Null
    }
}
