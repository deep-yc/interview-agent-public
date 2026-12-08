<#
  start-all.ps1 — 一键启动 InterviewAgent（基础设施 + 后端 + 前端）

  仓库目录约定（本脚本位于仓库根目录）：
      <repo>/                          ← 本脚本、docker-compose.yml、.env、Makefile
      <repo>/interview-agent-java/     ← Spring Boot 后端（pom.xml）
      <repo>/interview-agent-web/      ← React + Vite 前端（package.json）
      <repo>/logs/                     ← 运行时日志与 pids.json
      <repo>/docs/                     ← 设计文档、评估方案、面试问答、启动手册

  用法（在仓库根目录）：
      powershell -ExecutionPolicy Bypass -File .\start-all.ps1
  可选参数：
      -SkipDocker        跳过 Docker 与容器（只起后端/前端）
      -SkipFrontend      只起后端（没有前端源码或不需要 UI 时）
      -JdkHome <路径>    手动指定 JDK 21 主目录
      -TimeoutSec <秒>   等后端健康的超时，默认 240

  脚本做的事：
      1. 定位 JDK 21（参数 > JAVA_HOME > 常见安装路径，并校验版本）
      2. 确保 Docker Desktop 在运行（没运行就拉起并等待）
      3. docker-compose up -d，等 3306/6379/9000/19530 端口就绪
      4. 把仓库根目录 .env 注入进程环境，再启动后端并等 /health 返回 ok
      5. 启动前端（日志写 logs\frontend.log），等 5173 可访问
      6. 把 PID 记录到 logs\pids.json，供 stop-all.ps1 使用
#>
[CmdletBinding()]
param(
    [switch]$SkipDocker,
    [switch]$SkipFrontend,
    [string]$JdkHome,
    [int]$TimeoutSec = 240
)

$ErrorActionPreference = 'Continue'
$Root       = $PSScriptRoot
$LogDir     = Join-Path $Root 'logs'
$BackendDir = Join-Path $Root 'interview-agent-java'
$WebDir     = Join-Path $Root 'interview-agent-web'
$EnvPath    = Join-Path $Root '.env'
$ComposeFile = Join-Path $Root 'docker-compose.yml'
$DockerBin  = 'C:\Program Files\Docker\Docker\resources\bin'
$DockerExe  = Join-Path $DockerBin 'docker.exe'
$ComposeExe = Join-Path $DockerBin 'docker-compose.exe'
$DesktopExe = 'C:\Program Files\Docker\Docker\Docker Desktop.exe'

New-Item -ItemType Directory -Force -Path $LogDir | Out-Null
if (Test-Path $DockerBin) { $env:PATH = "$DockerBin;$env:PATH" }

function Step($m) { Write-Host "`n==> $m" -ForegroundColor Cyan }
function Ok($m)   { Write-Host "    [OK] $m" -ForegroundColor Green }
function Warn($m) { Write-Host "    [!] $m" -ForegroundColor Yellow }

function Test-Port($port) {
    (Test-NetConnection -ComputerName 127.0.0.1 -Port $port -InformationLevel Quiet -WarningAction SilentlyContinue)
}

function Test-Backend {
    try {
        $r = Invoke-WebRequest -Uri 'http://localhost:9090/health' -UseBasicParsing -TimeoutSec 3
        return $r.StatusCode -eq 200
    } catch { return $false }
}

function Test-Frontend {
    try {
        $r = Invoke-WebRequest -Uri 'http://localhost:5173' -UseBasicParsing -TimeoutSec 3
        return $r.StatusCode -eq 200
    } catch { return $false }
}

# 启动前检查 .env：spring-dotenv 遇到非法行会直接抛 DotenvException，
# 后端秒退、脚本却要空等 240 秒，体验极差。这里提前拦下来。
function Test-EnvFile {
    if (-not (Test-Path $EnvPath)) {
        throw '.env 不存在，请先执行：Copy-Item .env.example .env，并填入 DASHSCOPE_API_KEY'
    }
    $lines = [System.IO.File]::ReadAllLines($EnvPath)
    $bad = @()
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $l = $lines[$i].Trim()
        if ($l -eq '' -or $l.StartsWith('#')) { continue }
        if ($l -notmatch '^[A-Za-z_][A-Za-z0-9_]*=') {
            $bad += ('第 {0} 行: {1}' -f ($i + 1), $l)
        }
    }
    if ($bad.Count -gt 0) {
        Warn '.env 格式错误（每行必须是 KEY=VALUE 或 # 注释）：'
        $bad | Select-Object -First 5 | ForEach-Object { Write-Host "        $_" -ForegroundColor Red }
        throw '请修正 .env 后重试。常见原因：把命令 / 多行内容粘进了 .env'
    }
}

