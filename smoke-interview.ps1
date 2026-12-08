<#
  smoke-interview.ps1 — 用真实 WebSocket 跑一场短面试，验证 LLM 主链路

  覆盖：注册 → 取 WS 票据 → 握手 → JD 分析 → 简历匹配 → 出题规划（RAG）
        → 逐题提问/评分 → 中途退出 → 评估报告 → 复习计划

  用法：
      powershell -ExecutionPolicy Bypass -File .\smoke-interview.ps1
      powershell -ExecutionPolicy Bypass -File .\smoke-interview.ps1 -MaxQuestions 2

  注意：会真实调用 DashScope（出题规划 + 每题提问/评分/画像 + 评估 + 复习计划），
  产生少量费用；默认答 3 题后主动退出，以便尽快拿到报告。

  退出码：0 = 拿到评估报告；1 = 超时/失败
#>
[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://localhost:9090',
    [string]$Origin  = 'http://localhost:5173',
    [int]$MaxQuestions = 3,
    [int]$ReceiveTimeoutSec = 300,
    [int]$OverallTimeoutSec = 900,
    [string]$Password = 'Passw0rd123'
)

$ErrorActionPreference = 'Continue'

function Step($m) { Write-Host "`n==> $m" -ForegroundColor Cyan }
function Ok($m)   { Write-Host "    [OK] $m" -ForegroundColor Green }
function Info($m) { Write-Host "    $m" -ForegroundColor Gray }
function Bad($m)  { Write-Host "    [X] $m" -ForegroundColor Red }

function Invoke-Api($method, $path, $body, $token) {
    $headers = @{}
    if ($token) { $headers['Authorization'] = "Bearer $token" }
    $params = @{
        Uri = "$BaseUrl$path"; Method = $method; Headers = $headers
        UseBasicParsing = $true; TimeoutSec = 20
    }
    if ($body) { $params['ContentType'] = 'application/json'; $params['Body'] = ($body | ConvertTo-Json -Compress) }
    try {
        $r = Invoke-WebRequest @params
        return @{ code = [int]$r.StatusCode; body = $r.Content }
    } catch {
        $resp = $_.Exception.Response
        $code = 0
        if ($resp) { $code = [int]$resp.StatusCode }
        return @{ code = $code; body = $_.ErrorDetails.Message }
    }
}

function Send-Json($ws, $obj) {
    $json = $obj | ConvertTo-Json -Compress -Depth 6
    $bytes = [Text.Encoding]::UTF8.GetBytes($json)
    $seg = [ArraySegment[byte]]::new($bytes)
    $ws.SendAsync($seg, [System.Net.WebSockets.WebSocketMessageType]::Text, $true, [Threading.CancellationToken]::None).Wait()
}

# 收到一帧（可能分片），返回解析后的对象或 $null（连接关闭/整体超时）
#
# 注意：这里**只用一个贯穿全程的 CancellationToken**，不要为每帧设置超时并 Dispose。
# 一旦在 ReceiveAsync 还挂起时 Dispose CTS，底层 socket 会被打断，服务端看到的是
# "Connection reset (1006)"，面试会被判成断连终止 —— 而这段时间恰恰是出题规划
# （Phase 2 一次 LLM 调用可能要 2 分钟以上）没有任何下行消息的静默期。
function Receive-Json($ws, [Threading.CancellationToken]$token) {
    $buffer = New-Object byte[] 65536
    $ms = New-Object System.IO.MemoryStream
    try {
        while ($true) {
            $seg = [ArraySegment[byte]]::new($buffer)
            try {
                $task = $ws.ReceiveAsync($seg, $token)
                $task.Wait()
            } catch {
                return $null
            }
            $res = $task.Result
            if ($res.MessageType -eq [System.Net.WebSockets.WebSocketMessageType]::Close) { return $null }
            $ms.Write($buffer, 0, $res.Count)
            if ($res.EndOfMessage) { break }
        }
        $text = [Text.Encoding]::UTF8.GetString($ms.ToArray())
        if ([string]::IsNullOrWhiteSpace($text)) { return $null }
        try { return ($text | ConvertFrom-Json) } catch { return $null }
    } finally {
        $ms.Dispose()
    }
}

$jd = @'
Java 后端开发工程师
岗位职责：负责订单系统的后端研发，参与核心链路的架构设计与性能优化。
任职要求：3 年以上 Java 经验，熟悉 JVM 内存模型与 GC、并发编程、MySQL 索引与事务、Redis 缓存，了解消息队列。
'@

$resume = @'
张明，本科，4 年 Java 后端经验。
熟悉 Spring Boot、JVM 调优、MySQL、Redis、Kafka；主导过订单系统的分库分表与缓存改造。
'@

# 预置几个像样的回答，避免 0 分导致追问链路过长
$answers = @(
    'JVM 内存分为堆、虚拟机栈、本地方法栈、方法区、程序计数器。堆是 GC 主战场，对象存活判断用可达性分析，从 GC Roots 出发不可达即可回收。常见收集器有 G1 和 ZGC，G1 按 Region 划分，可以设置停顿目标。',
    'MySQL 的索引主要是 B+ 树，聚簇索引叶子节点存整行数据，二级索引叶子存主键需要回表。事务隔离级别默认是 RR，靠 MVCC 和 next-key lock 解决幻读。慢查询我会先看执行计划，确认是否走索引、有没有回表太多。',
    'Redis 常用作缓存，我用过 Cache-Aside：读先查缓存再查库回填，写先更库再删缓存。缓存穿透用布隆过滤器或空值缓存，击穿用互斥重建，雪崩给过期时间加随机抖动。跳表适合范围查询所以 zset 用它。'
)

