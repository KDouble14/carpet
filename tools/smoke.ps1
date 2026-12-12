<#
.SYNOPSIS
  冒烟测试：起一个假 OpenAI 上游 + carpet，逐条验证 docs/PLAN.md 里 P0/P1 的验收项。
  不需要真实中转站，不碰你的 data 目录（用临时目录），跑完自动清理。

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File tools\smoke.ps1
  powershell -ExecutionPolicy Bypass -File tools\smoke.ps1 -Port 8899 -MockPort 9911
  powershell -ExecutionPolicy Bypass -File tools\smoke.ps1 -Slow     # 多等 31 秒，验证冷却到期的 HALF_OPEN 探活
#>
param(
  [string]$Jar = 'target\carpet-0.1.0-SNAPSHOT.jar',
  [int]$Port = 8787,
  [int]$MockPort = 9901,
  [string]$JavaHome = 'E:\java\jdk-21',
  [switch]$Slow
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

# 端口被占就立刻说清楚：否则会连着别人（比如你自己正在用的 carpet）跑，结果全是假失败。
foreach ($target in @(@{ Port = $Port; What = 'carpet' }, @{ Port = $MockPort; What = '假上游' })) {
  $probe = [System.Net.Sockets.TcpClient]::new()
  $busy = $false
  try { $probe.Connect('127.0.0.1', $target.Port); $busy = $true } catch { } finally { $probe.Close() }
  if ($busy) {
    throw "$($target.What) 的端口 $($target.Port) 已被占用：先关掉正在跑的实例，或用 -Port / -MockPort 换一个端口。"
  }
}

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
  [pscustomobject]@{ Status = [int]$resp.StatusCode; Body = $resp.Content.ReadAsStringAsync().GetAwaiter().GetResult(); Headers = $resp.Headers }
}
function Post([string]$Url, [string]$Json, [hashtable]$Headers = @{}) {
  $resp = $http.SendAsync((New-Req POST $Url $Json $Headers)).GetAwaiter().GetResult()
  [pscustomobject]@{ Status = [int]$resp.StatusCode; Body = $resp.Content.ReadAsStringAsync().GetAwaiter().GetResult(); Headers = $resp.Headers }
}
# 取响应头（没有则返回 $null）：降级标记靠它证明
function Header([object]$Resp, [string]$Name) {
  $vals = $null
  if ($Resp -and $Resp.Headers -and $Resp.Headers.TryGetValues($Name, [ref]$vals)) { return (@($vals) -join ',') }
  return $null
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
  Check 'P1 单 Key 坏掉（上游 401）→ 503 all_keys_failed，并标明 CREDENTIAL' ($r.Status -eq 503 -and (Json $r.Body).error.code -eq 'all_keys_failed' -and $r.Body -match 'CREDENTIAL')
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

  # ================= P1：多 Key 池 / 故障转移 / 健康状态机 =================
  function NewProvider([string]$Id, [string]$Name) {
    $r = Post "$base/api/admin/providers" (@{ id = $Id; name = $Name; baseUrl = $mock } | ConvertTo-Json -Compress)
    if ($r.Status -ne 201) { throw "create provider $Id failed: HTTP $($r.Status) $($r.Body)" }
  }
  function NewKey([string]$Provider, [string]$Name, [string]$Secret, [int]$Priority) {
    $json = (@{ providerId = $Provider; name = $Name; secret = $Secret; priority = $Priority } | ConvertTo-Json -Compress)
    $r = Post "$base/api/admin/provider-keys" $json
    if ($r.Status -ne 201) { throw "create key $Name failed: HTTP $($r.Status) $($r.Body)" }
  }
  function NewModel([string]$Provider, [string]$ModelId) {
    $r = Post "$base/api/admin/models" (@{ providerId = $Provider; modelId = $ModelId } | ConvertTo-Json -Compress)
    if ($r.Status -ne 201) { throw "create model $Provider/$ModelId failed: HTTP $($r.Status) $($r.Body)" }
  }
  function KeysOf([string]$Provider) { @((Json (Fetch "$base/api/admin/provider-keys?providerId=$Provider").Body)) }
  function KeyByName([string]$Provider, [string]$Name) { (KeysOf $Provider) | Where-Object { $_.name -eq $Name } }
  function Snapshot([string]$Provider) {
    ((KeysOf $Provider) | Sort-Object name | ForEach-Object { "$($_.name)=$($_.health)/$($_.failStreak)" }) -join ' '
  }

  # B1 换 Key：第 1 把坏的，第 2 把好的，客户端无感
  NewProvider 'pool' 'Key 池'
  NewKey 'pool' 'k1-bad' 'bad2-key' 0
  NewKey 'pool' 'k2-good' 'good-key-2' 1
  NewModel 'pool' 'm1'
  $r = Chat 'pool/m1'
  Check 'B1  第 1 把 Key 401 → 自动换第 2 把，客户端照样拿到 200 + 正常内容' ($r.Status -eq 200 -and (Json $r.Body).choices[0].message.content -eq '你好，我是假上游。')
  $k1 = KeyByName 'pool' 'k1-bad'
  $k2 = KeyByName 'pool' 'k2-good'
  Check 'B1b 坏 Key 被禁用，原因记为 CREDENTIAL' ($k1.health -eq 'DISABLED' -and $k1.disabledReason -eq 'CREDENTIAL' -and $k1.failStreak -ge 1) "health=$($k1.health) reason=$($k1.disabledReason) streak=$($k1.failStreak)"
  Check 'B1c 好 Key 仍是 HEALTHY（没被连坐）' ($k2.health -eq 'HEALTHY')
  $logP1 = if (Test-Path $log) { Get-Content $log -Raw } else { '' }
  Check 'B1d 日志写明 key#1 CREDENTIAL -> disabled，随后 key#2 ok' ($logP1 -match 'key#1 CREDENTIAL -> disabled' -and $logP1 -match 'key#2 ok')

  # B2 不误伤（最重要的一条）：坏请求必须原样返回，且所有 Key 的状态一字不动
  $before = Snapshot 'pool'
  $r = Post "$base/v1/chat/completions" '{"model":"pool/m1","messages":[]}'
  $after = Snapshot 'pool'
  Check 'B2  坏请求（messages 为空）→ 400 原样透传，且所有 Key 的健康状态一字未变' ($r.Status -eq 400 -and (Json $r.Body).error.code -eq 'empty_array' -and $before -eq $after) "before=[$before] after=[$after]"

  # B3 全灭：两把都坏，503 且逐条说清各自怎么挂的
  NewProvider 'dead' '全坏'
  NewKey 'dead' 'd1-401' 'bad-key-a' 0
  NewKey 'dead' 'd2-quota' 'quota-key' 1
  NewModel 'dead' 'm1'
  $r = Chat 'dead/m1'
  $j = Json $r.Body
  Check 'B3  两把 Key 全挂 → 503 all_keys_failed，逐条列出 CREDENTIAL 与 QUOTA' ($r.Status -eq 503 -and $j.error.code -eq 'all_keys_failed' -and @($j.error.details).Count -eq 2 -and $r.Body -match 'CREDENTIAL' -and $r.Body -match 'QUOTA')

  # B4 冷却：429 让这把 Key 凉 30 秒，且冷却期内不再被选
  NewProvider 'rl' '限流'
  NewKey 'rl' 'r1-limit' 'ratelimit-key' 0
  NewKey 'rl' 'r2-good' 'good-key-3' 1
  NewModel 'rl' 'm1'
  $r = Chat 'rl/m1'
  $r1 = KeyByName 'rl' 'r1-limit'
  $cd = if ($r1.disabledUntil) { [int64](($r1.disabledUntil - [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()) / 1000) } else { -1 }
  Check 'B4  429 → 降级 + 约 30 秒冷却，这一轮自动换 Key 成功' ($r.Status -eq 200 -and $r1.health -eq 'DEGRADED' -and $cd -ge 25 -and $cd -le 35) "health=$($r1.health) cooldown=${cd}s"
  $streakBefore = $r1.failStreak
  $r = Chat 'rl/m1'
  $r1b = KeyByName 'rl' 'r1-limit'
  Check 'B4b 冷却期内不会再试它（failStreak 没涨）' ($r.Status -eq 200 -and $r1b.failStreak -eq $streakBefore) "streak=$($r1b.failStreak)/$streakBefore"

  # B5 上游 5xx：换 Key 重试，坏的那把只降级不禁用
  NewProvider 'flaky' '上游 5xx'
  NewKey 'flaky' 'f1-500' 'server-key' 0
  NewKey 'flaky' 'f2-good' 'good-key-4' 1
  NewModel 'flaky' 'm1'
  $r = Chat 'flaky/m1'
  $f1 = KeyByName 'flaky' 'f1-500'
  Check 'B5  上游 500 → 换 Key 重试成功，那把只降级（DEGRADED）不禁用' ($r.Status -eq 200 -and $f1.health -eq 'DEGRADED' -and $f1.failStreak -ge 1) "health=$($f1.health) streak=$($f1.failStreak)"

  # B6 粘性：同一会话连发 12 次，应该只落在同一把 Key 上（prompt cache 才命中，钱才省得下来）
  NewProvider 'sticky' '粘性'
  NewKey 'sticky' 's1' 'good-key-5' 0
  NewKey 'sticky' 's2' 'good-key-6' 0
  NewModel 'sticky' 'm1'
  $lastStatus = 0
  foreach ($i in 1..12) {
    $r = Post "$base/v1/chat/completions" '{"model":"sticky/m1","user":"session-42","messages":[{"role":"user","content":"hi"}]}'
    $lastStatus = $r.Status
  }
  $logP1b = Get-Content $log -Raw
  $usedKeys = @([regex]::Matches($logP1b, 'key#(\d+) ok \([^)]*\) sticky/m1') | ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique)
  Check 'B6  同一会话连发 12 次 → 只用了一把 Key（粘性生效）' ($lastStatus -eq 200 -and $usedKeys.Count -eq 1) ("用过的 key# " + ($usedKeys -join ','))

  # B8 冷却到期 → HALF_OPEN 探活 → 恢复 HEALTHY（要真等 30 秒，用 -Slow 开启）
  if ($Slow) {
    NewProvider 'cool' '冷却恢复'
    NewKey 'cool' 'c1-once' 'quota-once-key' 0
    NewKey 'cool' 'c2-good' 'good-key-7' 1
    NewModel 'cool' 'm1'
    $r1 = Chat 'cool/m1'
    $c1 = KeyByName 'cool' 'c1-once'
    $cd = if ($c1.disabledUntil) { [int64](($c1.disabledUntil - [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()) / 1000) } else { -1 }
    Check 'B8a 第一次 402 → 该 Key 被禁用（冷却中），请求改由第 2 把完成' ($r1.Status -eq 200 -and $c1.health -eq 'DISABLED' -and $cd -ge 25) "health=$($c1.health) cooldown=${cd}s"
    Write-Host '  …… 等 31 秒让冷却过期（-Slow）' -ForegroundColor DarkGray
    Start-Sleep -Seconds 31
    # 必须换一个会话：上一个会话还粘在健康的 c2 上（粘性优先于探活），不会回头看 c1。
    $r2 = Post "$base/v1/chat/completions" '{"model":"cool/m1","user":"probe-session","messages":[{"role":"user","content":"hi"}]}'
    $c1b = KeyByName 'cool' 'c1-once'
    $logSlow = Get-Content $log -Raw
    Check 'B8b 冷却到期 → 半开探活成功 → 回到 HEALTHY，失败计数清零' ($r2.Status -eq 200 -and $c1b.health -eq 'HEALTHY' -and $c1b.failStreak -eq 0 -and $logSlow -match 'cooldown expired -> HALF_OPEN probe') "health=$($c1b.health) streak=$($c1b.failStreak)"
  } else {
    Check 'B8  冷却到期的 HALF_OPEN 探活（需要等 30 秒，加 -Slow 才跑）' $true '(skipped)'
  }

  # ================= P2：路由组 + 跨模型降级 =================
  $r = Post "$base/api/admin/models" '{"providerId":"mock","modelId":"gone-model","displayName":"上游已下线"}'
  $r = Post "$base/api/admin/models" '{"providerId":"mock","modelId":"no-tools","displayName":"不支持工具","supportsTools":false}'

  # C1 首选能用 → 不许出现降级标记（否则等于天天误报）
  $r = Post "$base/api/admin/routing-groups" '{"id":"ok","description":"首选可用","members":["mock/m1","mock/gone-model"]}'
  Check 'C1a 建路由组 ok = [mock/m1, mock/gone-model] → 201' ($r.Status -eq 201) $r.Body
  $r = Chat 'group/ok'
  Check 'C1b 首选能用的组 → 200，且不带 X-Fallback 头' ($r.Status -eq 200 -and $null -eq (Header $r 'X-Fallback') -and (Json $r.Body).choices[0].message.content -eq '你好，我是假上游。')

  # C2 首选模型在上游没了 → 自动降到下一个成员，并且说得出为什么
  $r = Post "$base/api/admin/routing-groups" '{"id":"fb","description":"首选已下线","members":["mock/gone-model","mock/m1"]}'
  $r = Chat 'group/fb'
  $j = Json $r.Body
  Check 'C2a 首选 MODEL_GONE → 200 降级成功，X-Fallback: 1' ($r.Status -eq 200 -and (Header $r 'X-Fallback') -eq '1')
  Check 'C2b X-Fallback-Reason 是 model_gone' ((Header $r 'X-Fallback-Reason') -eq 'model_gone') (Header $r 'X-Fallback-Reason')
  Check 'C2c X-Fallback-Chain 摊开了整条链' ((Header $r 'X-Fallback-Chain') -eq 'mock/gone-model > mock/m1') (Header $r 'X-Fallback-Chain')
  Check 'C2d 响应里的 model = 实际使用的模型（不是请求的那个）' ($j.model -eq 'mock/m1') $j.model
  $logP2 = Get-Content $log -Raw
  Check 'C2e 日志记了「标记不可用」并说明换候选' ($logP2 -match 'mock/gone-model marked unavailable' -and $logP2 -match 'fallback mock/gone-model -> mock/m1')
  $gone = ((Json (Fetch "$base/api/admin/models?providerId=mock").Body) | Where-Object { $_.id -eq 'mock/gone-model' })
  Check 'C2f 该模型已被标记为不可用（持久化到库）' ($gone.available -eq $false)

  # C3 组里唯一的成员不可用 → 503 + 原因，而不是含糊的 500
  $r = Post "$base/api/admin/routing-groups" '{"id":"onlygone","members":["mock/gone-model"]}'
  $r = Chat 'group/onlygone'
  $j = Json $r.Body
  Check 'C3  成员全不可用 → 503 no_usable_candidate，并说明是 unavailable' ($r.Status -eq 503 -and $j.error.code -eq 'no_usable_candidate' -and $r.Body -match 'unavailable')

  # C4 闸门：不支持工具调用的模型不许降到这里
  $r = Post "$base/api/admin/routing-groups" '{"id":"tguard","requireTools":true,"members":["mock/m1","mock/no-tools"]}'
  $r = Chat 'group/tguard'
  $logP2b = Get-Content $log -Raw
  Check 'C4a 带 requireTools 的组 → 200 走首选，且链里只有 1 个候选（no-tools 被闸门挡掉）' ($r.Status -eq 200 -and $logP2b -match 'group tguard -> \[mock/m1\] \(skipped: 1\)')
  $r = Post "$base/api/admin/routing-groups" '{"id":"tdead","requireTools":true,"members":["mock/no-tools"]}'
  $r = Chat 'group/tdead'
  Check 'C4b 唯一成员不支持工具 → 503 no_usable_candidate，原因是 guard: tools' ($r.Status -eq 503 -and $r.Body -match 'guard: model does not support tool')

  # C5 组名写错 → 404，别当 500
  $r = Chat 'group/nope'
  Check 'C5  组不存在 → 404 group_not_found' ($r.Status -eq 404 -and (Json $r.Body).error.code -eq 'group_not_found')

  # ================= P3：用量与成本 =================
  $r = Post "$base/api/admin/models" '{"providerId":"mock","modelId":"priced","displayName":"带单价","inputPrice":1.0,"outputPrice":2.0,"cacheReadPrice":0.5}'
  Check 'D0  建带单价的模型（输入 1 / 输出 2 / 缓存 0.5，每百万 token）' ($r.Status -eq 201) $r.Body
  $r = Post "$base/api/admin/models" '{"providerId":"mock","modelId":"no-usage","displayName":"不返 usage"}'

  # 先让此前攒下的台账落库，再清空，让统计只反映本轮（清理是手动动作，永不自动）
  Start-Sleep -Milliseconds 1300
  $purge = "$base/api/admin/usage?before=$([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())"
  $null = $http.SendAsync((New-Req 'DELETE' $purge $null @{})).GetAwaiter().GetResult()

  $r = Chat 'mock/priced'
  $s = Chat 'mock/priced' 'hi' -Stream
  $r2 = Chat 'mock/no-usage'
  Start-Sleep -Milliseconds 1800   # 台账异步批量落库，等一次 flush

  $rows = Json (Fetch "$base/api/admin/usage/recent?limit=50").Body
  $plain = @($rows | Where-Object { $_.modelActual -eq 'mock/priced' -and -not $_.stream })[0]
  $streamed = @($rows | Where-Object { $_.modelActual -eq 'mock/priced' -and $_.stream })[0]
  $guessed = @($rows | Where-Object { $_.modelActual -eq 'mock/no-usage' })[0]

  Check 'D1  非流式：上游 usage 精确记账（7 进 / 9 出，未标记估算）' ($plain.promptTokens -eq 7 -and $plain.completionTokens -eq 9 -and $plain.estimated -eq $false) "p=$($plain.promptTokens) c=$($plain.completionTokens) est=$($plain.estimated)"
  Check 'D2  成本按单价算对：7×1 + 9×2 = 25 微美元' ([math]::Abs([double]$plain.cost - 0.000025) -lt 1e-12) $plain.cost
  Check 'D3  流式：纯 usage 帧不转发给客户端（客户端仍以 [DONE] 收尾）' ($s.Text -notmatch '"choices":\[\]' -and $s.Text -match '\[DONE\]')
  Check 'D4  流式：include_usage 生效（11 进 / 7 出 / 3 命中缓存，未标记估算）' ($streamed.promptTokens -eq 11 -and $streamed.completionTokens -eq 7 -and $streamed.cachedTokens -eq 3 -and $streamed.estimated -eq $false) "p=$($streamed.promptTokens) c=$($streamed.completionTokens) cached=$($streamed.cachedTokens)"
  Check 'D5  流式成本：8×1 + 3×0.5 + 7×2 = 23.5 微美元' ([math]::Abs([double]$streamed.cost - 0.0000235) -lt 1e-12) $streamed.cost
  Check 'D6  上游不给 usage → 估算并标记 estimated=true' ($guessed.estimated -eq $true -and $guessed.totalTokens -gt 0) "total=$($guessed.totalTokens) est=$($guessed.estimated)"
  Check 'D7  流式记了首 token 延迟（ttft）' ($null -ne $streamed.ttftMs -and $streamed.ttftMs -ge 0) $streamed.ttftMs

  $sum = Json (Fetch "$base/api/admin/usage/summary?days=1").Body
  Check 'D8  汇总：请求数、总花费、按模型分组、按日序列都有数据' ($sum.totals.requests -ge 3 -and [double]$sum.totals.cost -gt 0 -and @($sum.byModel).Count -ge 2 -and @($sum.series).Count -ge 1) "req=$($sum.totals.requests) cost=$($sum.totals.cost) models=$(@($sum.byModel).Count)"
  Check 'D9  台账记了调用方与路由（本机匿名 = local / 请求模型 / 实际模型）' ($plain.subject -eq 'local' -and $plain.route -eq 'mock/priced' -and $plain.modelActual -eq 'mock/priced') "subject=$($plain.subject) route=$($plain.route)"

  # ================= P3：管理台 / 客户端中断记账 / 并发不丢 =================
  $ui = Fetch "$base/admin/"
  Check 'E1  /admin/ 返回管理台页面（text/html，含 #app 挂载点）' ($ui.Status -eq 200 -and $ui.Body -match 'id="app"') "HTTP $($ui.Status)"
  $asset = [regex]::Match($ui.Body, '/admin/assets/([^"]+\.js)').Groups[1].Value
  $js = Fetch "$base/admin/assets/$asset"
  Check 'E2  页面引用的 JS 产物能取到（静态资源确实打进 jar 了）' ($js.Status -eq 200 -and $js.Body.Length -gt 50000) "$asset $($js.Body.Length) 字节"
  $idx = Fetch "$base/admin/index.html"
  Check 'E3  /admin/index.html 直接可访问（README 里的兜底路径）' ($idx.Status -eq 200 -and $idx.Body -match 'id="app"')

  # 客户端中途断开也要留记录（否则「有多少请求白烧了 token」永远查不出来）
  $null = StreamAbort "$base/v1/chat/completions" '{"model":"mock/priced","messages":[{"role":"user","content":"hi"}],"stream":true}'
  Start-Sleep -Milliseconds 1700
  $aborted = @((Json (Fetch "$base/api/admin/usage/recent?limit=50").Body) | Where-Object { $_.clientAborted -eq $true }) | Select-Object -First 1
  Check 'E4  客户端中断（RST）也记了一笔：client_aborted=true 且 token 不为空' ($null -ne $aborted -and $aborted.totalTokens -gt 0) "tokens=$($aborted.totalTokens) est=$($aborted.estimated)"

  # 并发不丢账：30 个并发请求 → 台账条数必须一条不差
  Start-Sleep -Milliseconds 1300
  $purge2 = "$base/api/admin/usage?before=$([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())"
  $null = $http.SendAsync((New-Req 'DELETE' $purge2 $null @{})).GetAwaiter().GetResult()
  $burst = '{"model":"mock/priced","messages":[{"role":"user","content":"并发"}]}'
  $tasks = [System.Collections.Generic.List[object]]::new()
  foreach ($i in 1..30) { $tasks.Add($http.SendAsync((New-Req POST "$base/v1/chat/completions" $burst @{}))) }
  try { [void][System.Threading.Tasks.Task]::WaitAll($tasks.ToArray()) } catch { }
  $okCount = @($tasks | Where-Object { $_.Status -eq 'RanToCompletion' -and [int]$_.Result.StatusCode -eq 200 }).Count
  Start-Sleep -Milliseconds 2500
  $after = Json (Fetch "$base/api/admin/usage/summary?days=1").Body
  Check 'E5  30 个并发请求全部 200，且台账条数一条不差' ($okCount -eq 30 -and [int]$after.totals.requests -eq 30) "200=$okCount 台账=$($after.totals.requests)"

  # 托盘：有桌面就出图标，没桌面就安静跳过——两种都算通过
  $tray = Get-Content $log -Raw
  Check 'E6  托盘初始化有明确结论（ready 或 skipped），不会静默失败' ($tray -match 'tray icon ready|tray skipped|tray disabled')

  # 实时活动（管理台流向图的数据源）：在途 + 最近
  $act = Json (Fetch "$base/api/admin/activity?limit=5").Body
  $lastDone = @($act.recent)[0]
  Check 'E7  活动接口：最近请求带 Key 名与 hint、模型、耗时与成败' ($null -ne $lastDone -and $lastDone.keyName -and $lastDone.keyHint -and $lastDone.model -and $lastDone.latencyMs -gt 0 -and $lastDone.ok) "key=$($lastDone.keyName)/$($lastDone.keyHint) model=$($lastDone.model) ms=$($lastDone.latencyMs)"
  Check 'E8  活动接口：没有残留的在途请求（收尾干净，动画不会卡住一条线）' (@($act.inFlight).Count -eq 0) "inFlight=$(@($act.inFlight).Count)"

  # B7 状态落库：重启后禁用的 Key 必须还是禁用（否则重启即「全部复活」，把问题掩盖掉）
  $disabledBefore = (KeyByName 'pool' 'k1-bad').health
  Stop-Process -Id $appProc.Id -Force -ErrorAction SilentlyContinue
  Start-Sleep -Milliseconds 800
  $appProc = Start-Process -FilePath $java -ArgumentList @('-jar', "`"$JarPath`"") -WorkingDirectory $root -PassThru -WindowStyle Hidden
  $up = $false
  foreach ($i in 1..60) { Start-Sleep -Milliseconds 500; try { if ((Fetch "$base/v1/models").Status -eq 200) { $up = $true; break } } catch { } }
  $disabledAfter = (KeyByName 'pool' 'k1-bad').health
  Check 'B7  重启后禁用的 Key 仍是 DISABLED（状态在库里，不是内存态）' ($up -and $disabledBefore -eq 'DISABLED' -and $disabledAfter -eq 'DISABLED') "before=$disabledBefore after=$disabledAfter"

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
