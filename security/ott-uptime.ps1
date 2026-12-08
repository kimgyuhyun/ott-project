param([switch]$Test, [switch]$SelfTest)
# ============================================================================
# ott-uptime.ps1 — 사이트 다운/복구 감지 → Discord 알림 + 포트 포워딩 끊김 자동 복구 (1분 주기 로컬 모니터)
# ----------------------------------------------------------------------------
# 점검 대상: https://localhost/ (nginx→frontend→backend, 자체 인증서 무시)
#   * 공개 URL은 공유기 헤어핀 때문에 호스트에서 못 닿아 오탐 → 로컬로 점검
# 알림: UP→DOWN, DOWN→UP 에 한 번씩. 다운이 이어지면 첫 알림 1시간 뒤, 그 뒤로 6시간마다 다시 알린다.
#   2026-12-01 10:55 부터 46시간 다운이 이어졌는데 알림은 처음 한 번뿐이라 묻혔다.
# 한계: 서버/인터넷이 통째로 다운되면 이 스크립트도 못 돌아 알림 불가
#       → 그 경우 대비 외부 모니터(UptimeRobot/healthchecks.io)는 백스톱으로 유지
#
# 자동 복구 — 대상 증상: "컨테이너는 떠 있는데 호스트 443 에 연결 자체가 안 된다(code=0)".
#   2026-12-01 10:52 Docker 엔진이 죽었다 다시 뜬 뒤, 컨테이너는 전부 running 이었고 ott-nginx 도
#   정상 기동했는데 46시간 동안 nginx 접근 로그가 0건이었다. 호스트 443 → 컨테이너 포트 포워딩이
#   끊긴 채 남은 것이고, 12-03 재부팅으로 풀렸다. 9/10, 9/16, 10/14, 11/12 의 code=0 장기 다운도
#   같은 모양이고, 10/14·11/12 는 Docker 재시작 시각에 풀렸다.
#
#   판정: code=0 이 10분 넘게 이어짐 + Docker 엔진 응답 + ott-nginx running + nginx 가 뜬 지 10분 넘음
#         + 배포 중 아님(CD 러너의 Runner.Worker 프로세스, 손으로 돌린 deploy*.ps1).
#         502 같은 HTTP 응답은 nginx 는 살아 있다는 뜻이라 대상이 아니다. 백엔드·DB 상태로 nginx 나
#         Docker 를 재시작하지 않는다 — 의존성 장애가 재시작 루프로 번진다(PLATFORM 9절).
#   1단계: docker restart ott-nginx. 컨테이너를 다시 만들지 않고 같은 정의로 재시작한다. 재생성은
#          배포 진입점(deploy-rolling.ps1)의 컴포즈 파일 세트가 있어야 해서 여기서 손으로 조합하지
#          않는다(PLATFORM 8절). 이것만으로 포워딩이 되살아나는지는 확인되지 않았다 — 복구 알림에
#          어떤 조치 뒤에 풀렸는지 적으므로, 실제 사례가 쌓이면 판단한다.
#   2단계: 1단계 10분 뒤에도 같으면 docker desktop restart. 컨테이너는 restart: unless-stopped 로
#          다시 뜬다. 한 다운 동안 2단계까지만 하고, 그 뒤는 반복 알림만 간다(사람이 볼 차례).
#   폭주 방지: nginx 재시작 24시간 3회·직전 30분 안이면 생략(→ 2단계로), Docker 재시작 24시간 1회.
#   조치마다 Discord 로 알린다.
#
# 이 작업은 실행 시간 제한이 1분이다(OTT Uptime Monitor). 그래서 Docker 재시작은 --detach 로 걸고
# 끝을 기다리지 않으며, 상태 파일은 조치를 실행하기 "전에" 저장한다 — 시간 제한에 끊겨도 다음
# 회차가 같은 조치를 되풀이하지 않게.
#
# -SelfTest: 판정·분기(Step-Uptime)만 시나리오로 돌린다. curl·docker·Discord·상태 파일을 건드리지 않는다.
# ============================================================================
$ErrorActionPreference = 'Continue'
$base       = 'C:\solo-project\ott-project\security'
$log        = Join-Path $base 'uptime.log'
$state      = Join-Path $base 'uptime.state'
# 이름은 실도메인, 접속은 127.0.0.1 로 강제한다(--resolve). Host 헤더만 바꾸고
# https://localhost/ 로 붙던 예전 방식은 TLS 핸드셰이크 단계에서 끊긴다(실측 code=000):
# 헤더는 암호화 이후에 오는데 SNI 는 그 전에 나가고, nginx 는 모르는 SNI 를 끊기 때문이다.
# --resolve 는 SNI 와 Host 를 둘 다 실도메인으로 보내면서 접속만 로컬로 돌린다.
$domain     = 'laputa.kozow.com'
$target     = "https://$domain/"
$resolve    = "${domain}:443:127.0.0.1"
$timeout    = 10
$failThreshold = 2     # 연속 N회 실패해야 DOWN 처리(일시적 흔들림 무시)

