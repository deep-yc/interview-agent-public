<#
  smoke-test.ps1 — 冒烟验证（先运行 start-all.ps1 把服务起好）

  覆盖：健康检查 / 未登录拦截 / 注册与密码策略 / WS 一次性票据 / WebSocket 握手 / 已登录查询
  用法：powershell -ExecutionPolicy Bypass -File .\smoke-test.ps1
  退出码：0 全部通过，1 有失败项
#>
[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://localhost:9090',
    [string]$Password = 'Passw0rd123'
)

$script:failed = 0

function Pass($m) { Write-Host "  [PASS] $m" -ForegroundColor Green }
function Fail($m) { Write-Host "  [FAIL] $m" -ForegroundColor Red; $script:failed++ }
function Check($cond, $m) { if ($cond) { Pass $m } else { Fail $m } }

function Invoke-Api($method, $path, $body, $token) {
    $headers = @{}
    if ($token) { $headers['Authorization'] = "Bearer $token" }
    $params = @{
        Uri         = "$BaseUrl$path"
        Method      = $method
        Headers     = $headers
        UseBasicParsing = $true
        TimeoutSec  = 15
    }
    if ($body) {
        $params['ContentType'] = 'application/json'
        $params['Body'] = ($body | ConvertTo-Json -Compress)
    }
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

Write-Host '=== interview-agent 冒烟测试 ===' -ForegroundColor Cyan

# 1. 健康检查
$h = Invoke-Api 'GET' '/health'
Check ($h.code -eq 200 -and $h.body.Trim() -eq 'ok') 'GET /health 返回 ok'

# 2. 鉴权边界
$unauth = Invoke-Api 'GET' '/api/history'
Check ($unauth.code -eq 401) '未登录访问 /api/history 返回 401'

$noTicket = Invoke-Api 'POST' '/api/ws-ticket'
Check ($noTicket.code -eq 401) '未登录申请 WS 票据返回 401'

# 3. 注册
$user = 'smoke_' + (Get-Random -Maximum 999999)
$reg = Invoke-Api 'POST' '/api/register' @{ username = $user; password = $Password }
Check ($reg.code -eq 200) "注册新用户 $user"
$token = $null
if ($reg.code -eq 200) { $token = ($reg.body | ConvertFrom-Json).token }
Check ([bool]$token) '注册返回 JWT'

# 4. 密码策略
$weakUser = 'w' + (Get-Random -Maximum 99999)
$weak = Invoke-Api 'POST' '/api/register' @{ username = $weakUser; password = '123456' }
Check ($weak.code -eq 400) '弱密码注册被拒绝（400）'

if (-not $token) {
    Write-Host ''
    Write-Host '缺少 token，后续用例跳过' -ForegroundColor Yellow
    exit 1
}

# 5. WS 票据
$tk = Invoke-Api 'POST' '/api/ws-ticket' $null $token
Check ($tk.code -eq 200) '已登录申请 WS 票据'
$ticket = $null
if ($tk.code -eq 200) { $ticket = ($tk.body | ConvertFrom-Json).ticket }

# 6. WebSocket 握手
$wsUrl = ($BaseUrl -replace '^http', 'ws')
$connected = $false
$reuseRejected = $false
if ($ticket) {
    try {
        $ws = New-Object System.Net.WebSockets.ClientWebSocket
        $ct = [System.Threading.CancellationToken]::None
        $ws.ConnectAsync([Uri]"$wsUrl/ws?ticket=$ticket", $ct).Wait(8000) | Out-Null
        if ($ws.State -eq [System.Net.WebSockets.WebSocketState]::Open) {
            $buf = New-Object byte[] 4096
            $seg = New-Object System.ArraySegment[byte] -ArgumentList @(, $buf)
            $res = $ws.ReceiveAsync($seg, $ct).Result
            $msg = [System.Text.Encoding]::UTF8.GetString($buf, 0, $res.Count)
            $connected = $msg -like '*connected*'
        }
        try { $ws.Dispose() } catch { }
    } catch { }
    Check $connected 'WebSocket 握手成功并收到 connected'

    # 7. 票据只能消费一次
    try {
        $ws2 = New-Object System.Net.WebSockets.ClientWebSocket
        $ws2.ConnectAsync([Uri]"$wsUrl/ws?ticket=$ticket", [System.Threading.CancellationToken]::None).Wait(5000) | Out-Null
        try { $ws2.Dispose() } catch { }
    } catch { $reuseRejected = $true }
    Check $reuseRejected '同一票据二次使用被拒绝'
} else {
    Fail '未拿到 WS 票据，跳过 WebSocket 用例'
}

# 8. 已登录查询
$hist = Invoke-Api 'GET' '/api/history' $null $token
Check ($hist.code -eq 200) '已登录访问 /api/history 返回 200'

Write-Host ''
if ($script:failed -eq 0) {
    Write-Host '全部通过' -ForegroundColor Green
    exit 0
}
Write-Host "$($script:failed) 项失败" -ForegroundColor Red
exit 1