# 把 .env 注入当前进程环境：后端 Maven 进程会继承这些变量，
# 这样 .env 统一放在仓库根目录、后端在子目录启动时也能正确取到配置。
function Import-EnvFile {
    $lines = [System.IO.File]::ReadAllLines($EnvPath)
    foreach ($line in $lines) {
        $l = $line.Trim()
        if ($l -eq '' -or $l.StartsWith('#')) { continue }
        $idx = $l.IndexOf('=')
        if ($idx -le 0) { continue }
        $key = $l.Substring(0, $idx).Trim()
        $val = $l.Substring($idx + 1).Trim()
        if ($val.Length -ge 2 -and (($val.StartsWith('"') -and $val.EndsWith('"')) -or ($val.StartsWith("'") -and $val.EndsWith("'")))) {
            $val = $val.Substring(1, $val.Length - 2)
        }
        Set-Item -Path ("Env:" + $key) -Value $val
    }
}

function Find-Jdk21([string]$explicit) {
    $candidates = @()
    if ($explicit) { $candidates += $explicit }
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += (Get-ChildItem "$env:USERPROFILE\.jdks" -Directory -ErrorAction SilentlyContinue |
                    Where-Object { $_.Name -match '21' } | ForEach-Object { $_.FullName })
    $candidates += (Get-ChildItem 'C:\Program Files\Eclipse Adoptium','C:\Program Files\Java','C:\Program Files\Microsoft' -Directory -ErrorAction SilentlyContinue |
                    Where-Object { $_.Name -match '21' } | ForEach-Object { $_.FullName })

    foreach ($c in $candidates) {
        if (-not $c) { continue }
        if (-not (Test-Path (Join-Path $c 'bin\javac.exe'))) { continue }
        # 用 release 文件判断版本，避免调用 java -version（它写 stderr，容易被当成错误）
        $release = Join-Path $c 'release'
        if (Test-Path $release) {
            $txt = Get-Content $release -Raw -ErrorAction SilentlyContinue
            if ($txt -match 'JAVA_VERSION="21') { return $c }
        }
    }
    return $null
}

# ---------- 0. 目录自检 ----------
Step '检查仓库目录结构'
if (-not (Test-Path (Join-Path $BackendDir 'pom.xml'))) { throw "找不到后端工程：$BackendDir\pom.xml" }
Ok "后端目录 = $BackendDir"
if (-not $SkipFrontend) {
    if (-not (Test-Path (Join-Path $WebDir 'package.json'))) { throw "找不到前端工程：$WebDir\package.json（可加 -SkipFrontend 只起后端）" }
    Ok "前端目录 = $WebDir"
}

# ---------- 1. JDK ----------
Step '检查 JDK 21'
$jdk = Find-Jdk21 $JdkHome
if (-not $jdk) { throw '未找到 JDK 21。请先安装，或用 -JdkHome "C:\path\to\jdk-21" 指定。' }
$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"
Ok "JAVA_HOME = $jdk"

# ---------- 2. Docker ----------
if (-not $SkipDocker) {
    Step '检查 Docker Desktop'
    & $DockerExe info --format '{{.ServerVersion}}' *> $null
    if ($LASTEXITCODE -ne 0) {
        Warn 'Docker 守护进程未运行，正在启动 Docker Desktop...'
        if (-not (Test-Path $DesktopExe)) { throw "找不到 Docker Desktop：$DesktopExe" }
        Start-Process $DesktopExe
        $ready = $false
        for ($i = 0; $i -lt 60; $i++) {
            Start-Sleep -Seconds 5
            & $DockerExe info --format '{{.ServerVersion}}' *> $null
            if ($LASTEXITCODE -eq 0) { $ready = $true; break }
        }
        if (-not $ready) { throw 'Docker 守护进程 5 分钟内未就绪，请手动打开 Docker Desktop。' }
    }
    Ok 'Docker 守护进程就绪'

    # ---------- 3. 容器 ----------
    Step '启动基础设施容器（Milvus / MySQL / Redis / etcd / MinIO）'
    Push-Location $Root
    try {
        # 注意：这里**不能**用 -f 显式指定 docker-compose.yml。
        # 一旦显式给了 -f，compose 就不再自动合并 docker-compose.override.yml，
        # 而 override 里替换的 MinIO 镜像是必需的（官方镜像已下架），
        # 少了它 compose 会去拉一个已经不存在的镜像然后失败。
        & $ComposeExe up -d 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) { Warn "docker-compose up 返回非 0（$LASTEXITCODE），请检查容器日志" }
    } finally { Pop-Location }
    $ports = @{ 3306 = 'MySQL'; 6379 = 'Redis'; 9000 = 'MinIO'; 19530 = 'Milvus' }
    foreach ($p in $ports.Keys) {
        $okp = $false
        for ($i = 0; $i -lt 40; $i++) {
            if (Test-Port $p) { $okp = $true; break }
            Start-Sleep -Seconds 3
        }
        if ($okp) { Ok "$($ports[$p]) :$p 已监听" } else { Warn "$($ports[$p]) :$p 未就绪（可能仍在初始化）" }
    }
}