$repeatFirstMin   = 60    # 다운 알림 뒤 첫 재알림
$repeatEveryMin   = 360   # 그 뒤 재알림 간격
$symptomMin       = 10    # code=0 이 이만큼 이어져야 자동 복구 대상
$settleMin        = 10    # nginx 가 (재)시작된 지, 또는 직전 조치 뒤 이만큼은 손대지 않는다
$nginxCooldownMin = 30
$nginxDailyMax    = 3
$dockerDailyMax   = 1
if (-not (Test-Path $base)) { New-Item -ItemType Directory -Path $base -Force | Out-Null }
function Log($m){ Add-Content -Path $log -Value ("$(Get-Date -Format o)  $m") -Encoding utf8; Write-Output $m }

# 디스코드 웹훅(워치독과 동일 파일 사용). 한글 깨짐 방지 위해 UTF-8 바이트로 전송.
function Send-DiscordAlert($content){
  try {
    $whFile = Join-Path $base 'discord-webhook.txt'
    if (-not (Test-Path $whFile)) { return }
    $url = ([regex]::Match((Get-Content $whFile -Raw), 'https://\S+')).Value
    if (-not $url) { return }
    if ($content.Length -gt 1800) { $content = $content.Substring(0,1800) }
    $json  = @{ content = $content } | ConvertTo-Json
    $bytes = [System.Text.Encoding]::UTF8.GetBytes($json)
    Invoke-RestMethod -Uri $url -Method Post -ContentType 'application/json; charset=utf-8' -Body $bytes -TimeoutSec 10 | Out-Null
  } catch { Log "discord send failed: $($_.Exception.Message)" }
}

# --- 상태 ------------------------------------------------------------------
# uptime.state 는 JSON 이다. 예전 형식 "STATUS FAILCOUNT" 한 줄도 읽는다.
# 시각은 전부 ISO 8601 문자열로 둔다(ConvertFrom-Json 이 PS 5.1 에서 날짜로 바꾸지 않는다).
function New-UptimeState {
  [pscustomobject]@{ Status = 'UP'; Fail = 0; DownSince = $null; ConnFailSince = $null
                     LastAlertAt = $null; AlertCount = 0; Stage = 0; StageAt = $null
                     LastRecoveryNote = $null; Actions = @() }
}
function Read-UptimeState($path) {
  $s = New-UptimeState
  if (-not (Test-Path $path)) { return $s }
  $raw = "$(Get-Content $path -Raw)".Trim()
  if (-not $raw) { return $s }
  if ($raw.StartsWith('{')) {
    try { $j = $raw | ConvertFrom-Json } catch { return $s }
    foreach ($p in $s.PSObject.Properties.Name) { if ($j.PSObject.Properties[$p]) { $s.$p = $j.$p } }
    $s.Actions = @($s.Actions | Where-Object { $_ })
  } else {
    $parts = $raw -split '\s+'
    if ($parts[0]) { $s.Status = $parts[0] }
    if ($parts.Count -ge 2) { $s.Fail = [int]$parts[1] }
  }
  $s
}
function Save-UptimeState($path, $s) {
  Set-Content -Path $path -Value ($s | ConvertTo-Json -Depth 4 -Compress) -Encoding UTF8   # LastRecoveryNote 가 한글
}

