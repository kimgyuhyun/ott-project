# ============================================================================
# ott-watchdog.ps1  —  컨테이너 재감염(XMRig 등) 탐지 & 자동 격리
# ----------------------------------------------------------------------------
# 2026-06-24 재감염 대응. 5분마다 스케줄 실행(또는 수동).
# 탐지 시: 해당 컨테이너 네트워크 분리 + 정지 + ALERT 기록(증거 보존 위해 rm 안 함).
#
# 탐지 항목(오탐 최소화 — 정상 정적자산/JVM 임시파일 제외):
#   1) 쓰기 가능 경로(/tmp,/dev/shm,/var/tmp)의 "대용량(>1MB) 파일" 또는 알려진 마이너 파일명
#      → 마이너 바이너리는 수 MB. 정상 앱은 이 경로에 대용량 실행물을 두지 않음.
#      (/app/public 은 read_only라 드롭 불가 → 스캔 제외. 정적 이미지의 exec 비트 오탐 방지)
#   2) IOC 프로세스명(xmrig/javae/minerd/cpuminer/kdevtmpfsi/kinsing/xRaPNJ 등) — docker top(호스트측)
#   3) /tmp 내 위장 점(.)폴더에 들어있는 파일(.ICEi-unix/javae 패턴)
# ============================================================================
# -Test: 디스코드 알림만 한 번 보내고 종료(웹훅 동작 확인용)
# -SelfTest: 컨테이너 다운, Redis 생존 및 디스크 경보 판정을 시나리오로 돌린다. docker·Discord·상태 파일을 건드리지 않는다.
param([switch]$Test, [switch]$SelfTest)
$ErrorActionPreference = 'Continue'
$base  = 'C:\solo-project\ott-project\security'
$log   = Join-Path $base 'watchdog.log'
$alert = Join-Path $base 'ALERT.txt'
if (-not $SelfTest -and -not (Test-Path $base)) { New-Item -ItemType Directory -Path $base -Force | Out-Null }
# Write-Host 여야 한다. Write-Output 이면 이 함수를 부른 함수의 "반환값"에 로그 줄이 섞인다.
# 2026-08-09: Invoke-ContainerFind 가 exec 실패를 걸러내고 return @() 를 해도, 그 직전 Log 가
# 뱉은 "EXEC FAILED ..." 문자열이 파이프라인에 남아 함수 반환값이 됐다. 호출부는 그걸 find 결과로
# 받아 HIDDEN_DIR_FILE 로 판정했고, 배포 중이던 멀쩡한 프론트가 격리돼 사이트가 내려갔다.
# 즉 전날의 종료코드 가드(4c609e5)는 이 한 줄 때문에 무력화돼 있었다.
function Log($m){ $line = "$(Get-Date -Format o)  $m"; Add-Content -Path $log -Value $line -Encoding utf8; Write-Host $line }

# 디스코드 발송은 ott-alert-relay.ps1 과 공유한다($base 와 Log 가 정의된 뒤에 읽어야 한다).
if (-not $SelfTest) { . (Join-Path $base 'alert-common.ps1') }

if ($Test) { Send-DiscordAlert ':white_check_mark: OTT 워치독 테스트 알림 — 이 메시지가 보이면 알림 설정 완료!'; Log 'test alert sent'; exit 0 }

# --- 컨테이너 다운 알림 판정 (부수효과 없음, -SelfTest 가 이것만 돌린다) -------------
# 재알림 간격은 ott-uptime.ps1 과 같다. 한 번만 알리면 묻힌다: ott-prometheus 가 2026-11-12 부터
# 8일, 2026-12-17 부터 41시간 꺼져 있었고, 그동안 Prometheus 경보가 하나도 나가지 않았다.
$repeatFirstMin = 60    # 다운 알림 뒤 첫 재알림
$repeatEveryMin = 360   # 그 뒤 재알림 간격

