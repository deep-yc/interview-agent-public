<#
  run-tests.ps1 — 一条命令跑完后端 + 前端测试（含 MySQL 集成测试）

  用法（在仓库根目录）：
      powershell -ExecutionPolicy Bypass -File .\run-tests.ps1

  可选参数：
      -BackendOnly            只跑后端
      -FrontendOnly           只跑前端
      -SkipIntegration        跳过 MySQL 集成测试（等价于不开 Docker 检测）
      -Online                 不用 Maven 离线模式（首次跑/缺依赖时用）
      -EnableRyuk             启用 Testcontainers 的 Ryuk 清理容器（默认关闭）
      -JdkHome <路径>         手动指定 JDK 21
      -ImagePrefix <前缀>     测试镜像前缀，默认走 daocloud 镜像站；传 '' 关闭

  为什么要这个脚本：
  本机跑集成测试要同时满足四个条件，缺一个就会以「看起来像 Docker 没装」的方式失败：
    1. Docker Desktop 在运行（Linux engine）；
    2. DOCKER_HOST 指向当前 docker context 的管道（WSL2 下常是 dockerDesktopLinuxEngine，
       而 docker-java 默认找 docker_engine）；
    3. Testcontainers 版本要能兼容较新的 Docker 守护进程（Docker 29 要求 API >= 1.40）；
    4. 拉 ryuk 镜像时本地代理可能没开 —— 默认关掉 Ryuk，改用镜像站复用已有镜像。
  脚本会自动探测并设好这些环境变量，失败时给出可操作的提示，而不是一句「没找到 Docker」。
#>
[CmdletBinding()]
param(
    [switch]$BackendOnly,
    [switch]$FrontendOnly,
    [switch]$SkipIntegration,
    [switch]$Online,
    [switch]$EnableRyuk,
    [string]$JdkHome,
    [string]$ImagePrefix = 'docker.m.daocloud.io/library/'
)

$ErrorActionPreference = 'Continue'
$Root        = $PSScriptRoot
$BackendDir  = Join-Path $Root 'interview-agent-java'
$WebDir      = Join-Path $Root 'interview-agent-web'
$LogDir      = Join-Path $Root 'logs'

New-Item -ItemType Directory -Force -Path $LogDir | Out-Null

function Step($m) { Write-Host "`n==> $m" -ForegroundColor Cyan }
function Ok($m)   { Write-Host "    [OK] $m" -ForegroundColor Green }
function Warn($m) { Write-Host "    [!] $m" -ForegroundColor Yellow }
function Bad($m)  { Write-Host "    [X] $m" -ForegroundColor Red }

# ---------------------------------------------------------------- JDK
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
        $release = Join-Path $c 'release'
        if (Test-Path $release) {
            $txt = Get-Content $release -Raw -ErrorAction SilentlyContinue
            if ($txt -match 'JAVA_VERSION="21') { return $c }
        }
    }
    return $null
}

# ---------------------------------------------------------------- Docker
function Find-Docker {
    $cmd = (Get-Command docker.exe -ErrorAction SilentlyContinue).Source
    if ($cmd) { return $cmd }
    $fallback = 'C:\Program Files\Docker\Docker\resources\bin\docker.exe'
    if (Test-Path $fallback) { return $fallback }
    return $null
}

function Initialize-DockerEnvironment {
    if ($SkipIntegration) {
        Warn '已指定 -SkipIntegration，不检测 Docker（集成测试会自动跳过）'
        return $false
    }

    $docker = Find-Docker
    if (-not $docker) {
        Warn '找不到 docker.exe（PATH 与默认安装目录都没有），集成测试将跳过'
        return $false
    }
    Ok "docker: $docker"

    & $docker info --format '{{.ServerVersion}}' *> $null
    if ($LASTEXITCODE -ne 0) {
        Warn 'Docker 守护进程不可用（Docker Desktop 没启动？），集成测试将跳过'
        Warn '  启动 Docker Desktop 后重跑本脚本即可'
        return $false
    }
    $serverVersion = (& $docker info --format '{{.ServerVersion}}' 2>$null | Select-Object -First 1)
    Ok "Docker 守护进程就绪（$serverVersion）"

    # DOCKER_HOST 对齐当前 context：WSL2 后端下默认 docker_engine 可能指错引擎
    $ctxHost = (& $docker context inspect --format '{{.Endpoints.docker.Host}}' 2>$null | Select-Object -First 1)
    if ($ctxHost) {
        $ctxHost = $ctxHost.Trim().Trim('"')
        if (-not $env:DOCKER_HOST) {
            $env:DOCKER_HOST = $ctxHost
            Ok "DOCKER_HOST = $ctxHost"
        } else {
            Ok "DOCKER_HOST 已设置（$env:DOCKER_HOST），保持不动"
        }
    }

    # 镜像站：本机已有 daocloud 拉下来的镜像，用前缀复用，避免走外网
    if ($ImagePrefix -and -not $env:TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX) {
        $env:TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX = $ImagePrefix
        Ok "镜像前缀 = $ImagePrefix"
    }

    # 默认关掉 Ryuk：它要额外拉一个镜像，本地代理没开时会把测试卡在拉取上
    if (-not $EnableRyuk) {
        $env:TESTCONTAINERS_RYUK_DISABLED = 'true'
        Ok 'Ryuk 已关闭（Testcontainers 清理容器；需要它时加 -EnableRyuk）'
    } else {
        $env:TESTCONTAINERS_RYUK_DISABLED = ''
        Warn 'Ryuk 已启用：需要能拉到 testcontainers/ryuk 镜像'
    }

    return $true
}