function Format-Span([timespan]$t) {
  if ($t.TotalHours -ge 1) { '{0}시간 {1}분' -f [math]::Floor($t.TotalHours), $t.Minutes } else { '{0}분' -f [math]::Floor($t.TotalMinutes) }
}
$actionNames = @{ 'restart-nginx' = 'ott-nginx 재시작'; 'restart-docker' = 'Docker Desktop 재시작' }
# 이번 다운 동안 한 조치. 알림 문구에 붙인다.
function Get-EpisodeText($s) {
  if (-not $s.DownSince) { return '' }
  $since = [datetime]$s.DownSince
  $done  = @($s.Actions | Where-Object { [datetime]$_.At -ge $since } | ForEach-Object { $actionNames[$_.Kind] })
  $text  = ''
  if ($done.Count -gt 0) { $text += "`n자동 복구 조치: " + ($done -join ' → ') }
  if ($s.LastRecoveryNote) { $text += "`n자동 복구 상태: $($s.LastRecoveryNote)" }
  $text
}

# --- 자동 복구 판정 -----------------------------------------------------------
# $s 는 이번 점검을 반영한 상태, $probe 는 code=0 일 때 모은 값
# (DockerOk, NginxRunning, NginxStartedAt, DeployRunning). 할 조치가 없으면 Action=$null 과 이유.
function Get-RecoveryAction($s, [datetime]$now, $probe) {
  $none = { param($why) [pscustomobject]@{ Action = $null; Why = $why } }
  $symptom = ($now - [datetime]$s.ConnFailSince).TotalMinutes
  if ($symptom -lt $symptomMin) { return (& $none ("연결 실패 {0:N0}분째 — {1}분 기다림" -f $symptom, $symptomMin)) }
  if ($s.Stage -ge 2)           { return (& $none 'Docker Desktop 재시작까지 했다 — 더 자동으로 하지 않음, 직접 확인 필요') }
  if ($probe.DeployRunning)     { return (& $none '배포 중이라 보류') }
  if (-not $probe.DockerOk)     { return (& $none 'Docker 엔진이 응답하지 않음 — 이 증상이 아니라 보류') }
  if (-not $probe.NginxRunning) { return (& $none 'ott-nginx 가 실행 중이 아님 — 이 증상이 아니라 보류') }
  if ($probe.NginxStartedAt -and ($now - $probe.NginxStartedAt).TotalMinutes -lt $settleMin) {
    return (& $none ("ott-nginx 가 {0:N0}분 전에 시작됨 — 기다림" -f ($now - $probe.NginxStartedAt).TotalMinutes))
  }
  if ($s.StageAt -and ($now - [datetime]$s.StageAt).TotalMinutes -lt $settleMin) { return (& $none '직전 조치 뒤 기다리는 중') }

  $day = @($s.Actions | Where-Object { ($now - [datetime]$_.At).TotalHours -lt 24 })
  if ($s.Stage -eq 0) {
    $ng   = @($day | Where-Object { $_.Kind -eq 'restart-nginx' })
    $last = $ng | ForEach-Object { [datetime]$_.At } | Sort-Object | Select-Object -Last 1
    $recent = $last -and ($now - $last).TotalMinutes -lt $nginxCooldownMin
    if ($ng.Count -lt $nginxDailyMax -and -not $recent) { return [pscustomobject]@{ Action = 'restart-nginx'; Why = '' } }
    # nginx 재시작이 막혔으면(하루 상한, 또는 30분 안에 했는데 또 끊김 = 효과가 오래가지 않음) 2단계로 간다.
  }
  $dk = @($day | Where-Object { $_.Kind -eq 'restart-docker' })
  if ($dk.Count -ge $dockerDailyMax) { return (& $none "Docker Desktop 재시작 24시간 상한(${dockerDailyMax}회) — 직접 확인 필요") }
  [pscustomobject]@{ Action = 'restart-docker'; Why = '' }
}

