<#
.SYNOPSIS
  Проверка установщика на этой машине (нужны права администратора): занятый порт, установка, служба, PostgreSQL
  под учётной записью службы, панель и API, обновление поверх с сохранением пользователя, остановка, удаление.
  После проверки Signa удалена, данные удалены (это тестовая установка), служба и правила брандмауэра не остаются.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File tools\installer\verify-install.ps1
#>
[CmdletBinding()]
param(
    # Пусто — самый свежий out\Signa-Setup-*.exe рядом со скриптом (в PowerShell 5.1 $PSScriptRoot внутри param() пуст).
    [string]$Setup = '',
    # Не удалять Signa в конце (оставить установленной).
    [switch]$Keep
)

$ErrorActionPreference = 'Stop'
$here = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
if (-not $Setup) { $Setup = (Get-ChildItem (Join-Path $here 'out') -Filter 'Signa-Setup-*.exe' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime | Select-Object -Last 1).FullName }
$admin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $admin) { throw 'Run as administrator (elevated PowerShell).' }
if (-not $Setup -or -not (Test-Path $Setup)) { throw 'Setup exe not found: build it with build-installer.ps1' }
if (Get-Service Signa -ErrorAction SilentlyContinue) { throw 'Signa service already exists on this machine: this check needs a clean machine.' }
if (Test-Path "$env:ProgramData\Signa") { throw "$env:ProgramData\Signa exists: move it away first (this check deletes test data at the end)." }