# ---------------------------------------------------------------- 后端
function Invoke-BackendTests([bool]$dockerReady) {
    Step '后端测试（mvn test）'

    $mvn = (Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
    if (-not $mvn) { Bad '找不到 mvn.cmd，请确认 Maven 已加入 PATH'; return 1 }

    $log = Join-Path $LogDir 'test-backend.log'
    Push-Location $BackendDir
    try {
        $args = @('-B', 'test')
        if (-not $Online) { $args = @('-o') + $args }
        & $mvn @args *> $log
        $code = $LASTEXITCODE

        if ($code -ne 0 -and -not $Online) {
            $text = Get-Content $log -Raw -ErrorAction SilentlyContinue
            if ($text -match 'Cannot access|offline mode|was cached in the local repository') {
                Warn '离线模式下缺依赖，自动改为联网重跑'
                & $mvn -B test *> $log
                $code = $LASTEXITCODE
            }
        }

        $summary = (Get-Content $log -Encoding UTF8 | Select-String -Pattern 'Tests run: \d+, Failures: \d+, Errors: \d+, Skipped: \d+$' | Select-Object -Last 1)
        if ($summary) { Write-Host "    $($summary.Line.Trim())" }

        if ($code -eq 0) {
            Ok "后端测试通过（日志：logs\test-backend.log）"
            if (-not $dockerReady) { Warn 'Docker 不可用，MySQL 集成测试被跳过（属预期）' }
        } else {
            Bad '后端测试失败，最近 15 行日志：'
            Get-Content $log -Tail 15 | ForEach-Object { Write-Host "        $_" -ForegroundColor DarkGray }
        }
        return $code
    } finally {
        Pop-Location
    }
}

# ---------------------------------------------------------------- 前端
function Invoke-FrontendTests() {
    Step '前端测试（npm run test）'

    if (-not (Test-Path (Join-Path $WebDir 'package.json'))) {
        Bad "找不到前端工程：$WebDir"
        return 1
    }
    if (-not (Test-Path (Join-Path $WebDir 'node_modules'))) {
        Warn 'node_modules 不存在，先执行 npm install 再跑；本次跳过前端测试'
        return 0
    }

    $npm = (Get-Command npm.cmd -ErrorAction SilentlyContinue).Source
    if (-not $npm) { Bad '找不到 npm.cmd'; return 1 }

    $log = Join-Path $LogDir 'test-frontend.log'
    Push-Location $WebDir
    try {
        & $npm run test *> $log
        $code = $LASTEXITCODE

        if ($code -eq 0) {
            $line = (Get-Content $log -Encoding UTF8 | Select-String -Pattern 'Tests\s+\d+ passed' | Select-Object -Last 1)
            if ($line) { Write-Host "    $($line.Line.Trim())" }
            Ok '前端测试通过（日志：logs\test-frontend.log）'
        } else {
            Bad '前端测试失败，最近 15 行日志：'
            Get-Content $log -Tail 15 | ForEach-Object { Write-Host "        $_" -ForegroundColor DarkGray }
        }
        return $code
    } finally {
        Pop-Location
    }
}

# ---------------------------------------------------------------- main
Write-Host '=== InterviewAgent 测试 ===' -ForegroundColor Cyan

Step '检查 JDK 21'
$jdk = Find-Jdk21 $JdkHome
if (-not $jdk) {
    Bad '未找到 JDK 21。请安装，或用 -JdkHome "C:\path\to\jdk-21" 指定。'
    exit 1
}
$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"
Ok "JAVA_HOME = $jdk"
if ((Get-Command java.exe -ErrorAction SilentlyContinue).Source -match 'javapath') {
    Warn 'PATH 里的 java 是系统默认版本，已把它替换为 JDK 21（Lombok 只兼容 21）'
}

Step '检查 Docker（决定是否跑 MySQL 集成测试）'
$dockerReady = Initialize-DockerEnvironment

$backendExit = 0
$frontendExit = 0
if (-not $FrontendOnly) { $backendExit = Invoke-BackendTests $dockerReady }
if (-not $BackendOnly)  { $frontendExit = Invoke-FrontendTests }

Write-Host ''
Write-Host '================ 结果 ================' -ForegroundColor Cyan
if (-not $FrontendOnly) {
    Write-Host ("  后端 : " + $(if ($backendExit -eq 0) { '通过' } else { '失败' }) + $(if (-not $dockerReady) { '（集成测试已跳过）' } else { '' }))
}
if (-not $BackendOnly) {
    Write-Host ("  前端 : " + $(if ($frontendExit -eq 0) { '通过' } else { '失败' }))
}
Write-Host ("  日志 : " + $LogDir)
Write-Host '=====================================' -ForegroundColor Cyan

if ($backendExit -ne 0 -or $frontendExit -ne 0) { exit 1 }
exit 0
