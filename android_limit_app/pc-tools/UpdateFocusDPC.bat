@echo off
setlocal DisableDelayedExpansion
set "FOCUS_BATCH=%~f0"
set "FOCUS_CLOSE_ONLY="
if /i "%~1"=="/close" set "FOCUS_CLOSE_ONLY=1"
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -Command "try { $text = [IO.File]::ReadAllText($env:FOCUS_BATCH, [Text.Encoding]::UTF8); $body = $text.Substring($text.IndexOf('#' + 'FOCUS-POWERSHELL')); & ([scriptblock]::Create($body)); exit 0 } catch { Write-Host $_.Exception.Message -ForegroundColor Red; exit 1 }"
set "rc=%ERRORLEVEL%"
if not "%rc%"=="0" echo FocusDPC update did not complete. See the message above.
pause
exit /b %rc%
#FOCUS-POWERSHELL
# Windows PowerShell 5.1. The ASCII batch header reads this section as UTF-8.
$ErrorActionPreference = 'Stop'
$package = 'io.github.focusdpc'
$repo = 'https://github.com/entya314/android_limit_app_ai.git'
$toolsVersion = '36.0.0'

function Find-File([string[]]$Paths, [string]$Message) {
    foreach ($p in $Paths) {
        if ($p -and (Test-Path -LiteralPath $p -PathType Leaf)) { return $p }
    }
    throw $Message
}

function Invoke-Adb([string[]]$Arguments) {
    $lines = & $adb -s $serial @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "ADB に失敗しました。USB接続とデバッグ許可を確認してください。 $lines"
    }
    return ($lines -join "`n").Trim()
}

function Invoke-Maintenance([string]$Method) {
    $output = Invoke-Adb @('shell','content','call','--user','0','--uri',
        'content://io.github.focusdpc.maintenance','--method',$Method)
    if ($output -notmatch 'payload=([a-zA-Z0-9+/=]+)') {
        throw 'PC一時許可機能に接続できません。FocusDPC 0.1.3-beta 以降が必要です。'
    }
    $reply = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($Matches[1])) | ConvertFrom-Json
    if ($reply.code -eq 'DNS_RESTORE_FAILED') {
        throw 'DNS_RESTORE_FAILED インストールは禁止済みです。NextDNSの復帰を再試行中です。通信を確認し、UpdateFocusDPC.bat /close を実行してください。'
    }
    if ($reply.success -ne $true) { throw "PC一時許可の処理に失敗しました。 $($reply.code)" }
    if ($Method -eq 'status' -and $reply.code -eq 'OPEN' -and $reply.dnsPaused -eq $true) {
        throw 'NextDNSが一時解除中です。先に BlockInstall.cmd または UpdateFocusDPC.bat /close で元の設定に戻してください。'
    }
    if ($Method -eq 'open' -and $reply.dnsPaused -eq $true) {
        Write-Host '更新中はNextDNSも一時解除します。'
    }
    return $reply.code
}

function Restore-Block {
    # APKの上書き直後はProviderの起動に時間がかかる場合があります。
    for ($i = 0; $i -lt 4; $i++) {
        if ($i -gt 0) { Start-Sleep -Seconds 3 }
        try {
            if ((Invoke-Maintenance 'close') -eq 'BLOCKED' -and
                (Invoke-Maintenance 'status') -eq 'BLOCKED') {
                Write-Host 'インストール禁止への復帰を確認しました。' -ForegroundColor Green
                return
            }
        } catch {
            if ($_.Exception.Message -like 'DNS_RESTORE_FAILED*') { throw }
            Write-Warning $_.Exception.Message
        }
    }
    throw '禁止への復帰を確認できません。対象端末を再接続し UpdateFocusDPC.bat /close を実行してください。'
}