$app = "$env:ProgramFiles\Signa"
$logDir = Join-Path $here 'out'
$results = [System.Collections.Generic.List[object]]::new()
function Check($name, [bool]$ok, $detail = '') {
    $results.Add([pscustomobject]@{ Check = $name; Result = $(if ($ok) { 'PASS' } else { 'FAIL' }); Detail = $detail })
    Write-Host ("{0,-4} {1} {2}" -f $(if ($ok) { 'ok' } else { 'FAIL' }), $name, $detail) -ForegroundColor $(if ($ok) { 'Green' } else { 'Red' })
}
function RunSetup([string[]]$extra) {
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $p = Start-Process $Setup -ArgumentList (@('/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART') + $extra) -Wait -PassThru
    return @{ Code = $p.ExitCode; Seconds = [math]::Round($sw.Elapsed.TotalSeconds, 1) }
}
function WaitHealth([int]$seconds) {
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt $seconds) {
        try { if ((Invoke-WebRequest -UseBasicParsing http://localhost:7080/health -TimeoutSec 2).Content -match '"status":"ok"') { return [math]::Round($sw.Elapsed.TotalSeconds, 1) } } catch { }
        Start-Sleep -Milliseconds 250
    }
    return $null
}
function SignaPostgres { @(Get-CimInstance Win32_Process -Filter "Name='postgres.exe'" | Where-Object { $_.ExecutablePath -like "$app\*" }) }
function Owner($proc) { $o = Invoke-CimMethod -InputObject $proc -MethodName GetOwner; "$($o.Domain)\$($o.User)" }

Write-Host "Setup: $Setup ($([math]::Round((Get-Item $Setup).Length / 1MB, 1)) MB)"

# 1. Занятый порт: установка не идёт, в журнале — понятная причина.
$listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Any, 7080)
$listener.Start()
$r = RunSetup @('/LANG=ru', "/LOG=$logDir\verify-busy.log")
$listener.Stop()
$busyLog = Get-Content "$logDir\verify-busy.log" -Raw -Encoding UTF8
Check 'busy port 7080 stops setup' (($r.Code -ne 0) -and -not (Get-Service Signa -ErrorAction SilentlyContinue) -and ($busyLog -match '7080')) "exit $($r.Code)"

# 2. Установка (язык uz -> DefaultLanguage).
$r = RunSetup @('/LANG=uz', "/LOG=$logDir\verify-install.log")
Check 'install exit code 0' ($r.Code -eq 0) "$($r.Seconds) s"
$installSeconds = $r.Seconds
$svc = Get-CimInstance Win32_Service -Filter "Name='Signa'"
Check 'service registered, auto start' ($svc -and $svc.StartMode -eq 'Auto') "$($svc.StartMode) $($svc.State)"
Check 'service account NT SERVICE\Signa' ($svc.StartName -eq 'NT SERVICE\Signa') $svc.StartName
$failure = (sc.exe qfailure Signa) -join ' '
Check 'recovery: restart on failure' ($failure -match 'RESTART') ''
$h = WaitHealth 120
Check 'health ok after install' ($null -ne $h) "$h s after setup finished (first start: initdb + migrations)"
$first = Invoke-WebRequest -UseBasicParsing http://localhost:7080/setup -TimeoutSec 5
Check 'first open asks to choose a password' ($first.Content -match 'action="/password"')
$web = $null
$null = Invoke-WebRequest -UseBasicParsing -Method Post http://localhost:7080/password -SessionVariable web -Headers @{ Origin = 'http://localhost:7080' } -Body @{ password = 'verify-panel-1'; next = '/' }
Check 'panel closed without password' ((Invoke-WebRequest -UseBasicParsing http://localhost:7080/users).Content -match 'action="/login"')
Check 'panel 200 on 7080' ((Invoke-WebRequest -UseBasicParsing -WebSession $web http://localhost:7080/ -TimeoutSec 5).StatusCode -eq 200)
$api = curl.exe -sk https://localhost:7443/health
Check 'API https on 7443' ($api -match '"status":"ok"') ''
$pg = SignaPostgres
$owners = ($pg | ForEach-Object { Owner $_ } | Sort-Object -Unique) -join ','
Check 'PostgreSQL runs under the service account' (($pg.Count -gt 0) -and ($owners -eq 'NT SERVICE\Signa')) "$($pg.Count) processes, owner $owners"
Check 'DefaultLanguage from setup = uz' ((Get-Content "$app\appsettings.json" -Raw) -match '"DefaultLanguage": "uz"')
$fw = @(Get-NetFirewallRule -DisplayName 'Signa Panel', 'Signa TSD API' -ErrorAction SilentlyContinue)
Check 'firewall rules 7080, 7443' ($fw.Count -eq 2) (($fw | ForEach-Object { "$($_.DisplayName): $($_.Profile)" }) -join '; ')
Check 'Start menu shortcut' (Test-Path "$env:ProgramData\Microsoft\Windows\Start Menu\Programs\Signa.url")
$dev = (Invoke-WebRequest -UseBasicParsing -WebSession $web http://localhost:7080/devices).Content
$apkUrl = ([regex]::Match($dev, 'http://[0-9.]+:7080/app/signa-tsd\.apk')).Value
Check 'devices page: APK link with LAN IP' ($apkUrl -ne '') $apkUrl
$apk = Invoke-WebRequest -UseBasicParsing http://localhost:7080/app/signa-tsd.apk
Check 'APK download' (($apk.StatusCode -eq 200) -and ($apk.RawContentLength -gt 1MB)) "$([math]::Round($apk.RawContentLength / 1MB, 1)) MB"
$pair = Invoke-WebRequest -UseBasicParsing -WebSession $web -Method Post http://localhost:7080/devices/pair -Headers @{ Origin = 'http://localhost:7080' }
$qr = ([regex]::Match($pair.Content, 'signa://pair\?v=1&amp;h=([^&]+)&')).Groups[1].Value
Check 'pairing QR via localhost has LAN hosts' (($qr -ne '') -and ($qr -notmatch 'localhost|127\.0\.0\.1')) $qr

# 3. Пользователь -> обновление поверх -> пользователь на месте.
$name = 'Verify ' + (Get-Random -Maximum 99999)
try { Invoke-WebRequest -UseBasicParsing -WebSession $web -Method Post http://localhost:7080/users/save -MaximumRedirection 0 -Headers @{ Origin = 'http://localhost:7080' } `
    -Body @{ name = $name; role = 'picker'; pin = "$(Get-Random -Minimum 100000 -Maximum 999999)"; badge = ''; lang = 'ru'; active = '1' } | Out-Null } catch { }  # 302 на /users?saved=1
Check 'user created' ((Invoke-WebRequest -UseBasicParsing -WebSession $web http://localhost:7080/users).Content -match [regex]::Escape($name)) $name
for ($i = 0; $i -lt 60 -and -not (Get-ChildItem "$env:ProgramData\Signa\backups\signa-*.dump" -ErrorAction SilentlyContinue); $i++) { Start-Sleep -Milliseconds 500 }
$copy = Get-ChildItem "$env:ProgramData\Signa\backups\signa-*.dump" | Sort-Object LastWriteTime | Select-Object -Last 1
Check 'first backup made by itself' ($null -ne $copy) "$($copy.Name)"
$null = Invoke-WebRequest -UseBasicParsing -WebSession $web -Method Post http://localhost:7080/backups/restore -Headers @{ Origin = 'http://localhost:7080' } -Body @{ name = $copy.Name; sure = '1' }
Check 'restore works under the service account' ((Invoke-WebRequest -UseBasicParsing -WebSession $web http://localhost:7080/users).Content -notmatch [regex]::Escape($name)) 'the user created after the copy is gone'
$before = (Get-ChildItem "$env:ProgramData\Signa\backups\before-restore-*.dump")[0]
$null = Invoke-WebRequest -UseBasicParsing -WebSession $web -Method Post http://localhost:7080/backups/restore -Headers @{ Origin = 'http://localhost:7080' } -Body @{ name = $before.Name; sure = '1' }
Check 'copy made before restore brings it back' ((Invoke-WebRequest -UseBasicParsing -WebSession $web http://localhost:7080/users).Content -match [regex]::Escape($name))
$r = RunSetup @('/LANG=en', "/LOG=$logDir\verify-upgrade.log")
Check 'upgrade exit code 0' ($r.Code -eq 0) "$($r.Seconds) s"
$upgradeSeconds = $r.Seconds
$h2 = WaitHealth 120
Check 'health ok after upgrade' ($null -ne $h2) "$h2 s"
Check 'user kept after upgrade' ((Invoke-WebRequest -UseBasicParsing -WebSession $web http://localhost:7080/users).Content -match [regex]::Escape($name))
Check 'settings kept after upgrade (uz)' ((Get-Content "$app\appsettings.json" -Raw) -match '"DefaultLanguage": "uz"')

# 4. Остановка службы гасит PostgreSQL; повторный запуск — время до готовности.
$sw = [Diagnostics.Stopwatch]::StartNew()
Stop-Service Signa
$stopSeconds = [math]::Round($sw.Elapsed.TotalSeconds, 1)
Check 'graceful stop shuts PostgreSQL down' ((SignaPostgres).Count -eq 0) "stop $stopSeconds s"
$sw.Restart()
Start-Service Signa
$h3 = WaitHealth 120
Check 'restart: health ok' ($null -ne $h3) "$([math]::Round($sw.Elapsed.TotalSeconds, 1)) s from Start-Service"

if ($Keep) { $results | Format-Table -AutoSize; return }

# 5. Удаление: службы и правил нет, данные остаются (без /DELETEDATA).
$sw.Restart()
$p = Start-Process "$app\unins000.exe" -ArgumentList '/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART' -Wait -PassThru
# unins000.exe перезапускает себя из TEMP и сразу выходит: ждём, пока служба и файлы исчезнут.
for ($i = 0; $i -lt 240 -and ((Get-Service Signa -ErrorAction SilentlyContinue) -or (Test-Path "$app\unins000.exe")); $i++) { Start-Sleep -Milliseconds 500 }
Start-Sleep 2
Check 'uninstall exit code 0' ($p.ExitCode -eq 0) "$([math]::Round($sw.Elapsed.TotalSeconds, 1)) s"
Check 'no Signa service left' (-not (Get-Service Signa -ErrorAction SilentlyContinue))
Check 'no firewall rules left' (@(Get-NetFirewallRule -DisplayName 'Signa*' -ErrorAction SilentlyContinue).Count -eq 0)
Check 'no PostgreSQL left' (@(Get-CimInstance Win32_Process -Filter "Name='postgres.exe'" | Where-Object { $_.ExecutablePath -like "$app\*" }).Count -eq 0)
Check 'data kept without /DELETEDATA' (Test-Path "$env:ProgramData\Signa\pgdata\PG_VERSION")
Check 'program folder removed' (-not (Test-Path "$app\Signa.Service.exe"))
# Тестовые данные убираем.
Remove-Item "$env:ProgramData\Signa" -Recurse -Force
if (Test-Path $app) { Remove-Item $app -Recurse -Force }

Write-Host ''
$results | Format-Table -AutoSize | Out-String -Width 200 | Write-Host
Write-Host ("Setup {0:N1} MB; install {1} s; first health {2} s; upgrade {3} s; restart health {4} s" -f ((Get-Item $Setup).Length / 1MB), $installSeconds, $h, $upgradeSeconds, $h3)
$failed = @($results | Where-Object Result -eq 'FAIL').Count
Write-Host $(if ($failed) { "FAILED: $failed" } else { 'ALL PASSED' }) -ForegroundColor $(if ($failed) { 'Red' } else { 'Green' })