# ---------- 4. 后端 ----------
Step '检查 .env'
Test-EnvFile
Import-EnvFile
Ok ".env 格式正常（已注入进程环境）：$EnvPath"

Step '启动后端（Spring Boot :9090）'
if (Test-Backend) {
    Ok '后端已在运行，跳过'
    $backendPid = $null
} else {
    if (Test-Port 9090) { Warn '9090 被其它进程占用（不是本项目的健康端点），后端可能启动失败' }
    $backendLog = Join-Path $LogDir 'backend.log'
    if (Test-Path $backendLog) { Remove-Item $backendLog -Force -ErrorAction SilentlyContinue }
    $mvn = (Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
    if (-not $mvn) { throw '找不到 mvn.cmd，请确认 Maven 已加入 PATH。' }
    $proc = Start-Process -FilePath $mvn -ArgumentList '-B','spring-boot:run' `
            -WorkingDirectory $BackendDir -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput $backendLog -RedirectStandardError "$backendLog.err"
    $backendPid = $proc.Id
    $okb = $false
    for ($i = 0; $i -lt [Math]::Ceiling($TimeoutSec / 3); $i++) {
        Start-Sleep -Seconds 3
        if (Test-Backend) { $okb = $true; break }
    }
    if ($okb) { Ok "后端已就绪（PID $backendPid），日志：logs\backend.log" }
    else {
        Warn "后端 $TimeoutSec 秒内未通过健康检查，最近日志："
        if (Test-Path $backendLog) { Get-Content $backendLog -Tail 8 | ForEach-Object { Write-Host "        $_" -ForegroundColor DarkGray } }
        Warn '完整日志见 logs\backend.log'
    }
}

# ---------- 5. 前端 ----------
$frontendPid = $null
if (-not $SkipFrontend) {
    Step '启动前端（Vite :5173）'
    if (Test-Frontend) {
        Ok '前端已在运行，跳过'
    } else {
        if (-not (Test-Path (Join-Path $WebDir 'node_modules'))) { Warn '前端依赖未安装（node_modules 不存在），请先在 interview-agent-web 下执行 npm.cmd install' }
        $frontendLog = Join-Path $LogDir 'frontend.log'
        if (Test-Path $frontendLog) { Remove-Item $frontendLog -Force -ErrorAction SilentlyContinue }
        $npm = (Get-Command npm.cmd -ErrorAction SilentlyContinue).Source
        if (-not $npm) { throw '找不到 npm.cmd（注意：PowerShell 执行策略可能禁用了 npm.ps1，请装 Node.js 或改用 npm.cmd）。' }
        $proc2 = Start-Process -FilePath $npm -ArgumentList 'run','dev' `
                 -WorkingDirectory $WebDir -WindowStyle Hidden -PassThru `
                 -RedirectStandardOutput $frontendLog -RedirectStandardError "$frontendLog.err"
        $frontendPid = $proc2.Id
        $okf = $false
        for ($i = 0; $i -lt 40; $i++) {
            Start-Sleep -Seconds 3
            if (Test-Frontend) { $okf = $true; break }
        }
        if ($okf) { Ok "前端已就绪（PID $frontendPid），日志：logs\frontend.log" }
        else { Warn '前端 120 秒内未就绪，请查看 logs\frontend.log' }
    }
} else {
    Warn '已指定 -SkipFrontend，跳过前端'
}

# ---------- 6. 记录 PID 并汇总 ----------
$pids = @{ backend = $backendPid; frontend = $frontendPid; startedAt = (Get-Date).ToString('s') }
$pids | ConvertTo-Json | Set-Content -Path (Join-Path $LogDir 'pids.json') -Encoding UTF8

Write-Host ''
Write-Host '================ 启动结果 ================' -ForegroundColor Cyan
Write-Host ("  后端   : " + $(if (Test-Backend) { 'http://localhost:9090  (health OK)' } else { '未就绪' }))
Write-Host ("  前端   : " + $(if (-not $SkipFrontend -and (Test-Frontend)) { 'http://localhost:5173' } else { '未启动' }))
Write-Host ("  日志   : " + $LogDir)
Write-Host '  停止   : .\stop-all.ps1'
Write-Host '=========================================' -ForegroundColor Cyan