# --- 한 번의 점검 결과 → 다음 상태·알림·조치 (부수효과 없음, -SelfTest 가 이것만 돌린다) -------
function Step-Uptime($prev, [datetime]$now, [int]$code, $probe) {
  $s = $prev.PSObject.Copy()
  $s.Actions = @($prev.Actions | Where-Object { $_ -and ($now - [datetime]$_.At).TotalDays -lt 7 })
  $alerts = @(); $notes = @(); $action = $null
  $stamp = $now.ToString('yyyy-MM-dd HH:mm:ss')
  $ok = ($code -ge 200 -and $code -lt 400)

  if ($ok) {
    if ($prev.Status -eq 'DOWN') {
      $dur = if ($prev.DownSince) { Format-Span ($now - [datetime]$prev.DownSince) } else { '알 수 없음' }
      $alerts += ":green_circle: **사이트 복구됨** — 정상 응답(HTTP $code)`n시각: $stamp`n다운 지속: $dur$(Get-EpisodeText $prev)"
      $notes  += "RECOVERED (code=$code, down $dur, stage=$($prev.Stage))"
    } else { $notes += "OK (code=$code)" }
    $s.Status = 'UP'; $s.Fail = 0; $s.DownSince = $null; $s.ConnFailSince = $null; $s.LastAlertAt = $null
    $s.AlertCount = 0; $s.Stage = 0; $s.StageAt = $null; $s.LastRecoveryNote = $null
    return [pscustomobject]@{ State = $s; Alerts = $alerts; Notes = $notes; Action = $null }
  }

  $s.Fail = $prev.Fail + 1
  if (-not $s.DownSince) { $s.DownSince = $now.ToString('o') }
  if ($code -eq 0) { if (-not $s.ConnFailSince) { $s.ConnFailSince = $now.ToString('o') } } else { $s.ConnFailSince = $null }

  if ($prev.Status -ne 'DOWN') {
    if ($s.Fail -lt $failThreshold) {
      $s.Status = 'UP'
      $notes += "fail $($s.Fail)/$failThreshold (code=$code) — 아직 알림 보류"
      return [pscustomobject]@{ State = $s; Alerts = $alerts; Notes = $notes; Action = $null }
    }
    $s.Status = 'DOWN'; $s.LastAlertAt = $now.ToString('o'); $s.AlertCount = 1
    $alerts += ":red_circle: **사이트 다운 감지** — 응답 실패(HTTP $code, 연속 $($s.Fail)회)`n시각: $stamp`n컨테이너/워치독 상태 확인 필요."
    $notes  += "DOWN alerted (code=$code, fail=$($s.Fail))"
  } else {
    if (-not $s.LastAlertAt) { $s.LastAlertAt = $now.ToString('o'); $s.AlertCount = 1 }   # 예전 형식 상태에서 넘어온 경우
    $gap = if ($s.AlertCount -le 1) { $repeatFirstMin } else { $repeatEveryMin }
    if (($now - [datetime]$s.LastAlertAt).TotalMinutes -ge $gap) {
      $s.LastAlertAt = $now.ToString('o'); $s.AlertCount = $s.AlertCount + 1
      $alerts += ":red_circle: **사이트 여전히 다운** — $(Format-Span ($now - [datetime]$s.DownSince))째(HTTP $code, $($s.AlertCount)번째 알림)`n시각: $stamp$(Get-EpisodeText $s)"
      $notes  += "still DOWN, repeat alert #$($s.AlertCount) (code=$code, fail=$($s.Fail))"
    } else { $notes += "still DOWN (code=$code, fail=$($s.Fail))" }
  }

  if ($code -eq 0) {
    $r = Get-RecoveryAction $s $now $probe
    if ($r.Action) {
      $action = $r.Action
      $s.Stage = if ($action -eq 'restart-nginx') { 1 } else { 2 }
      $s.StageAt = $now.ToString('o'); $s.LastRecoveryNote = $null
      $s.Actions = @($s.Actions) + [pscustomobject]@{ Kind = $action; At = $now.ToString('o') }
      $notes += "recovery: $action"
    } else {
      $s.LastRecoveryNote = $r.Why
      $notes += "recovery: none ($($r.Why))"
    }
  }
  [pscustomobject]@{ State = $s; Alerts = $alerts; Notes = $notes; Action = $action }
}

