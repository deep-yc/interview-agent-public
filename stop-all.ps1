<#
  stop-all.ps1 — 停止 InterviewAgent（后端 + 前端 + 可选容器）

  仓库目录约定：本脚本位于仓库根目录，后端在 interview-agent-java/、前端在 interview-agent-web/。

  用法：
      powershell -ExecutionPolicy Bypass -File .\stop-all.ps1
  可选参数：
      -KeepDocker   只停后端/前端，保留 MySQL/Milvus 等容器继续运行

  说明：
      - 优先用 logs\pids.json 里记录的 PID，并连带杀掉 Maven/Node 子进程（taskkill /T）
      - 找不到记录时，退化为按端口（9090 / 5173）反查进程
      - 默认 docker-compose stop（数据卷保留，下次启动更快）
#>
[CmdletBinding()]
param(
    [switch]$KeepDocker
)

$ErrorActionPreference = 'Continue'
$Root        = $PSScriptRoot
$LogDir      = Join-Path $Root 'logs'
$ComposeFile = Join-Path $Root 'docker-compose.yml'
$ComposeExe  = 'C:\Program Files\Docker\Docker\resources\bin\docker-compose.exe'

function Step($m) { Write-Host "`n==> $m" -ForegroundColor Cyan }
function Ok($m)   { Write-Host "    [OK] $m" -ForegroundColor Green }
function Warn($m) { Write-Host "    [!] $m" -ForegroundColor Yellow }

function Get-PidOnPort([int]$port) {
    $conn = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($conn) { return $conn.OwningProcess }
    return $null
}

function Stop-Tree([int]$procId, [string]$label) {
    if (-not $procId) { return }
    $exists = Get-Process -Id $procId -ErrorAction SilentlyContinue
    if (-not $exists) { Warn "$label（PID $procId）已不存在"; return }
    & taskkill.exe /PID $procId /T /F *> $null
    Ok "$label 已停止（PID $procId）"
}

# ---------- 后端 / 前端 ----------
Step '停止后端与前端'
$pidsFile = Join-Path $LogDir 'pids.json'
if (Test-Path $pidsFile) {
    $pids = Get-Content $pidsFile -Raw | ConvertFrom-Json
    Stop-Tree $pids.backend  '后端'
    Stop-Tree $pids.frontend '前端'
}

# 兜底：按端口清理（覆盖"脚本外手动启动"或 PID 文件丢失的情况）
foreach ($item in @(@{ port = 9090; label = '后端(9090)' }, @{ port = 5173; label = '前端(5173)' })) {
    $p = Get-PidOnPort $item.port
    if ($p) { Stop-Tree $p $item.label } else { Ok "$($item.label) 未监听" }
}

# ---------- 容器 ----------
if (-not $KeepDocker) {
    Step '停止基础设施容器（数据卷保留）'
    if (Test-Path $ComposeExe) {
        Push-Location $Root
        try {
            # 与 start-all.ps1 一致：不要显式 -f，否则 override 不参与合并
            & $ComposeExe stop 2>&1 | Out-Null
            if ($LASTEXITCODE -eq 0) { Ok '容器已停止（docker-compose start 可再次拉起）' }
            else { Warn "停止容器返回非 0（$LASTEXITCODE）" }
        } catch { Warn "停止容器失败：$($_.Exception.Message)" }
        finally { Pop-Location }
    } else {
        Warn "找不到 docker-compose：$ComposeExe"
    }
} else {
    Warn '已指定 -KeepDocker，容器保持运行'
}

Remove-Item $pidsFile -Force -ErrorAction SilentlyContinue
Write-Host "`n完成。" -ForegroundColor Cyan
