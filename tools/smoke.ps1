<#
.SYNOPSIS
  P0 冒烟测试：起一个假的 OpenAI 上游 + carpet，逐条验证 docs/PLAN.md §6 P0 的验收项。
  不需要真实中转站，不碰你的 data 目录（用临时目录），跑完自动清理。

.EXAMPLE
  pwsh tools\smoke.ps1
  pwsh tools\smoke.ps1 -Port 8899 -MockPort 9911
#>
param(
  [string]$Jar = 'target\carpet-0.1.0-SNAPSHOT.jar',
  [int]$Port = 8787,
  [int]$MockPort = 9901,
  [string]$JavaHome = 'E:\java\jdk-21'
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Net.Http  # Windows PowerShell 5.1 也需要跑：显式加载
$root = Split-Path -Parent $PSScriptRoot
$JarPath = if ([System.IO.Path]::IsPathRooted($Jar)) { $Jar } else { Join-Path $root $Jar }
if (-not (Test-Path -LiteralPath $JarPath)) { throw "jar not found: $JarPath  (run: build.cmd package)" }
$java = if (Test-Path "$JavaHome\bin\java.exe") { "$JavaHome\bin\java.exe" } else { 'java' }
if (-not (Get-Command node -ErrorAction SilentlyContinue)) { throw 'node not found in PATH (mock upstream needs it)' }

$dataDir = Join-Path $env:TEMP "carpet-smoke-$PID-$(Get-Random)"
New-Item -ItemType Directory -Force -Path $dataDir | Out-Null
$log = Join-Path $dataDir 'logs\carpet.log'
$base = "http://127.0.0.1:$Port"
$mock = "http://127.0.0.1:$MockPort/v1"

$script:results = [System.Collections.Generic.List[object]]::new()
function Check([string]$Name, [bool]$Ok, [string]$Detail = '') {
  $script:results.Add([pscustomobject]@{ Check = $Name; Result = $(if ($Ok) { 'PASS' } else { 'FAIL' }); Detail = $Detail })
  Write-Host ("[{0}] {1}  {2}" -f $(if ($Ok) { 'PASS' } else { 'FAIL' }), $Name, $Detail) -ForegroundColor $(if ($Ok) { 'Green' } else { 'Red' })
}
function Json([string]$Text) { $Text | ConvertFrom-Json }   # 5.1 的 ConvertFrom-Json 没有 -Depth（默认就够深）
function ReadShared([string]$Path) {
  # SQLite 正开着这个文件，必须用 ReadWrite 共享读
  $fs = [System.IO.FileStream]::new($Path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
  try { $buf = [byte[]]::new($fs.Length); [void]$fs.Read($buf, 0, $buf.Length); return $buf } finally { $fs.Dispose() }
}

$handler = [System.Net.Http.HttpClientHandler]::new()
$handler.UseProxy = $false   # 只跟本机的 carpet 说话；.NET Framework 默认走系统代理，127.0.0.1 带点不算「本地地址」
$http = [System.Net.Http.HttpClient]::new($handler)
$http.Timeout = [TimeSpan]::FromSeconds(60)

function New-Req([string]$Method, [string]$Url, [string]$Json, [hashtable]$Headers) {
  # 注意：[string] 参数收到 $null 会变成空串，所以不能用 $null -ne $Json 判断，否则 GET 会带上空 body 被 .NET 拒绝
  $hasBody = -not [string]::IsNullOrEmpty($Json)
  $req = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::new($Method), $Url)
  if ($hasBody) { $req.Content = [System.Net.Http.StringContent]::new($Json, [System.Text.Encoding]::UTF8, 'application/json') }
  if ($Headers) {
    foreach ($k in $Headers.Keys) {
      if ($k -ieq 'Host') { $req.Headers.Host = [string]$Headers[$k] } else { $req.Headers.TryAddWithoutValidation($k, [string]$Headers[$k]) | Out-Null }
    }
  }
  return $req
}
function Fetch([string]$Url, [hashtable]$Headers = @{}) {
  $resp = $http.SendAsync((New-Req GET $Url $null $Headers)).GetAwaiter().GetResult()
  [pscustomobject]@{ Status = [int]$resp.StatusCode; Body = $resp.Content.ReadAsStringAsync().GetAwaiter().GetResult() }
}
function Post([string]$Url, [string]$Json, [hashtable]$Headers = @{}) {
  $resp = $http.SendAsync((New-Req POST $Url $Json $Headers)).GetAwaiter().GetResult()
  [pscustomobject]@{ Status = [int]$resp.StatusCode; Body = $resp.Content.ReadAsStringAsync().GetAwaiter().GetResult() }
}
# 流式请求：记录每一行到达的时刻（毫秒），用来证明是「逐块」而不是攒一批
function Stream([string]$Url, [string]$Json) {
  $req = New-Req POST $Url $Json @{}
  $resp = $http.SendAsync($req, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead).GetAwaiter().GetResult()
  $sw = [System.Diagnostics.Stopwatch]::StartNew()
  $text = [System.Text.StringBuilder]::new()
  $arrivals = [System.Collections.Generic.List[long]]::new()
  $status = [int]$resp.StatusCode
  try {
    # .NET Framework 的 HttpContent 没有带 CancellationToken 的 ReadAsStreamAsync 重载
    $reader = [System.IO.StreamReader]::new($resp.Content.ReadAsStreamAsync().GetAwaiter().GetResult())
    while (-not $reader.EndOfStream) {
      $line = $reader.ReadLine()
      if ($null -eq $line) { break }
      $arrivals.Add($sw.ElapsedMilliseconds)
      [void]$text.AppendLine($line)
    }
  } catch { /* 断流：预期内 */ }
  finally { try { $resp.Dispose() } catch { } }
  [pscustomobject]@{ Status = $status; Text = $text.ToString(); Arrivals = $arrivals }
}

# 模拟「客户端被杀」：裸 TCP 发 HTTP/1.0 请求，读完第一块数据就 close。
# 关键在 SO_LINGER=0 —— close 时内核直接发 RST；HttpClient 的 Dispose 只是优雅关闭，
# 网关侧仍可能写得进去，测不出 client_disconnected。
function StreamAbort([string]$Url, [string]$Json) {
  $uri = [System.Uri]$Url
  $bodyBytes = [System.Text.Encoding]::UTF8.GetBytes($Json)
  $head = "POST $($uri.AbsolutePath) HTTP/1.0`r`nHost: $($uri.Host):$($uri.Port)`r`n" +
          "Content-Type: application/json`r`nContent-Length: $($bodyBytes.Length)`r`n`r`n"
  $tcp = [System.Net.Sockets.TcpClient]::new()
  try {
    $tcp.Connect($uri.Host, $uri.Port)
    $ns = $tcp.GetStream()
    $headBytes = [System.Text.Encoding]::ASCII.GetBytes($head)
    $ns.Write($headBytes, 0, $headBytes.Length)
    $ns.Write($bodyBytes, 0, $bodyBytes.Length)
    $ns.Flush()
    $reader = [System.IO.StreamReader]::new($ns)
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $sawData = $false
    while ($sw.ElapsedMilliseconds -lt 5000) {
      $line = $reader.ReadLine()
      if ($null -eq $line) { break }
      if ($line.StartsWith('data: {')) { $sawData = $true; break }
    }
    return $sawData
  } finally {
    try { $tcp.LingerState = [System.Net.Sockets.LingerState]::new($true, 0) } catch { }
    try { $tcp.Close() } catch { }
  }
}

$chat = '{"model":"MODEL","messages":[{"role":"user","content":"CONTENT"}]}'
function Chat([string]$Model, [string]$Content = 'hi', [switch]$Stream) {
  $body = $chat.Replace('MODEL', $Model).Replace('CONTENT', $Content)
  if ($Stream) { return Stream "$base/v1/chat/completions" $body.Replace('"messages"', '"stream":true,"messages"') }
  Post "$base/v1/chat/completions" $body
}

Write-Host "== carpet smoke test ==" -ForegroundColor Cyan
Write-Host "jar      : $JarPath"
Write-Host "data dir : $dataDir"
Write-Host "gateway  : $base   mock upstream: $mock"

$env:CARPET_DATA = $dataDir
$env:CARPET_PORT = "$Port"
$env:CARPET_LISTEN = '127.0.0.1'
$mockProc = $null
$appProc = $null
try {
  $mockProc = Start-Process -FilePath 'node' -ArgumentList @("$root\tools\mock-upstream.mjs", "$MockPort") -PassThru -WindowStyle Hidden
  $appProc = Start-Process -FilePath $java -ArgumentList @('-jar', "`"$JarPath`"") -WorkingDirectory $root -PassThru -WindowStyle Hidden

  $ready = $false
  $lastErr = '(no probe response yet)'
  foreach ($i in 1..60) {
    Start-Sleep -Milliseconds 500
    if ($appProc.HasExited) { $lastErr = "carpet process exited, exit code $($appProc.ExitCode)"; break }
    try {
      $r = Fetch "$base/v1/models"
      if ($r.Status -eq 200) { $ready = $true; break }
      $lastErr = "HTTP $($r.Status) from GET /v1/models : " + $r.Body.Substring(0, [Math]::Min(300, $r.Body.Length))
    } catch {
      $lastErr = $_.Exception.GetType().Name + ': ' + $_.Exception.Message
      if ($_.Exception.InnerException) { $lastErr += ' <- ' + $_.Exception.InnerException.Message }
    }
  }
  if (-not $ready) {
    $tail = if (Test-Path $log) { Get-Content $log -Tail 40 | Out-String } else { '(no log file)' }
    $listen = (netstat -ano | Select-String ":$Port .*LISTENING" | Out-String)
    throw "carpet not reachable: $lastErr`nlistening on ${Port}:`n$listen`nlog tail:`n$tail"
  }
  Write-Host "carpet is up.`n"

  # ---------- 存活探针 ----------
  $r = Fetch "$base/"
  Check 'A0  根路径 → 200 + 状态 JSON（浏览器里能直接看）' ($r.Status -eq 200 -and (Json $r.Body).ok -eq $true -and (Json $r.Body).name -eq 'carpet')
  $r = Fetch "$base/favicon.ico"
  Check 'A0b /favicon.ico → 204（浏览器每次都会要，别打成 500）' ($r.Status -eq 204)
  $r = Fetch "$base/nope"
  Check 'A0c 未知路径 → 404 not_found，不打堆栈' ($r.Status -eq 404 -and (Json $r.Body).error.code -eq 'not_found')

  # ---------- 空库 ----------
  $r = Fetch "$base/v1/models"
  Check 'A1  GET /v1/models 返回 OpenAI 列表（空库 → data 为空）' ($r.Status -eq 200 -and (Json $r.Body).object -eq 'list' -and @((Json $r.Body).data).Count -eq 0)

  # ---------- 网关 Key ----------
  $r = Post "$base/api/admin/gateway-keys" '{"name":"smoke"}'
  $token = (Json $r.Body).token
  Check 'A6a 创建网关 Key → 201，返回 cp_ 开头明文（仅此一次）' ($r.Status -eq 201 -and $token -like 'cp_*')
  $r = Fetch "$base/api/admin/gateway-keys"
  Check 'A6a 列表里只有提示 cp_****，没有明文' ($r.Status -eq 200 -and $r.Body -notmatch [regex]::Escape($token) -and $r.Body -match 'cp_\*')
  $r = Fetch "$base/v1/models" @{ Authorization = 'Bearer cp_bogus_bogus_bogus_bogus' }
  Check 'A6b 伪造的 cp_ Key → 401 invalid_api_key' ($r.Status -eq 401 -and (Json $r.Body).error.code -eq 'invalid_api_key')
  $r = Fetch "$base/v1/models" @{ Authorization = "Bearer $token" }
  Check 'A6c 有效网关 Key → 200' ($r.Status -eq 200)
  $r = Fetch "$base/v1/models"
  Check 'A6d 本机不带 Key → 200' ($r.Status -eq 200)

  # ---------- 管理接口只在本机 ----------
  $r = Fetch "$base/api/admin/providers" @{ Host = 'evil.example.com' }
  Check 'A9a 管理接口 + 伪装 Host → 403（防 DNS rebinding）' ($r.Status -eq 403)
  $r = Fetch "$base/api/admin/providers" @{ Origin = 'http://evil.example.com' }
  Check 'A9b 管理接口 + 外来 Origin → 403（防跨站）' ($r.Status -eq 403)
  $r = Fetch "$base/api/admin/providers"
  Check 'A9c 管理接口本机直连 → 200' ($r.Status -eq 200)

  # ---------- 配置 provider / key / model ----------
  $r = Post "$base/api/admin/providers" (@{ id = 'mock'; name = '假上游'; baseUrl = $mock } | ConvertTo-Json -Compress)
  Check '配置 provider mock' ($r.Status -eq 201) ''
  $r = Post "$base/api/admin/provider-keys" '{"providerId":"mock","name":"good","secret":"good-key"}'
  Check '配置上游 Key → 响应里既无明文也无密文' ($r.Status -eq 201 -and $r.Body -notmatch 'good-key' -and $r.Body -notmatch 'secretCipher')
  $r = Post "$base/api/admin/models" '{"providerId":"mock","modelId":"m1"}'
  Check '配置 model mock/m1' ($r.Status -eq 201) ''
  $r = Post "$base/api/admin/providers" (@{ id = 'mockbad'; name = '坏 Key 上游'; baseUrl = $mock } | ConvertTo-Json -Compress)
  $r = Post "$base/api/admin/provider-keys" '{"providerId":"mockbad","name":"bad","secret":"bad-key"}'
  $r = Post "$base/api/admin/models" '{"providerId":"mockbad","modelId":"m1"}'
  $r = Post "$base/api/admin/provider-keys" '{"providerId":"mock","name":"dup","secret":"good-key"}'
  Check '重复录入同一把上游 Key → 409（指纹去重）' ($r.Status -eq 409)

  $r = Fetch "$base/v1/models"
  $ids = @((Json $r.Body).data | ForEach-Object { $_.id })
  Check 'A1  /v1/models 现在列出 mock/m1、mockbad/m1' ($ids -contains 'mock/m1' -and $ids -contains 'mockbad/m1') ($ids -join ', ')

  # ---------- 非流式 ----------
  $r = Chat 'mock/m1'
  $j = Json $r.Body
  Check 'A2  非流式透传 → 200，OpenAI chat.completion 结构' ($r.Status -eq 200 -and $j.object -eq 'chat.completion' -and $j.choices[0].message.content -eq '你好，我是假上游。' -and $j.usage.total_tokens -eq 16)

  # ---------- 流式 ----------
  $s = Chat 'mock/m1' -Stream
  $blocks = ([regex]::Matches($s.Text, '(?m)^data: \{')).Count
  $span = if ($s.Arrivals.Count -gt 1) { $s.Arrivals[$s.Arrivals.Count - 1] - $s.Arrivals[0] } else { 0 }
  Check 'A3  流式透传 → ≥6 个 data 块 + [DONE]，且逐块到达（首尾间隔 ≥ 500ms）' ($s.Status -eq 200 -and $blocks -ge 6 -and $s.Text -match 'data: \[DONE\]' -and $span -ge 500) "blocks=$blocks span=${span}ms"

  # ---------- 错误路径 ----------
  $r = Chat 'mock/nope'
  $j = Json $r.Body
  Check 'A5  错误模型名 → 404 model_not_found，OpenAI 错误体' ($r.Status -eq 404 -and $j.error.code -eq 'model_not_found' -and $j.error.type -eq 'invalid_request_error')
  $r = Chat 'nope'
  Check 'A5b 裸模型名不存在 → 404' ($r.Status -eq 404)
  $r = Chat 'm1'
  $j = Json $r.Body
  Check 'A5c 裸模型名 m1 在两个 provider 下都有 → 400 model_ambiguous，并列出候选' ($r.Status -eq 400 -and $j.error.code -eq 'model_ambiguous' -and $r.Body -match 'mock/m1' -and $r.Body -match 'mockbad/m1')
  $r = Post "$base/v1/chat/completions" '{"model":"mock/m1","messages":[]}'
  Check '上游 400（messages 为空）→ 状态码与错误体原样透传' ($r.Status -eq 400 -and (Json $r.Body).error.code -eq 'empty_array')
  $r = Chat 'mockbad/m1'
  Check '上游 401（坏 Key）→ 状态码与错误体原样透传' ($r.Status -eq 401 -and (Json $r.Body).error.code -eq 'invalid_api_key')
  $r = Post "$base/v1/chat/completions" '{"model":"mock/m1","messages":'
  Check '非法 JSON → 400 malformed_json' ($r.Status -eq 400 -and (Json $r.Body).error.code -eq 'malformed_json')
  $r = Post "$base/v1/chat/completions" '{"messages":[{"role":"user","content":"hi"}]}'
  Check '缺 model → 400' ($r.Status -eq 400)

  # ---------- 上游中途断开 ----------
  $s = Chat 'mock/m1' 'please abort' -Stream
  Check '上游中途断开 → 客户端收到 event: error（upstream_interrupted）' ($s.Text -match 'event: error' -and $s.Text -match 'upstream_interrupted')

  # ---------- 客户端中断 ----------
  $t0 = Get-Date
  $sawData = StreamAbort "$base/v1/chat/completions" '{"model":"mock/m1","stream":true,"messages":[{"role":"user","content":"hi"}]}'
  $seen = $false
  foreach ($i in 1..24) {
    Start-Sleep -Milliseconds 500
    if ((Test-Path $log) -and (Select-String -Path $log -Pattern 'client_disconnected' -Quiet)) { $seen = $true; break }
  }
  Check 'A4  客户端中断（RST）→ 网关写失败，日志出现 client_disconnected' ($sawData -and $seen) ("sawData=$sawData {0:N1}s" -f ((Get-Date) - $t0).TotalSeconds)

  # ---------- 数据库里没有明文 ----------
  Start-Sleep -Milliseconds 800
  $bytes = ReadShared (Join-Path $dataDir 'carpet.db')
  $wal = Join-Path $dataDir 'carpet.db-wal'
  if (Test-Path $wal) { $bytes = $bytes + (ReadShared $wal) }
  $ascii = [System.Text.Encoding]::ASCII.GetString($bytes)
  Check 'A7  数据库（db + wal）里找不到明文 good-key → AES-GCM 生效' (-not $ascii.Contains('good-key'))
  $ascii2 = [System.Text.Encoding]::UTF8.GetString($bytes)
  Check 'A7b 数据库里找不到网关 Key 明文 → 只存哈希' (-not $ascii2.Contains($token))

  # ---------- 日志里有 trace_id ----------
  $logText = if (Test-Path $log) { Get-Content $log -Raw } else { '' }
  Check '日志带 [traceId] 且含 upstream 耗时行' ($logText -match '\[[0-9a-f]{8}\] local -> mock/m1' -and $logText -match 'upstream .* -> 200 in \d+ ms')

  # ---------- 局域网模式 ----------
  # 从本机访问自己的局域网 IP，服务端看到的 remoteAddr 就是非回环地址，与远端设备走的代码路径完全相同。
  $lanIp = $null
  try {
    # 纯 .NET 取本机非回环 IPv4（不依赖 CIM / Get-NetIPAddress）
    $lanIp = ([System.Net.Dns]::GetHostAddresses([System.Net.Dns]::GetHostName()) |
        Where-Object { $_.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetwork -and -not [System.Net.IPAddress]::IsLoopback($_) } |
        Select-Object -First 1).IPAddressToString
  } catch { }
  if (-not $lanIp) {
    Check 'A9d 局域网模式：跳过（本机没有非回环 IPv4 地址）' $true '(skipped)'
  } else {
    Stop-Process -Id $appProc.Id -Force -ErrorAction SilentlyContinue
    Start-Sleep -Milliseconds 800
    $env:CARPET_LISTEN = '0.0.0.0'
    $appProc = Start-Process -FilePath $java -ArgumentList @('-jar', "`"$JarPath`"") -WorkingDirectory $root -PassThru -WindowStyle Hidden
    $lanBase = "http://${lanIp}:$Port"
    $up = $false
    foreach ($i in 1..60) {
      Start-Sleep -Milliseconds 500
      try { if ((Fetch "$lanBase/v1/models").Status -eq 401) { $up = $true; break } } catch { }
    }
    Check "A9d 局域网监听 0.0.0.0：${lanIp} 不带 Key 调 /v1/models → 401" $up
    $r = Fetch "$lanBase/v1/models" @{ Authorization = "Bearer $token" }
    Check 'A9e 局域网带有效网关 Key → 200（同一把 Key 在远端可用）' ($r.Status -eq 200)
    $r = Fetch "$lanBase/api/admin/providers"
    Check 'A9f 局域网访问管理接口 → 403（管理面永远只在本机）' ($r.Status -eq 403)
  }
}
catch {
  Check '冒烟测试执行中断（异常）' $false $_.Exception.Message
  if (Test-Path $log) { Write-Host (Get-Content $log -Tail 40 | Out-String) -ForegroundColor DarkYellow }
}
finally {
  foreach ($p in @($appProc, $mockProc)) { if ($p -and -not $p.HasExited) { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue } }
  Start-Sleep -Milliseconds 500
  Remove-Item -LiteralPath $dataDir -Recurse -Force -ErrorAction SilentlyContinue
  Remove-Item Env:CARPET_DATA, Env:CARPET_PORT, Env:CARPET_LISTEN -ErrorAction SilentlyContinue
}

$failed = @($script:results | Where-Object { $_.Result -eq 'FAIL' })
Write-Host ("`n== {0} checks, {1} failed ==" -f $script:results.Count, $failed.Count) -ForegroundColor $(if ($failed.Count) { 'Red' } else { 'Green' })
if ($failed.Count -gt 0) { exit 1 } else { exit 0 }
