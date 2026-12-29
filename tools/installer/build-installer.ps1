<#
.SYNOPSIS
  Сборка установщика Signa: Signa-Setup-<версия>.exe (tools/installer/README.md, docs/adr/0008-installer.md).

.DESCRIPTION
  1. dotnet publish службы (Release, win-x64, self-contained) в out\stage.
  2. PostgreSQL: bin\*.dll + initdb, pg_ctl, postgres, pg_dump, pg_restore; lib и share (без документации, переводов и pgxs).
  3. APK приложения ТСД -> app\signa-tsd.apk и app\version.json (версия из output-metadata.json, SHA-256, размер).
  4. Inno Setup (ISCC) -> out\Signa-Setup-<версия>.exe.
  Время файлов в stage выставляется по последнему коммиту: повторная сборка того же коммита даёт тот же набор файлов.
#>
[CmdletBinding()]
param(
    # Версия установщика; по умолчанию — <Version> из service\Directory.Build.props.
    [string]$Version,
    [string]$PgRoot = 'C:\Program Files\PostgreSQL\16',
    [string]$Apk = 'C:\Signa\app\build\outputs\apk\release\signa-tsd-release.apk',
    [string]$Dotnet = 'C:\Projects\_tools\dotnet10\dotnet.exe',
    [string]$Iscc,
    [string]$OutDir,
    # Собрать без APK (например, на машине без сборки приложения). Панель тогда подскажет, что APK нет.
    [switch]$NoApk
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$here = $PSScriptRoot
$repo = (Resolve-Path (Join-Path $here '..\..')).Path
if (-not $OutDir) { $OutDir = Join-Path $here 'out' }
$stage = Join-Path $OutDir 'stage'
$sw = [Diagnostics.Stopwatch]::StartNew()

function Step($text) { Write-Host "== $text" -ForegroundColor Cyan }

if (-not $Version) {
    [xml]$props = Get-Content (Join-Path $repo 'service\Directory.Build.props') -Raw
    $Version = ($props.Project.PropertyGroup | ForEach-Object { $_.Version } | Where-Object { $_ } | Select-Object -First 1)
}
if ($Version -notmatch '^\d+\.\d+\.\d+$') { throw "Version must be X.Y.Z, got '$Version'" }

if (-not $Iscc) {
    $Iscc = @("${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe", "$env:ProgramFiles\Inno Setup 6\ISCC.exe", "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe") |
        Where-Object { Test-Path $_ } | Select-Object -First 1
    if (-not $Iscc) { throw 'Inno Setup 6 not found: winget install JRSoftware.InnoSetup (see tools/installer/README.md)' }
}
if (-not (Test-Path $Dotnet)) { throw "dotnet not found: $Dotnet" }
foreach ($exe in 'initdb', 'pg_ctl', 'postgres', 'pg_dump', 'pg_restore') {
    if (-not (Test-Path "$PgRoot\bin\$exe.exe")) { throw "PostgreSQL binaries not found: $PgRoot\bin\$exe.exe" }
}
if (-not $NoApk -and -not (Test-Path $Apk)) { throw "APK not found: $Apk (build the app or pass -NoApk)" }

if (Test-Path $stage) { Remove-Item $stage -Recurse -Force }
New-Item -ItemType Directory -Force $stage | Out-Null

Step "Publish Signa.Service $Version"
$env:DOTNET_ROOT = Split-Path $Dotnet
$env:DOTNET_CLI_TELEMETRY_OPTOUT = '1'
$env:DOTNET_NOLOGO = '1'
& $Dotnet publish (Join-Path $repo 'service\src\Signa.Service') -c Release -r win-x64 --self-contained `
    -p:Version=$Version -p:DebugType=none -p:DebugSymbols=false -p:ContinuousIntegrationBuild=true -p:Deterministic=true `
    -p:GenerateDocumentationFile=false -o $stage --nologo -v quiet
if ($LASTEXITCODE -ne 0) { throw "dotnet publish failed ($LASTEXITCODE)" }

Step "PostgreSQL from $PgRoot"
$pg = Join-Path $stage 'pgsql'
New-Item -ItemType Directory -Force "$pg\bin" | Out-Null
Copy-Item "$PgRoot\bin\*.dll" "$pg\bin"
foreach ($exe in 'initdb', 'pg_ctl', 'postgres', 'pg_dump', 'pg_restore') { Copy-Item "$PgRoot\bin\$exe.exe" "$pg\bin" }
# lib: модули сервера (pg_trgm, plpgsql и т. п.); без pgxs (сборка расширений) и статических .lib.
robocopy "$PgRoot\lib" "$pg\lib" /E /XD pgxs /XF *.lib *.pdb /NFL /NDL /NJH /NJS /NP | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy lib failed ($LASTEXITCODE)" }
# share: timezone, extension, шаблоны initdb; без переводов (lc_messages = 'C') и документации.
robocopy "$PgRoot\share" "$pg\share" /E /XD locale doc man /NFL /NDL /NJH /NJS /NP | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy share failed ($LASTEXITCODE)" }
$pgVersion = (& "$PgRoot\bin\postgres.exe" --version) -replace '^postgres \(PostgreSQL\) ', ''
Write-Host "   PostgreSQL $pgVersion"

if (-not $NoApk) {
    Step "TSD app from $Apk"
    $app = Join-Path $stage 'app'
    New-Item -ItemType Directory -Force $app | Out-Null
    Copy-Item $Apk (Join-Path $app 'signa-tsd.apk')
    $meta = Join-Path (Split-Path $Apk) 'output-metadata.json'
    $versionName = $null; $versionCode = 0
    if (Test-Path $meta) {
        $el = (Get-Content $meta -Raw | ConvertFrom-Json).elements | Select-Object -First 1
        $versionName = $el.versionName; $versionCode = [long]$el.versionCode
    }
    $info = [ordered]@{
        versionName = $versionName
        versionCode = $versionCode
        sha256      = (Get-FileHash $Apk -Algorithm SHA256).Hash.ToLowerInvariant()
        size        = (Get-Item $Apk).Length
    }
    [IO.File]::WriteAllText((Join-Path $app 'version.json'), ($info | ConvertTo-Json), [Text.UTF8Encoding]::new($false))
    Write-Host "   APK $versionName ($versionCode), $([math]::Round($info.size / 1MB, 1)) MB"
}

# Время файлов = время последнего коммита: архив не зависит от момента сборки.
$stamp = [DateTime]::Parse((git -C $repo log -1 --format=%cI)).ToUniversalTime()
Get-ChildItem $stage -Recurse -File | ForEach-Object { $_.LastWriteTimeUtc = $stamp }

Step "Inno Setup: $Iscc"
& $Iscc /Q "/DAppVersion=$Version" "/DStageDir=$stage" "/DOutputDir=$OutDir" (Join-Path $here 'signa.iss')
if ($LASTEXITCODE -ne 0) { throw "ISCC failed ($LASTEXITCODE)" }

$setup = Get-Item (Join-Path $OutDir "Signa-Setup-$Version.exe")
$stageMb = [math]::Round(((Get-ChildItem $stage -Recurse -File | Measure-Object Length -Sum).Sum) / 1MB, 1)
Write-Host ""
Write-Host "Setup: $($setup.FullName)" -ForegroundColor Green
Write-Host ("Size:  {0:N1} MB (installed files {1} MB), SHA-256 {2}" -f ($setup.Length / 1MB), $stageMb, (Get-FileHash $setup -Algorithm SHA256).Hash.ToLowerInvariant())
Write-Host ("Time:  {0:N0} s" -f $sw.Elapsed.TotalSeconds)