# --- 실제 환경에서 값 모으기·조치 실행 ---------------------------------------
function Get-Probe {
  $p = [pscustomobject]@{ DockerOk = $false; NginxRunning = $false; NginxStartedAt = $null; DeployRunning = $false }
  $null = & docker version --format '{{.Server.Version}}' 2>$null
  $p.DockerOk = ($LASTEXITCODE -eq 0)
  if ($p.DockerOk) {
    $out = "$(& docker inspect -f '{{.State.Running}} {{.State.StartedAt}}' ott-nginx 2>$null)".Trim()
    if ($LASTEXITCODE -eq 0 -and $out) {
      $parts = $out -split ' '
      $p.NginxRunning = ($parts[0] -eq 'true')
      # docker 는 초 아래를 9자리로 준다. .NET 은 7자리까지만 읽으므로 잘라낸다.
      try { $p.NginxStartedAt = [datetime]::Parse(($parts[1] -replace '(\.\d{7})\d+', '$1')) } catch { }
    }
  }
  # CD 는 다른 계정(러너 서비스)으로 돌아 명령줄은 안 보이지만 Runner.Worker 프로세스는 보인다 —
  # 이 러너의 작업은 배포뿐이다. 손으로 돌린 배포는 이 계정의 powershell 명령줄로 잡는다.
  $worker = @(Get-Process -Name 'Runner.Worker' -ErrorAction SilentlyContinue).Count -gt 0
  $manual = @(Get-CimInstance Win32_Process -Filter "Name='powershell.exe' OR Name='pwsh.exe'" -ErrorAction SilentlyContinue |
              Where-Object { $_.CommandLine -match '\bdeploy(-rolling)?\.ps1' }).Count -gt 0
  $p.DeployRunning = ($worker -or $manual)
  $p
}

function Invoke-Recovery($action, $s) {
  $mins = [math]::Floor(((Get-Date) - [datetime]$s.ConnFailSince).TotalMinutes)
  if ($action -eq 'restart-nginx') {
    $out = "$(& docker restart -t 10 ott-nginx 2>&1)".Trim(); $rc = $LASTEXITCODE
    Log "recovery restart-nginx exit=$rc $out"
    Send-DiscordAlert (":wrench: **자동 복구 1단계: ott-nginx 재시작** (exit $rc)`n443 연결 실패가 ${mins}분째인데 컨테이너는 실행 중이다 — 포트 포워딩 끊김으로 본다.`n효과는 다음 점검에서 확인한다. 안 풀리면 10분 뒤 Docker Desktop 재시작으로 넘어간다(24시간 ${dockerDailyMax}회 한도).")
  } elseif ($action -eq 'restart-docker') {
    $out = "$(& docker desktop restart --detach 2>&1)".Trim(); $rc = $LASTEXITCODE
    Log "recovery restart-docker exit=$rc $out"
    Send-DiscordAlert (":wrench: **자동 복구 2단계: Docker Desktop 재시작** (exit $rc)`n443 연결 실패가 ${mins}분째 이어진다. 컨테이너는 restart: unless-stopped 로 다시 뜨며 몇 분 걸린다.`n이번 다운에서 자동 조치는 여기까지다.")
  }
}

