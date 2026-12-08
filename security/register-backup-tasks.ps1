# ============================================================================
# register-backup-tasks.ps1  —  DB·로그 백업 예약 작업 등록 (관리자 권한 필요)
# ----------------------------------------------------------------------------
#   ott-db-backup   매일 04:00  security\db-backup.ps1
#   ott-log-backup  매일 04:30  security\log-backup.ps1
#   (그 사이 04:15 ott-restore-check 는 register-restore-check-task.ps1 이 등록한다)
#
# 실행 인수에 -NonInteractive -WindowStyle Hidden 을 넣는 이유:
#   이 작업들은 LogonType=Interactive 라 로그온한 사용자 화면에 콘솔 창이 뜬다. 그 창이 닫히면
#   PowerShell 프로세스가 그 자리에서 끝나서 catch 가 돌지 않는다 — 실패 알림이 안 가고, 평문
#   덤프가 %TEMP% 에 남는다. 2026-12-02 04:00 백업이 그런 모양으로 끝났다(암호화까지 하고 업로드
#   전에 멈춤, 알림 없음, 임시 파일 4개 잔류). 창이 닫힌 것이 원인인지는 작업 스케줄러 기록이
#   꺼져 있어 확정하지 못했다.
#   숨겨진 창은 사람이 닫을 수 없다. 실행 직후 창이 한순간 보였다가 숨겨진다.
#
#   창이 아예 안 뜨는 run-hidden.vbs 를 쓰지 않는 이유: Windows 가 VBScript 를 단계적으로 끄고
#   있다(이 호스트에 VBScriptDeprecationAlert 가 기록된다). 꺼지는 날 백업과 그걸 감시하는 04:15
#   점검이 함께 조용히 멈추므로, 이 작업들은 VBScript 에 기대지 않는다.
#
# 나머지 구성은 처음 손으로 등록했던 값과 같다:
#   - 이 계정의 Interactive 로그온, 제한된 권한. Docker Desktop 은 사용자 세션에서 돌고 rclone
#     설정(%APPDATA%\rclone\rclone.conf)은 사용자 프로필 안에 있다.
#   - 설정은 New-ScheduledTaskSettingsSet 기본값에 중복 실행 무시. 실행 시간 제한 기본값은 72시간이다.
#
# 사용: 관리자 PowerShell 에서
#   powershell -ExecutionPolicy Bypass -File C:\solo-project\ott-project\security\register-backup-tasks.ps1
#
# 되돌리기:
#   Unregister-ScheduledTask -TaskName 'ott-db-backup'  -Confirm:$false
#   Unregister-ScheduledTask -TaskName 'ott-log-backup' -Confirm:$false
# ============================================================================
$ErrorActionPreference = 'Stop'

$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
           ).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) { throw '관리자 권한으로 실행해야 한다(Register-ScheduledTask 가 Access denied 로 실패한다).' }

$dir   = 'C:\solo-project\ott-project\security'
$tasks = @(
    @{ Name = 'ott-db-backup';  Script = 'db-backup.ps1';  At = '04:00' },
    @{ Name = 'ott-log-backup'; Script = 'log-backup.ps1'; At = '04:30' }
)

$principal = New-ScheduledTaskPrincipal -UserId $env:USERNAME -LogonType Interactive -RunLevel Limited
$settings  = New-ScheduledTaskSettingsSet -MultipleInstances IgnoreNew

foreach ($t in $tasks) {
    $script = Join-Path $dir $t.Script
    if (-not (Test-Path $script)) { throw "백업 스크립트가 없다: $script" }

    $action  = New-ScheduledTaskAction -Execute 'powershell' `
                 -Argument "-NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$script`""
    $trigger = New-ScheduledTaskTrigger -Daily -At $t.At

    Register-ScheduledTask -TaskName $t.Name -Action $action -Trigger $trigger `
      -Principal $principal -Settings $settings -Force | Out-Null
}

Get-ScheduledTask -TaskName ($tasks | ForEach-Object { $_.Name }) |
    Select-Object TaskName, State, @{ n = 'Arguments'; e = { $_.Actions[0].Arguments } } | Format-List