function Read-InstalledApk([string]$Destination) {
    $paths = Invoke-Adb @('shell','pm','path','--user','0',$package)
    if ($paths -notmatch '(?m)^package:(/[^\r\n]+/base\.apk)\r?$') {
        throw 'インストール済みの FocusDPC を確認できません。新規インストールは行いません。'
    }
    $null = Invoke-Adb @('pull',$Matches[1],$Destination)
    if (!(Test-Path -LiteralPath $Destination -PathType Leaf)) { throw '端末のAPKを取得できません。' }
}

function Get-ApkInfo([string]$Path) {
    $meta = & $aapt dump badging $Path
    if ($LASTEXITCODE -ne 0 -or ($meta -join "`n") -notmatch "(?m)^package: name='io\.github\.focusdpc' versionCode='(\d+)' versionName='([^']+)'") {
        throw 'APKのパッケージ名またはバージョンを確認できません。'
    }
    $code = [long]$Matches[1]
    $version = $Matches[2]
    $cert = & $java -jar $signer verify --print-certs $Path
    $keys = @($cert | Where-Object { $_ -match '^Signer #\d+ certificate SHA-256 digest: [a-fA-F0-9]{64}$' })
    if ($LASTEXITCODE -ne 0 -or $keys.Count -ne 1) { throw 'APKの署名を確認できません。' }
    return [pscustomobject]@{ Code = $code; Version = $version; Signer = $keys[0] }
}

function Get-DnsHostname {
    $valid = '\A(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+dns\.nextdns\.io\z'
    $mode = Invoke-Adb @('shell','settings','get','global','private_dns_mode')
    if ($mode -eq 'hostname') {
        $name = Invoke-Adb @('shell','settings','get','global','private_dns_specifier')
        if ($name.Length -le 253 -and $name -match $valid) { return $name }
    }
    $name = (Read-Host '現在のNextDNSホスト名を入力してください（例 abc123.dns.nextdns.io、空欄で中止）').Trim()
    if ($name.Length -gt 253 -or $name -notmatch $valid) { throw '有効なNextDNSホスト名が必要です。' }
    return $name
}

function Update-Phone([string]$Work) {
    $oldApk = Join-Path $Work 'installed.apk'
    Read-InstalledApk $oldApk
    $old = Get-ApkInfo $oldApk
    Write-Host "現在の FocusDPC  $($old.Version)"
    $initial = Invoke-Maintenance 'status'
    if ($initial -notin @('BLOCKED','OPEN')) {
        throw "スマホの一時許可を終了し、ポリシーを適用してから再実行してください。 $initial"
    }
    $dnsName = Get-DnsHostname

    Write-Host '[2/5] GitHub から main を取得しています。'
    $checkout = Join-Path $Work 'src'
    & git.exe -c core.longpaths=true clone --quiet --depth 1 --single-branch --branch main -- $repo $checkout
    if ($LASTEXITCODE -ne 0) { throw '取得に失敗しました。Git for Windows と GitHub のアクセス権を確認してください。' }
    $project = Join-Path $checkout 'android_limit_app'
    $config = Join-Path $project 'app/src/main/java/io/github/focusdpc/PolicyConfig.kt'
    $source = [IO.File]::ReadAllText($config)
    $placeholder = 'const val NEXTDNS_HOSTNAME = "YOUR_ID.dns.nextdns.io"'
    if (!$source.Contains($placeholder)) { throw 'NextDNS設定の形式が変わったため、安全のため中止します。' }
    [IO.File]::WriteAllText($config, $source.Replace($placeholder, ('const val NEXTDNS_HOSTNAME = "' + $dnsName + '"')), [Text.UTF8Encoding]::new($false))

    Write-Host '[3/5] 一時フォルダでAPKをビルドし、署名を照合しています。'
    Push-Location -LiteralPath $project
    try {
        & .\gradlew.bat --console=plain :app:assembleDebug
        if ($LASTEXITCODE -ne 0) { throw 'ビルドに失敗しました。JDK、SDK と上のエラーを確認してください。' }
    } finally { Pop-Location }
    $apk = Join-Path $project 'app/build/outputs/apk/debug/app-debug.apk'
    $new = Get-ApkInfo $apk
    if ($old.Signer -ne $new.Signer) {
        throw '署名が違います。アンインストールせず、以前の署名鍵を使えるWindowsユーザーで実行してください。'
    }
    if ($new.Code -lt $old.Code) { throw '端末側のバージョンが新しいため中止しました。' }
    $hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash
    if ($hash -eq (Get-FileHash -LiteralPath $oldApk -Algorithm SHA256).Hash) {
        Write-Host '同じAPKがインストール済みです。制限は変更していません。'
        return
    }

    Write-Host "[4/5] FocusDPC $($old.Version) -> $($new.Version) を上書きします。USBを抜かないでください。"
    $state = Invoke-Maintenance 'status'
    if ($state -notin @('BLOCKED','OPEN')) { throw "端末の制限状態を確認してください。 $state" }
    try {
        if ($state -eq 'BLOCKED' -and (Invoke-Maintenance 'open') -notin @('OPENED','OPEN')) {
            throw '一時許可を開始できませんでした。'
        }
        $result = Invoke-Adb @('install','-t','-r',$apk)
        if ($result -notmatch '(?m)^Success\s*$') { throw "上書きに失敗しました。 $result" }
    } finally {
        Write-Host '[5/5] インストール禁止に戻しています。'
        Restore-Block
    }
    $after = Join-Path $Work 'updated.apk'
    Read-InstalledApk $after
    if ((Get-FileHash -LiteralPath $after -Algorithm SHA256).Hash -ne $hash) {
        throw '上書き後のAPKが一致しません。端末でバージョンを確認してください。'
    }
    Write-Host "更新完了  FocusDPC $($new.Version) 端末のAPKを照合しました。" -ForegroundColor Green
}