# $state: prev = 직전 점검의 다운 목록, alerted = 이미 알린 컨테이너(Name, Since, LastAt, Count)
# $down : 이번 점검에서 running 이 아닌 것("이름=상태")
function Step-ContainerWatch($state, $down, [datetime]$now) {
  $stamp  = $now.ToString('o')
  $status = [ordered]@{}
  foreach ($d in $down) { $name, $st = $d -split '=', 2; $status[$name] = $st }
  $entry = { param($name) [pscustomobject]@{ Name = $name; Since = $stamp; LastAt = $stamp; Count = 1 } }

  # 상태 파일의 예전 형식은 alerted 가 이름 문자열뿐이다. 알린 시각을 모르므로 지금부터 센다.
  $alerted = @($state.alerted | Where-Object { $_ } | ForEach-Object {
    if ($_ -is [string]) { & $entry $_ } else { $_ | Select-Object Name, Since, LastAt, Count }
  })
  $still     = @($alerted | Where-Object { $status.Contains($_.Name) })
  $recovered = @($alerted | Where-Object { -not $status.Contains($_.Name) } | ForEach-Object { $_.Name })

  # 2회 연속 다운일 때만 알린다. 무중단 배포는 컨테이너를 하나씩 지웠다 다시 만들고
  # 백엔드는 헬시까지 수십 초가 걸리므로, 한 번의 점검만 보고 알리면 배포마다 오탐이 난다
  # (ott-uptime.ps1 의 failThreshold=2 와 같은 취지). 대신 탐지가 한 주기 늦는다.
  $known = @($alerted | ForEach-Object { $_.Name })
  $new   = @($status.Keys | Where-Object { @($state.prev) -contains $_ -and $known -notcontains $_ })

  $due = @($still | Where-Object {
    $gap = if ($_.Count -le 1) { $repeatFirstMin } else { $repeatEveryMin }
    ($now - [datetime]$_.LastAt).TotalMinutes -ge $gap
  })
  foreach ($a in $due) { $a.LastAt = $stamp; $a.Count = $a.Count + 1 }

  $alerts = @(); $notes = @()
  if ($new) {
    $detail = @($new | ForEach-Object { "$_=$($status[$_])" }) -join ', '
    $notes  += "CONTAINER DOWN $detail"
    $alerts += ":warning: **OTT 컨테이너 다운** — $detail`n2회 연속 점검에서 running 이 아니다. 배포 중이었다면 곧 복구 알림이 온다."
  }
  if ($due) {
    $detail = @($due | ForEach-Object {
      "$($_.Name)=$($status[$_.Name])(첫 알림 뒤 $([math]::Floor(($now - [datetime]$_.Since).TotalHours))시간)"
    }) -join ', '
    $notes  += "CONTAINER STILL DOWN $detail"
    $alerts += ":warning: **OTT 컨테이너 여전히 다운** — $detail`n저절로 돌아오지 않고 있다. docker ps -a 와 docker logs 로 확인한다."
  }
  if ($recovered) {
    # 복구 알림에 아직 안 돌아온 것을 함께 적는다. 이 줄이 빠지면 "복구"만 보고 끝난 줄 알게 된다.
    # 2026-11-12: 14개 다운 → 13개 복구 알림이 갔고, 남은 ott-prometheus 는 8일 동안 꺼져 있었다.
    $rest = @($still | ForEach-Object { $_.Name }) -join ', '
    $notes  += "CONTAINER RECOVERED $($recovered -join ', ')$(if ($rest) { " (아직 다운: $rest)" })"
    $alerts += ":white_check_mark: **OTT 컨테이너 복구** — $($recovered -join ', ')$(if ($rest) { "`n:warning: 아직 다운: $rest" })"
  }
  [pscustomobject]@{
    State  = [pscustomobject]@{ prev = @($status.Keys); alerted = @($still) + @($new | ForEach-Object { & $entry $_ }) }
    Alerts = $alerts
    Notes  = $notes
  }
}
function Read-ContainerState($path) {
  if (Test-Path $path) {
    try { return Get-Content $path -Raw -Encoding utf8 | ConvertFrom-Json } catch { }
  }
  [pscustomobject]@{ prev = @(); alerted = @() }
}
function Save-ContainerState($path, $s) { $s | ConvertTo-Json -Depth 4 -Compress | Set-Content -Path $path -Encoding utf8 }

# --- 호스트 C: 디스크 경보 판정 (부수효과 없음) ---
function Read-DiskState($path) {
  try {
    $s = Get-Content -LiteralPath $path -Raw -Encoding utf8 -ErrorAction Stop | ConvertFrom-Json -ErrorAction Stop
    if ($s.Level -notin @('none','warning','critical') -or $s.Count -notmatch '^\d+$') { return $null }
    if ($s.BelowSince) { $null = [datetime]$s.BelowSince }
    if ($s.Level -ne 'none') {
      if (-not $s.LastAt -or $s.Count -lt 1) { return $null }
      $null = [datetime]$s.LastAt
    }
    return $s
  } catch { return $null }
}

function Step-DiskWatch($state, [long]$free, [datetime]$now) {
  $stamp = $now.ToString('o')
  $s = [pscustomobject]@{ Level='none'; BelowSince=$null; LastAt=$null; Count=0 }
  if ($state) {
    $s.Level = $state.Level
    $s.BelowSince = $state.BelowSince
    $s.LastAt = $state.LastAt
    $s.Count = [int]$state.Count
  }
  $alert = $null
  $detail = 'C: 여유 {0:N2} GiB' -f ($free / 1GB)
  if ($free -ge 55GB) {
    if ($s.Level -ne 'none') { $alert = ":white_check_mark: **OTT 호스트 디스크 복구** — $detail" }
    $s = [pscustomobject]@{ Level='none'; BelowSince=$null; LastAt=$null; Count=0 }
  } else {
    if ($free -ge 50GB) { $s.BelowSince = $null }
    elseif (-not $s.BelowSince) { $s.BelowSince = $stamp }
    $level = $s.Level
    if ($free -lt 20GB) { $level = 'critical' }
    elseif ($level -eq 'none' -and $s.BelowSince -and ($now - [datetime]$s.BelowSince).TotalMinutes -ge 60) { $level = 'warning' }
    $gap = if ($s.Count -le 1) { $repeatFirstMin } else { $repeatEveryMin }
    if ($level -ne 'none' -and ($level -ne $s.Level -or ($now - [datetime]$s.LastAt).TotalMinutes -ge $gap)) {
      $label = if ($free -lt 20GB) { ':rotating_light: **OTT 호스트 디스크 위험**' } else { ':warning: **OTT 호스트 디스크 주의**' }
      $alert = "$label — $detail"
      if ($level -ne $s.Level) { $s.Count = 0 }
      $s.Level = $level
      $s.Count++
      $s.LastAt = $stamp
    }
  }
  [pscustomobject]@{ State=$s; Alert=$alert }
}

function Invoke-DiskSelfTest {
  $t = [datetime]'2026-12-17T02:00:00'
  $failed = 0
  $tmp = [IO.Path]::GetTempFileName()
  try {
    Set-Content $tmp '{broken'
    $broken = Read-DiskState $tmp
    $first = Step-DiskWatch $broken (49GB) $t
    $warning = Step-DiskWatch $first.State (49GB) $t.AddMinutes(60)
    $repeat = Step-DiskWatch $warning.State (49GB) $t.AddMinutes(120)
    $critical = Step-DiskWatch $warning.State (20GB-1) $t.AddMinutes(65)
    $recover = Step-DiskWatch $critical.State (55GB) $t.AddMinutes(70)
    $cases = @(
      @('깨진 상태', ($null -eq $broken)),
      @('50GB 경계', (-not (Step-DiskWatch $first.State (50GB) $t.AddMinutes(60)).Alert)),
      @('20GB 경계', (-not (Step-DiskWatch $null (20GB) $t).Alert)),
      @('20GB 미만 즉시', ((Step-DiskWatch $null (20GB-1) $t).Alert -match '위험')),
      @('59분', (-not (Step-DiskWatch $first.State (49GB) $t.AddMinutes(59)).Alert)),
      @('60분', ($warning.Alert -match '주의')),
      @('주의에서 위험', ($critical.Alert -match '위험')),
      @('첫 재알림 59분', (-not (Step-DiskWatch $warning.State (49GB) $t.AddMinutes(119)).Alert)),
      @('첫 재알림 60분', ($repeat.Alert -match '주의')),
      @('재알림 5분 뒤', (-not (Step-DiskWatch $repeat.State (49GB) $t.AddMinutes(125)).Alert)),
      @('6시간 직전', (-not (Step-DiskWatch $repeat.State (49GB) $t.AddMinutes(479)).Alert)),
      @('6시간', ((Step-DiskWatch $repeat.State (49GB) $t.AddMinutes(480)).Alert -match '주의')),
      @('55GB 미만', (-not (Step-DiskWatch $critical.State (55GB-1) $t.AddMinutes(70)).Alert)),
      @('55GB 복구', ($recover.Alert -match '복구')),
      @('복구 한 번', (-not (Step-DiskWatch $recover.State (55GB) $t.AddMinutes(75)).Alert))
    )
    Save-ContainerState $tmp $repeat.State
    $cases += ,@('상태 파일 왕복', (-not (Step-DiskWatch (Read-DiskState $tmp) (49GB) $t.AddMinutes(125)).Alert))
    foreach ($c in $cases) {
      if (-not $c[1]) { $failed++ }
      Write-Host "$(if ($c[1]) {'PASS'} else {'FAIL'})  디스크 $($c[0])"
    }
    Write-Host "디스크 실패 $failed / $($cases.Count)"
  } finally { Remove-Item $tmp -Force }
  $failed
}

function Invoke-SelfTest {
  $t0 = [datetime]'2026-12-17T02:00:00'
  function Al($name, $sinceMin, $lastMin, $count) {
    [pscustomobject]@{ Name = $name; Since = $t0.AddMinutes(-$sinceMin).ToString('o'); LastAt = $t0.AddMinutes(-$lastMin).ToString('o'); Count = $count }
  }
  function St($prev, $alerted) { [pscustomobject]@{ prev = @($prev); alerted = @($alerted) } }
  # 각 행: 이름, 이전 상태, 이번 다운 목록, 기대 알림 수, 알림에 있어야 할 문구, 기대 alerted("이름:횟수")
  $cases = @(
    @('전부 정상: 알림 없음',             (St @() @()),                         @(),                 0, '',            ''),
    @('첫 다운은 보류',                   (St @() @()),                         @('a=exited'),       0, '',            ''),
    @('2회 연속 다운: 첫 알림',           (St @('a') @()),                      @('a=exited'),       1, '컨테이너 다운** — a=exited', 'a:1'),
    @('59분: 재알림 없음',                (St @('a') (Al 'a' 59 59 1)),         @('a=exited'),       0, '',            'a:1'),
    @('60분: 첫 재알림',                  (St @('a') (Al 'a' 60 60 1)),         @('a=exited'),       1, '여전히 다운** — a=exited(첫 알림 뒤 1시간)', 'a:2'),
    @('재알림 뒤 5시간 59분: 없음',       (St @('a') (Al 'a' 419 359 2)),       @('a=exited'),       0, '',            'a:2'),
    @('재알림 뒤 6시간: 다시 알림',       (St @('a') (Al 'a' 420 360 2)),       @('a=exited'),       1, '7시간',       'a:3'),
    @('여러 개가 동시에 차면 한 통으로',  (St @('a','b') @((Al 'a' 60 60 1), (Al 'b' 60 60 1))), @('a=absent','b=exited'), 1, 'b=exited', 'a:2,b:2'),
    @('복구: 한 번 알리고 목록에서 뺌',   (St @('a') (Al 'a' 90 30 2)),         @(),                 1, '복구** — a',  ''),
    @('일부 복구: 남은 것을 적음',        (St @('a','b') @((Al 'a' 30 30 1), (Al 'b' 30 30 1))), @('b=exited'), 1, '아직 다운: b', 'b:1'),
    @('다시 다운되면 처음부터 센다',      (St @('a') @()),                      @('a=absent'),       1, '컨테이너 다운**', 'a:1'),
    @('예전 형식 상태: 즉시 재알림 없음', (St @('a') @('a')),                   @('a=exited'),       0, '',            'a:1')
  )
  $failed = 0
  $tmp = [System.IO.Path]::GetTempFileName()
  try {
    foreach ($c in $cases) {
      # 상태를 파일로 한 번 거친다 — 원소 하나짜리 배열이 객체로 풀리는 PS 5.1 함정까지 본다.
      Save-ContainerState $tmp $c[1]
      $r = Step-ContainerWatch (Read-ContainerState $tmp) $c[2] $t0
      $got  = @($r.State.alerted | ForEach-Object { "$($_.Name):$($_.Count)" }) -join ','
      $pass = @($r.Alerts).Count -eq $c[3] -and "$($r.Alerts)".Contains($c[4]) -and $got -eq $c[5]
      if (-not $pass) { $failed++ }
      Write-Host ('{0}  {1} -> alerts={2} alerted=[{3}] {4}' -f $(if ($pass) { 'PASS' } else { 'FAIL' }), $c[0], @($r.Alerts).Count, $got, ($r.Notes -join '; '))
    }
    # 재알림을 보낸 다음 주기(5분 뒤)에는 조용해야 한다. 알린 시각을 갱신하지 않으면 5분마다 나간다.
    $r = Step-ContainerWatch (St @('a') (Al 'a' 420 360 2)) @('a=exited') $t0
    Save-ContainerState $tmp $r.State
    $r = Step-ContainerWatch (Read-ContainerState $tmp) @('a=exited') $t0.AddMinutes(5)
    $pass = @($r.Alerts).Count -eq 0
    if (-not $pass) { $failed++ }
    Write-Host ("{0}  재알림 5분 뒤: 없음 -> alerts={1}" -f $(if ($pass) { 'PASS' } else { 'FAIL' }), @($r.Alerts).Count)
  } finally { Remove-Item $tmp -Force }
  Write-Host "실패 $failed / $($cases.Count + 1)"
  $failed
}
# --- Redis 생존 확인 및 자동 재시작 판정 (부수효과 없음) ---
function Step-RedisWatch($state, [string]$health, [datetime]$now) {
  $s = [pscustomobject]@{ Level='none'; LastRestartAt=$null; LastAt=$null; Count=0 }
  if ($state) {
    $s.Level = $state.Level
    $s.LastRestartAt = $state.LastRestartAt
    $s.LastAt = $state.LastAt
    $s.Count = [int]$state.Count
  }
  $stamp = $now.ToString('o')
  $restart = $false
  $alert = $null

  if ($health -eq 'healthy') {
    if ($s.Level -ne 'none') { $alert = ':white_check_mark: **OTT Redis 복구** — ott-redis 응답 정상' }
    $s.Level = 'none'
    $s.LastAt = $null
    $s.Count = 0
  } elseif ($health -eq 'unhealthy') {
    $cooldown = $s.LastRestartAt -and ($now - [datetime]$s.LastRestartAt).TotalMinutes -lt 30
    if ($s.Level -eq 'none' -and -not $cooldown) {
      $restart = $true
      $s.Level = 'restart'
      $s.LastRestartAt = $stamp
      $s.LastAt = $stamp
      $s.Count = 1
      $alert = ':warning: **OTT Redis 응답 없음** — ott-redis 자동 재시작'
    } else {
      # 정상 응답을 확인하기 전에는 재시작을 반복하지 않는다.
      $gap = if ($s.Count -le 1) { $repeatFirstMin } else { $repeatEveryMin }
      if ($s.Level -ne 'manual' -or ($now - [datetime]$s.LastAt).TotalMinutes -ge $gap) {
        if ($s.Level -ne 'manual') { $s.Count = 0 }
        $s.Level = 'manual'
        $s.LastAt = $stamp
        $s.Count++
        $alert = ':rotating_light: **OTT Redis 자동 재시작 후에도 응답 없음, 사람 확인 필요** — ott-redis'
      }
    }
  }
  [pscustomobject]@{ State=$s; Restart=$restart; Alert=$alert }
}

function Invoke-RedisSelfTest {
  $t = [datetime]'2026-12-17T02:00:00'
  $first = Step-RedisWatch $null 'unhealthy' $t
  $manual = Step-RedisWatch $first.State 'unhealthy' $t.AddMinutes(5)
  $repeat = Step-RedisWatch $manual.State 'unhealthy' $t.AddMinutes(65)
  $recover = Step-RedisWatch $first.State 'healthy' $t.AddMinutes(5)
  $relapse = Step-RedisWatch $recover.State 'unhealthy' $t.AddMinutes(29)
  $later = Step-RedisWatch $recover.State 'unhealthy' $t.AddMinutes(30)
  $manualLater = Step-RedisWatch $manual.State 'unhealthy' $t.AddMinutes(35)
  $roundTrip = $first.State | ConvertTo-Json -Compress | ConvertFrom-Json
  $cases = @(
    @('첫 unhealthy 즉시 재시작', ($first.Restart -and $first.Alert -match '자동 재시작' -and $first.State.LastRestartAt -eq $t.ToString('o'))),
    @('재시작 후 unhealthy 사람 확인', (-not $manual.Restart -and $manual.Alert -match '사람 확인 필요' -and $manual.State.LastRestartAt -eq $first.State.LastRestartAt)),
    @('30분 후에도 미복구 재시작 금지', (-not $manualLater.Restart -and -not $manualLater.Alert)),
    @('첫 재알림 59분', (-not (Step-RedisWatch $manual.State 'unhealthy' $t.AddMinutes(64)).Alert)),
    @('첫 재알림 60분', (-not $repeat.Restart -and $repeat.Alert -match '사람 확인 필요' -and $repeat.State.Count -eq 2)),
    @('재알림 5분 뒤', (-not (Step-RedisWatch $repeat.State 'unhealthy' $t.AddMinutes(70)).Alert)),
    @('6시간 직전', (-not (Step-RedisWatch $repeat.State 'unhealthy' $t.AddMinutes(424)).Alert)),
    @('6시간 재알림', ((Step-RedisWatch $repeat.State 'unhealthy' $t.AddMinutes(425)).Alert -match '사람 확인 필요')),
    @('복구 알림', (-not $recover.Restart -and $recover.Alert -match '복구' -and $recover.State.LastRestartAt -eq $first.State.LastRestartAt)),
    @('정상 첫 점검', (-not (Step-RedisWatch $null 'healthy' $t).Alert)),
    @('복구 한 번', (-not (Step-RedisWatch $recover.State 'healthy' $t.AddMinutes(10)).Alert)),
    @('29분 재발', (-not $relapse.Restart -and $relapse.Alert -match '사람 확인 필요')),
    @('30분 재발', ($later.Restart -and $later.Alert -match '자동 재시작')),
    @('starting 무시', (-not (Step-RedisWatch $first.State 'starting' $t.AddMinutes(5)).Alert -and (Step-RedisWatch $first.State 'starting' $t.AddMinutes(5)).State.Level -eq 'restart')),
    @('health 정보 없음 및 다운 무시', (-not (Step-RedisWatch $first.State '' $t.AddMinutes(5)).Alert -and (Step-RedisWatch $first.State '' $t.AddMinutes(5)).State.Level -eq 'restart')),
    @('상태 JSON 왕복', (-not (Step-RedisWatch $roundTrip 'unhealthy' $t.AddMinutes(5)).Restart))
  )
  $failed = 0
  foreach ($c in $cases) {
    if (-not $c[1]) { $failed++ }
    Write-Host "$(if ($c[1]) {'PASS'} else {'FAIL'})  Redis $($c[0])"
  }
  Write-Host "Redis 실패 $failed / $($cases.Count)"
  $failed
}

if ($SelfTest) { exit ((Invoke-SelfTest) + (Invoke-DiskSelfTest) + (Invoke-RedisSelfTest)) }

# docker CLI 는 "OCI runtime exec failed: ..." 를 stderr 가 아니라 stdout 으로 낸다. 그래서
# exec 자체가 실패하면 그 에러 문구가 find 결과인 척 담겨 멀쩡한 컨테이너를 침해로 오탐한다.
# (2026-08-08: 호스트 부팅 직후 아직 기동 중인 ott-app 에 exec → broken pipe → 자동 격리 →
#  프록시망에서 끊겨 nginx 가 upstream 을 못 찾고 크래시 루프 → 서비스 전체 다운)
# 종료 코드로 실패를 걸러내고, find 결과는 절대경로로 시작하는 줄만 인정한다.
function Invoke-ContainerFind($c, $cmd) {
  $out = @(& docker exec $c sh -c $cmd 2>$null)
  if ($LASTEXITCODE -ne 0) {
    Log "EXEC FAILED [$c] rc=$($LASTEXITCODE) $($out -join ' ')"
    $script:scanFailures += "$c(exec rc=$LASTEXITCODE)"
    return ,@()
  }
  # 절대경로로 시작하는 줄만 인정한다. 검사 결과가 아닌 것은 무엇이든 탐지가 될 수 없다.
  ,@($out | Where-Object { $_ -match '^/' })
}

# 컨테이너가 방금 뜬 상태면 파일 검사를 건너뛴다.
# 배포는 컨테이너를 지웠다 다시 만든다. 그 사이에 exec 를 걸면 반드시 실패하는데, 그것은
# 침해도 이상도 아니라 그냥 타이밍이다. 2026-08-08 과 08-09 의 오탐이 둘 다 이 창에서 났다.
# 검사를 한 주기(5분) 미루는 대가로 배포마다 나던 잡음을 없앤다.
function Test-RecentlyStarted($c, $graceSeconds = 90) {
  $startedRaw = (& docker inspect -f '{{.State.StartedAt}}' $c 2>$null)
  if ($LASTEXITCODE -ne 0 -or -not $startedRaw) { return $false }
  try { $started = [datetime]::Parse($startedRaw).ToUniversalTime() } catch { return $false }
  return (([datetime]::UtcNow - $started).TotalSeconds -lt $graceSeconds)
}

$targets      = @('ott-frontend','ott-app')
$iocRegex     = 'xmrig|javae|minerd|cpuminer|kdevtmpfsi|kinsing|supportxmr|xRaPNJ'
$detections   = @()
$scanFailures = @()   # "검사를 못 했다" — 침해와 절대 섞지 않는다(격리 사유가 아니다)
$scanSkipped  = @()   # 기동 직후라 의도적으로 건너뛴 것 — 정상이므로 알리지 않는다

# === (0) 컨테이너 상태 점검 =================================================
# PLATFORM 9절 [절대] "컨테이너 상태와 침해 지표를 주기적으로 점검하는 워치독을 둔다".
# 2026-08-08: ott-smtp-proxy 가 설정 파일 줄바꿈(CRLF) 때문에 크래시 루프에 빠져
# SMTP 아웃바운드가 통째로 멈췄는데, 다음 배포의 검증 단계가 잡을 때까지 아무도 몰랐다.
# 이 스크립트는 침해만 보고 "떠 있는지"는 안 보고 있었다 — 아래 IOC 검사는 running 이
# 아닌 컨테이너를 그냥 건너뛰므로(continue), 죽은 컨테이너는 오히려 더 조용했다.
#
# 프로메테우스로 하지 않는 이유: 컨테이너 상태를 지표로 만들려면 docker.sock 을 컨테이너에
# 넣어야 하는데(cAdvisor 계열) 그건 docker-compose.monitoring.yml 에서 의도적으로 거절한
# 결정이다. 게다가 이 스택엔 Alertmanager 가 없어 규칙이 firing 돼도 발송 경로가 없다.
# 호스트에서 docker 를 직접 보고 디스코드로 쏘는 이 경로가 유일하게 사람에게 닿는다.
$expected = @(
  'ott-nginx','ott-frontend','ott-app','ott-app-2',        # 웹 계층
  'ott-postgres','ott-redis','ott-kafka','ott-rabbitmq',   # 데이터 계층
  'ott-egress-proxy','ott-smtp-proxy',                     # 아웃바운드 프록시
  'ott-prometheus','ott-grafana','ott-loki','ott-alloy'    # 관측
)
# 단일 인스턴스로 롤백했다면(docker rm -f ott-app-2) 이 목록에서 ott-app-2 를 뺀다.
# pgadmin/certbot 은 opt-in 유틸리티라 상시 대상이 아니다.
$cstate = Join-Path $base 'containers.state'

$down = @(foreach ($c in $expected) {
  $st = (& docker inspect -f '{{.State.Status}}' $c 2>$null)
  if (-not $st) { "$c=absent" } elseif ($st -ne 'running') { "$c=$st" }
})

$watch = Step-ContainerWatch (Read-ContainerState $cstate) $down (Get-Date)
foreach ($n in $watch.Notes)  { Log $n }
foreach ($m in $watch.Alerts) { Send-DiscordAlert $m }
Save-ContainerState $cstate $watch.State
if (-not $down) { Log "OK  all $($expected.Count) containers running" }

# === Redis 생존 확인 =========================================================
try {
  # 형식 문자열에 큰따옴표를 쓰지 않는다. PowerShell 5.1 이 네이티브 명령에 넘길 때 지워서 조회가 항상 실패한다.
  $health = (& docker inspect -f '{{if and .State.Running .State.Health (not .State.Paused) (not .State.Restarting)}}{{.State.Health.Status}}{{end}}' ott-redis 2>$null)
  $healthRc = $LASTEXITCODE
  if ($healthRc -ne 0) { Log "REDIS HEALTH CHECK FAILED: docker inspect rc=$healthRc" }
  if ($healthRc -eq 0 -and $health -in @('healthy','unhealthy')) {
    $redisState = Join-Path $base 'redis-health.state'
    # 상태 파일이 없거나 깨졌으면 새로 시작한다. 예외로 두면 자동 재시작이 계속 꺼진 채로 남는다.
    $previous = try {
      Get-Content -LiteralPath $redisState -Raw -Encoding utf8 -ErrorAction Stop | ConvertFrom-Json -ErrorAction Stop
    } catch { $null }
    $redis = Step-RedisWatch $previous $health (Get-Date)
    # 재시작 시도 전에 기록한다. 상태 저장 실패 시 재시작하지 않아 반복을 막는다.
    $redis.State | ConvertTo-Json -Compress | Set-Content -LiteralPath $redisState -Encoding utf8 -ErrorAction Stop
    if ($redis.Restart) {
      & docker restart ott-redis | Out-Null
      if ($LASTEXITCODE -ne 0) {
        $redis.Alert = ':rotating_light: **OTT Redis 자동 재시작 실패, 사람 확인 필요** — ott-redis'
      }
    }
    if ($redis.Alert) { Log $redis.Alert; Send-DiscordAlert $redis.Alert }
  }
} catch { Log "REDIS HEALTH CHECK FAILED: $($_.Exception.Message)" }

# === 호스트 디스크 점검 =======================================================
try {
  $diskState = Join-Path $base 'disk.state'
  $free = [IO.DriveInfo]::new('C:').AvailableFreeSpace
  $disk = Step-DiskWatch (Read-DiskState $diskState) $free (Get-Date)
  if ($disk.Alert) { Log $disk.Alert; Send-DiscordAlert $disk.Alert }
  $disk.State | ConvertTo-Json -Compress | Set-Content -LiteralPath $diskState -Encoding utf8 -ErrorAction Stop
} catch { Log "DISK CHECK FAILED: $($_.Exception.Message)" }

foreach ($c in $targets) {
  $running = (& docker inspect -f '{{.State.Running}}' $c 2>$null)
  if ($running -ne 'true') { continue }

  # (1) 쓰기 경로의 대용량 파일 또는 마이너 파일명 (정상 tmp 파일은 작음)
  # 2026-08-08: ott-app 이미지(Amazon Linux 2023 minimal)엔 find 가 없어서 아래 두 검사가
  # 줄곧 조용히 0건이었다 — find 를 못 찾은 에러까지 sh 안의 2>/dev/null 이 삼켰고, head 를
  # 거치며 종료 코드도 0 이 됐다. "이상 없음"과 "검사 못 함"을 구분해서 남긴다.
  if (Test-RecentlyStarted $c) {
    Log "SCAN SKIPPED [$c] 기동 직후(90초 이내) — 파일 검사는 다음 주기에. IOC 프로세스 검사는 계속한다"
    $scanSkipped += $c
    $hasFind = 'no'
  } else {
    # '&& echo yes' 로만 쓰면 find 가 없을 때 sh 가 rc=1 로 끝나서 "exec 실패"와 구분되지 않는다.
    # ott-app 이미지에는 원래 find 가 없으므로, 그대로 두면 5분마다 점검 불가 경보가 영원히 울린다.
    # else 를 붙여 셸을 항상 rc=0 으로 끝내면 rc!=0 은 진짜 exec 실패만 남는다.
    $hasFind = & docker exec $c sh -c 'if command -v find >/dev/null 2>&1; then echo yes; else echo no; fi' 2>$null
    if ($LASTEXITCODE -ne 0) { $scanFailures += "$c(exec rc=$LASTEXITCODE)"; $hasFind = 'no' }
  }
  if ($hasFind -ne 'yes') {
    if ($scanSkipped -notcontains $c) {
      Log "SCAN DEGRADED [$c] find 없거나 exec 불가 — 파일 기반 검사(1)(3) 건너뜀. IOC 프로세스 검사만 유효"
    }
    $dropped = @()
  } else {
    $dropped = Invoke-ContainerFind $c 'find /tmp /dev/shm /var/tmp -type f \( -size +1024k -o -name "javae" -o -iname "xmrig*" -o -iname "*miner*" -o -iname "cpuminer*" \) 2>/dev/null | head -50'
  }
  if ($dropped) { $detections += [PSCustomObject]@{ c=$c; kind='DROPPED_BINARY'; detail=($dropped -join '; ') } }

  # (2) 호스트측 프로세스 목록에서 IOC (in-container ps 불필요 → distroless도 커버)
  #   주의: CMD 전체(인자 포함)가 아니라 "실행 파일 basename"에만 매칭한다.
  #   그렇지 않으면 find/grep 등 보안 스캔 명령이 인자로 키워드(xmrig 등)를 갖는 순간
  #   자기 자신을 마이너로 오탐한다(2026-06-26 오탐 사례). 실제 마이너는 실행 파일명이
  #   xmrig/javae/… 이므로 basename 매칭으로 충분히 잡힌다.
  $procLines = (& docker top $c 2>$null) -split "`n" | Select-Object -Skip 1   # 헤더 제외
  $bad = foreach ($line in $procLines) {
    if (-not $line.Trim()) { continue }
    # docker top 컬럼: UID PID PPID C STIME TTY TIME CMD...  → CMD는 8번째 필드부터
    $fields = $line -split '\s+' | Where-Object { $_ }
    if ($fields.Count -lt 8) { continue }
    $exe = $fields[7]                          # 실행 파일(경로 포함 가능)
    $exeName = ($exe -split '[\\/]')[-1]       # basename
    if ($exeName -match $iocRegex) { $line.Trim() }
  }
  if ($bad) {
    $detections += [PSCustomObject]@{ c=$c; kind='IOC_PROCESS'; detail=($bad -join ' | ') }
  }

  # (3) /tmp 의 위장 점(.)폴더 안의 파일 (정상적으로는 비어있거나 소켓뿐)
  $hidden = if ($hasFind -eq 'yes') { Invoke-ContainerFind $c 'find /tmp/.[A-Za-z]*/ -type f 2>/dev/null | head -30' } else { @() }
  if ($hidden) {
    $detections += [PSCustomObject]@{ c=$c; kind='HIDDEN_DIR_FILE'; detail=($hidden -join '; ') }
  }
}

if ($detections.Count -eq 0) {
  # "이상 없음"과 "검사를 못 했음"은 다른 상태다. 후자를 조용히 넘기면 검사가 망가진 채로
  # 몇 주가 지나도 아무도 모른다(실제로 ott-app 의 파일 검사가 그렇게 조용히 죽어 있었다).
  # 다만 이것은 침해가 아니므로 격리하지 않고, 경보도 노란색으로 따로 보낸다.
  if ($scanFailures) {
    Log "SCAN FAILED $($scanFailures -join ', ')"
    Send-DiscordAlert (":warning: **OTT 워치독 점검 불가** — $($scanFailures -join ', ')`n" +
      "컨테이너 안에서 검사 명령을 실행하지 못했다. 침해 징후가 아니라 검사 자체가 실패한 것이다.`n" +
      "조치: 없음(격리하지 않음). 기동 직후라면 다음 주기에 저절로 해소되고, 계속 반복되면 이미지에 셸이나 find 가 없는지 확인한다.")
    exit 0
  }
  Log "OK  no compromise indicators in $($targets -join ',')"
  exit 0
}

# === 탐지됨 → 격리 ===
# 여기 오는 것은 파일/프로세스 증거가 실제로 나온 경우뿐이다. 검사 실패는 위에서 갈라져 나갔다.
$summary = "!!! COMPROMISE DETECTED $(Get-Date -Format o) !!!`n"
foreach ($d in $detections) {
  $summary += "[$($d.c)] $($d.kind): $($d.detail)`n"
  Log "DETECT [$($d.c)] $($d.kind): $($d.detail)"
}
$hitContainers = ($detections | Select-Object -ExpandProperty c -Unique)
foreach ($c in $hitContainers) {
  try {
    $nets = (& docker inspect -f '{{range $k,$v := .NetworkSettings.Networks}}{{$k}} {{end}}' $c 2>$null) -split ' ' | Where-Object { $_ }
    foreach ($n in $nets) { & docker network disconnect -f $n $c 2>$null; Log "CONTAIN disconnected $c from $n" }
    & docker stop $c 2>$null | Out-Null
    Log "CONTAIN stopped $c (filesystem preserved for forensics)"
  } catch { Log "CONTAIN error on ${c}: $($_.Exception.Message)" }
}
Set-Content -Path $alert -Value $summary -Encoding utf8

# 경보 문구는 "무엇을 근거로", "무엇을 했고", "무엇을 해야 하는지"가 각각 보여야 한다.
# 근거 없이 침해라고만 적힌 경보는 오탐일 때 사람이 판단할 재료를 주지 않는다.
$kinds = @{
  'IOC_PROCESS'     = '알려진 채굴기 프로세스가 실행 중'
  'DROPPED_BINARY'  = '쓰기 경로에 대용량/채굴기 이름의 파일'
  'HIDDEN_DIR_FILE' = '/tmp 위장 점(.)폴더 안의 파일'
}
$evidence = ($detections | ForEach-Object {
  "· [$($_.c)] $($kinds[$_.kind]) — $($_.kind)`n   증거: $($_.detail)"
}) -join "`n"
Send-DiscordAlert (":rotating_light: **OTT 침해 감지 — 자동 격리함**`n`n" +
  "$evidence`n`n" +
  "조치: $($hitContainers -join ', ') 네트워크 분리 + 정지(파일시스템은 포렌식용으로 보존, rm 안 함).`n" +
  "확인: docker diff / docker top 으로 증거를 먼저 뜬 뒤, 오탐이면 docker network connect 로 되돌리고 nginx 를 리로드한다(업스트림 IP 가 바뀌어 있다).")
Log "ALERT written to $alert"
exit 1