# --- 판정 로직 시나리오 시험 ---------------------------------------------------
function Invoke-SelfTest {
  $t0 = [datetime]'2026-12-01T11:00:00'
  $probeOk = [pscustomobject]@{ DockerOk = $true; NginxRunning = $true; NginxStartedAt = $t0.AddHours(-5); DeployRunning = $false }
  function St($h) { $s = New-UptimeState; foreach ($k in $h.Keys) { $s.$k = $h[$k] }; $s }
  function P($h)  { $p = $probeOk.PSObject.Copy(); foreach ($k in $h.Keys) { $p.$k = $h[$k] }; $p }
  function Ago($m) { $t0.AddMinutes(-$m).ToString('o') }
  $down = @{ Status = 'DOWN'; Fail = 30; DownSince = (Ago 30); ConnFailSince = (Ago 30); LastAlertAt = (Ago 28); AlertCount = 1 }
  function Down($extra) { $h = $down.Clone(); foreach ($k in $extra.Keys) { $h[$k] = $extra[$k] }; St $h }

  # 각 행: 이름, 이전 상태, 응답 코드, probe, 기대 조치, 기대 알림 수, 알림·로그에 있어야 할 문구(선택)
  $cases = @(
    @('정상 응답은 알림 없음',                      (St @{}),                                            200, $null,   $null,            0, $null),
    @('첫 실패는 보류',                              (St @{}),                                            0,   $probeOk, $null,            0, $null),
    @('연속 2회 실패에 다운 알림',                   (St @{ Fail = 1; DownSince = (Ago 1); ConnFailSince = (Ago 1) }), 0, $probeOk, $null, 1, '다운 감지'),
    @('다운 59분: 재알림 없음',                      (Down @{ LastAlertAt = (Ago 59) }),                  502, $null,   $null,            0, $null),
    @('다운 60분: 첫 재알림',                        (Down @{ LastAlertAt = (Ago 60) }),                  502, $null,   $null,            1, '여전히 다운'),
    @('재알림 뒤 5시간: 없음',                       (Down @{ LastAlertAt = (Ago 300); AlertCount = 2 }), 502, $null,   $null,            0, $null),
    @('재알림 뒤 6시간: 다시 알림',                  (Down @{ LastAlertAt = (Ago 360); AlertCount = 2 }), 502, $null,   $null,            1, '3번째'),
    @('HTTP 502 는 자동 복구 대상 아님',             (Down @{ ConnFailSince = $null }),                   502, $null,   $null,            0, $null),
    @('연결 실패 9분: 아직 조치 없음',               (Down @{ ConnFailSince = (Ago 9) }),                 0,   $probeOk, $null,            0, $null),
    @('연결 실패 10분: nginx 재시작',                (Down @{ ConnFailSince = (Ago 10) }),                0,   $probeOk, 'restart-nginx',  0, $null),
    @('배포 중이면 보류',                            (Down @{}),                                          0,   (P @{ DeployRunning = $true }), $null, 0, $null),
    @('Docker 엔진 무응답이면 보류',                 (Down @{}),                                          0,   (P @{ DockerOk = $false }), $null, 0, $null),
    @('nginx 가 안 떠 있으면 보류',                  (Down @{}),                                          0,   (P @{ NginxRunning = $false }), $null, 0, $null),
    @('nginx 가 5분 전에 떴으면 보류',               (Down @{}),                                          0,   (P @{ NginxStartedAt = $t0.AddMinutes(-5) }), $null, 0, $null),
    @('1단계 9분 뒤: 기다림',                        (Down @{ Stage = 1; StageAt = (Ago 9); Actions = @([pscustomobject]@{ Kind = 'restart-nginx'; At = (Ago 9) }) }), 0, (P @{ NginxStartedAt = $t0.AddMinutes(-11) }), $null, 0, $null),
    @('1단계 11분 뒤에도 실패: Docker 재시작',       (Down @{ Stage = 1; StageAt = (Ago 11); Actions = @([pscustomobject]@{ Kind = 'restart-nginx'; At = (Ago 11) }) }), 0, (P @{ NginxStartedAt = $t0.AddMinutes(-11) }), 'restart-docker', 0, $null),
    @('Docker 재시작 24시간 상한이면 보류',          (Down @{ Stage = 1; StageAt = (Ago 11); Actions = @([pscustomobject]@{ Kind = 'restart-docker'; At = (Ago 600) }, [pscustomobject]@{ Kind = 'restart-nginx'; At = (Ago 11) }) }), 0, $probeOk, $null, 0, '상한(1회)'),
    @('nginx 재시작 하루 3회 찼으면 바로 Docker',    (Down @{ Actions = @((Ago 600), (Ago 400), (Ago 200) | ForEach-Object { [pscustomobject]@{ Kind = 'restart-nginx'; At = $_ } }) }), 0, $probeOk, 'restart-docker', 0, $null),
    @('nginx 재시작 20분 전이면 바로 Docker',        (Down @{ ConnFailSince = (Ago 10); DownSince = (Ago 10); Actions = @([pscustomobject]@{ Kind = 'restart-nginx'; At = (Ago 20) }) }), 0, $probeOk, 'restart-docker', 0, $null),
    @('2단계 뒤에는 더 조치하지 않음',               (Down @{ Stage = 2; StageAt = (Ago 120) }),           0,   $probeOk, $null,            0, $null),
    @('복구 알림에 한 조치를 적음',                  (Down @{ Stage = 1; StageAt = (Ago 5); Actions = @([pscustomobject]@{ Kind = 'restart-nginx'; At = (Ago 5) }) }), 200, $null, $null, 1, 'ott-nginx 재시작'),
    @('예전 형식 DOWN 상태: 즉시 재알림 없음',       (St @{ Status = 'DOWN'; Fail = 5 }),                 502, $null,   $null,            0, $null)
  )
  $failed = 0
  foreach ($c in $cases) {
    $r = Step-Uptime $c[1] $t0 $c[2] $c[3]
    $okAction = ($r.Action -eq $c[4])
    $okAlerts = (@($r.Alerts).Count -eq $c[5])
    $okText   = (-not $c[6]) -or (((@($r.Alerts) + @($r.Notes)) -join "`n") -like "*$($c[6])*")
    $pass = $okAction -and $okAlerts -and $okText
    if (-not $pass) { $failed++ }
    Write-Output ('{0}  {1}  -> action={2} alerts={3} | {4}' -f $(if ($pass) { 'PASS' } else { 'FAIL' }), $c[0], $r.Action, @($r.Alerts).Count, ($r.Notes -join '; '))
  }
  # 조치 이력이 상태 파일 JSON 을 거쳐도 남는지(원소 하나짜리 배열이 객체로 풀리는 PS 5.1 함정)
  $tmp = [System.IO.Path]::GetTempFileName()
  try {
    $r = Step-Uptime (Down @{ ConnFailSince = (Ago 10) }) $t0 0 $probeOk
    Save-UptimeState $tmp $r.State
    $back = Read-UptimeState $tmp
    $pass = (@($back.Actions).Count -eq 1 -and $back.Actions[0].Kind -eq 'restart-nginx' -and $back.Stage -eq 1)
    if (-not $pass) { $failed++ }
    Write-Output ('{0}  상태 파일 왕복 후 조치 이력 유지 -> actions={1} stage={2}' -f $(if ($pass) { 'PASS' } else { 'FAIL' }), @($back.Actions).Count, $back.Stage)
    $r = Step-Uptime (Down @{}) $t0 0 (P @{ DeployRunning = $true })
    Save-UptimeState $tmp $r.State
    $back = Read-UptimeState $tmp
    $pass = ($back.LastRecoveryNote -eq '배포 중이라 보류')
    if (-not $pass) { $failed++ }
    Write-Output ('{0}  상태 파일 왕복 후 한글 메모 유지 -> {1}' -f $(if ($pass) { 'PASS' } else { 'FAIL' }), $back.LastRecoveryNote)
    Set-Content -Path $tmp -Value 'DOWN 7' -Encoding ascii
    $legacy = Read-UptimeState $tmp
    $pass = ($legacy.Status -eq 'DOWN' -and $legacy.Fail -eq 7)
    if (-not $pass) { $failed++ }
    Write-Output ('{0}  예전 형식 "DOWN 7" 읽기 -> status={1} fail={2}' -f $(if ($pass) { 'PASS' } else { 'FAIL' }), $legacy.Status, $legacy.Fail)
  } finally { Remove-Item $tmp -Force -ErrorAction SilentlyContinue }
  Write-Output ("{0} failed" -f $failed)
  if ($failed -gt 0) { exit 1 } else { exit 0 }
}

if ($Test) { Send-DiscordAlert ':satellite_orbital: 업타임 모니터 테스트 — 정상 작동 중입니다.'; Log 'test sent'; exit 0 }
if ($SelfTest) { Invoke-SelfTest }

# --- 현재 상태 점검 (curl.exe: 자체서명/Host 헤더 처리 용이) ---
$code = 0
try {
  $out  = & curl.exe -s -o NUL -w '%{http_code}' -k --max-time $timeout --resolve $resolve $target 2>$null
  $code = [int]$out
} catch { $code = 0 }

$prev  = Read-UptimeState $state
$probe = if ($code -eq 0) { Get-Probe } else { $null }
$r     = Step-Uptime $prev (Get-Date) $code $probe
foreach ($n in $r.Notes) { Log $n }
# 조치보다 먼저 저장한다(머리말 참고 — 1분 시간 제한에 끊겨도 같은 조치를 되풀이하지 않게).
Save-UptimeState $state $r.State
foreach ($a in $r.Alerts) { Send-DiscordAlert $a }
if ($r.Action) { Invoke-Recovery $r.Action $r.State }