Write-Host '[1/5] USBで接続したスマホを確認しています。'
$roots = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA\Android\Sdk")
$adb = Find-File @($roots | Where-Object { $_ } | ForEach-Object { Join-Path $_ 'platform-tools/adb.exe' }) 'Android SDK Platform-Tools が見つかりません。ANDROID_HOME を確認してください。'
$serial = (& $adb -d get-serialno | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $serial -notmatch '\A[a-zA-Z0-9_-]+\z' -or $serial -eq 'unknown') {
    throw 'USBデバッグを許可したスマホを1台だけ接続してください。'
}
Write-Host "USB  $serial"
if ($env:FOCUS_CLOSE_ONLY) { Restore-Block; return }

$sdk = Split-Path (Split-Path $adb -Parent) -Parent
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
$tools = Join-Path $sdk "build-tools/$toolsVersion"
$signer = Find-File @((Join-Path $tools 'lib/apksigner.jar')) 'Android SDK Build Tools 36.0.0 が必要です。'
$aapt = Find-File @((Join-Path $tools 'aapt2.exe')) 'aapt2.exe が見つかりません。'
$javaRoots = @($env:JAVA_HOME, "$env:ProgramFiles\Android\Android Studio\jbr")
$java = Find-File @($javaRoots | Where-Object { $_ } | ForEach-Object { Join-Path $_ 'bin/java.exe' }) 'JDK 17の場所を JAVA_HOME に指定してください。'
$env:JAVA_HOME = Split-Path (Split-Path $java -Parent) -Parent
$work = Join-Path ([IO.Path]::GetTempPath()) ('fdpc-' + [guid]::NewGuid().ToString('N').Substring(0,12))
$null = New-Item -ItemType Directory -Path $work
try {
    Update-Phone $work
} finally {
    try { Remove-Item -LiteralPath $work -Force -Recurse -ErrorAction Stop }
    catch { Write-Warning "一時フォルダを削除できませんでした。不要になったら削除してください。 $work" }
}