Write-Host '=== InterviewAgent 真实面试冒烟 ===' -ForegroundColor Cyan

Step "注册临时用户"
$user = 'live_' + (Get-Random -Maximum 999999)
$reg = Invoke-Api 'POST' '/api/register' @{ username = $user; password = $Password }
if ($reg.code -ne 200) { Bad "注册失败（$($reg.code)）：$($reg.body)"; exit 1 }
$token = ($reg.body | ConvertFrom-Json).token
Ok "用户 $user 注册成功"

Step "申请一次性 WS 票据"
$t = Invoke-Api 'POST' '/api/ws-ticket' $null $token
if ($t.code -ne 200) { Bad "取票据失败（$($t.code)）：$($t.body)"; exit 1 }
$ticket = ($t.body | ConvertFrom-Json).ticket
Ok "票据已获取"

Step "连接 WebSocket"
$wsUri = $BaseUrl -replace '^http', 'ws'
$ws = [System.Net.WebSockets.ClientWebSocket]::new()
$ws.Options.SetRequestHeader('Origin', $Origin)
$ws.ConnectAsync([Uri]"$wsUri/ws?ticket=$([Uri]::EscapeDataString($ticket))", [Threading.CancellationToken]::None).Wait()
Ok "已连接（$($ws.State)）"

$started = Get-Date
$answered = 0
$questions = @()
$scores = @()
$report = $null
$plan = $null
$completed = $false
$quitSent = $false

Send-Json $ws @{ type = 'start_interview'; jd = $jd; resume = $resume }
Ok '已发送 start_interview，等待流程推进...'

$overallCts = New-Object Threading.CancellationTokenSource ([TimeSpan]::FromSeconds($OverallTimeoutSec))

while (((Get-Date) - $started).TotalSeconds -lt $OverallTimeoutSec) {
    $msg = Receive-Json $ws $overallCts.Token
    if ($null -eq $msg) {
        Bad '连接已关闭或整体超时，停止接收'
        break
    }

    switch ($msg.type) {
        'connected' { Ok 'WS 已连接（服务端确认）' }
        'stage_change' {
            Info "[stage] $($msg.stage) - $($msg.message)"
        }
        'question' {
            if ($msg.question_num -gt 0 -and $questions -notcontains $msg.question_num -and $msg.content -notmatch '^\[追问\]') {
                $questions += $msg.question_num
                Write-Host "`n    [题目 $($msg.question_num)] " -NoNewline -ForegroundColor White; Write-Host (($msg.content -split "`n")[0])
            }
            if ($answered -ge $MaxQuestions) {
                if (-not $quitSent) {
                    $quitSent = $true
                    Info "已答 $answered 题，主动结束以尽快拿到报告"
                    Send-Json $ws @{ type = 'quit_interview' }
                }
                continue
            }
            $text = $answers[$answered % $answers.Count]
            $answered++
            Send-Json $ws @{ type = 'answer'; content = $text; question_num = $msg.question_num }
            Info "已作答第 $answered 题（题号 $($msg.question_num)）"
        }
        'score' {
            $scores += [double]$msg.score
            Info "[评分] $($msg.score) 分 - $($msg.feedback)"
        }
        'report' {
            $report = $msg.content
            Ok '收到评估报告'
        }
        'review_plan' {
            $plan = $msg.content
            Ok '收到复习计划'
        }
        'interview_complete' {
            Ok '面试流程结束'
            $completed = $true
        }
        'error' {
            Bad "服务端错误：$($msg.message)"
        }
        default { Info "[$($msg.type)]" }
    }

    if ($completed -and $null -ne $report) { break }
}

Write-Host ''
Write-Host '================ 结果 ================' -ForegroundColor Cyan
Write-Host ("  提问数   : " + $questions.Count)
Write-Host ("  作答数   : " + $answered)
if ($scores.Count -gt 0) {
    Write-Host ("  评分     : " + ($scores -join ', ') + "  (平均 " + [math]::Round(($scores | Measure-Object -Average).Average, 1) + ")")
} else {
    Write-Host "  评分     : 无"
}
Write-Host ("  评估报告 : " + $(if ($report) { "已收到（$($report.Length) 字符）" } else { '未收到' }))
Write-Host ("  复习计划 : " + $(if ($plan) { "已收到（$($plan.Length) 字符）" } else { '未收到' }))
Write-Host ("  耗时     : " + [math]::Round(((Get-Date) - $started).TotalSeconds, 1) + " 秒")
Write-Host '=====================================' -ForegroundColor Cyan

if ($report) {
    Write-Host "`n--- 评估报告（前 600 字）---" -ForegroundColor DarkGray
    Write-Host ($report.Substring(0, [Math]::Min(600, $report.Length)))
}
if ($plan) {
    Write-Host "`n--- 复习计划（前 400 字）---" -ForegroundColor DarkGray
    Write-Host ($plan.Substring(0, [Math]::Min(400, $plan.Length)))
}

$overallCts.Dispose()
$ws.Dispose()

if ($report) { exit 0 } else { exit 1 }
