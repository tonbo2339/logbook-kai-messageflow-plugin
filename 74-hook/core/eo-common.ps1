<#
eo-setup.ps1・eo-launch.ps1・eo-port.ps1・eo-key.ps1 が、読み込んで使う共通の部品 (単独では動かさない)。
結果は [成功] [失敗] [注意] で知らせる。Fail は、メッセージを出して、スクリプトを終了コード 1 で終える。
$global:EoGuiErrors が true のとき、失敗を、メッセージ ボックスでも知らせる (黒い窓を出さない、EN 版のショートカット用)。
#>
$global:EoGuiErrors = $false
$script:Labels = @{ iwakawa = '岩川'; en = 'EN' }      # ショートカットの名前に使う
$script:KindNames = @{ iwakawa = '岩川版'; en = 'EN 版' }  # メッセージに使う

function Say([string]$tag, [string]$message, [string]$color) {
    Write-Host "[$tag] $message" -ForegroundColor $color
}
function Ok([string]$m) { Say '成功' $m 'Green' }
function Warn([string]$m) { Say '注意' $m 'Yellow' }
function Fail([string]$m) {
    Say '失敗' $m 'Red'
    if ($global:EoGuiErrors) {
        Add-Type -AssemblyName System.Windows.Forms
        [void][System.Windows.Forms.MessageBox]::Show($m, 'ElectronicObserver (航海日誌改連携)', 'OK', 'Error')
    }
    exit 1
}

<#
フォルダーの中身から、観測儀の版を見分ける。'en' (ElectronicObserver.runtimeconfig.json がある = .NET 10)、
'iwakawa' (ElectronicObserver.exe.config がある = .NET Framework)、どちらでもなければ ''。
#>
function Get-ObserverKind([string]$Folder) {
    if (Test-Path -LiteralPath (Join-Path $Folder 'ElectronicObserver.runtimeconfig.json')) { return 'en' }
    if (Test-Path -LiteralPath (Join-Path $Folder 'ElectronicObserver.exe.config')) { return 'iwakawa' }
    return ''
}

<#
観測儀のフォルダーが正しい場所かを確かめる。正しければ、@{ Folder; Exe; Kind } を返す。正しくなければ、理由を言って終了。
$Kind が 'auto' なら、フォルダーの中身から、iwakawa 版か EN 版かを見分ける。
#>
function Resolve-ObserverFolder([string]$Folder, [string]$Kind, [string]$Usage) {
    if ([string]::IsNullOrWhiteSpace($Folder)) {
        Fail "観測儀のフォルダー (ElectronicObserver.exe のあるフォルダー) を指定してください。`n使い方: $Usage"
    }
    if (-not (Test-Path -LiteralPath $Folder -PathType Container)) {
        Fail "フォルダーが見つかりません: $Folder"
    }
    $Folder = (Resolve-Path -LiteralPath $Folder).Path.TrimEnd('\')
    $exe = Join-Path $Folder 'ElectronicObserver.exe'
    if (-not (Test-Path -LiteralPath $exe)) {
        $sub = Join-Path $Folder 'ElectronicObserver'
        if (Test-Path -LiteralPath (Join-Path $sub 'ElectronicObserver.exe')) {
            Fail "ここには ElectronicObserver.exe がありません: $Folder`n1 つ下の「$sub」が、観測儀のフォルダーのようです。そちらを指定してください。"
        }
        Fail "ここには ElectronicObserver.exe がありません (観測儀のフォルダーではありません): $Folder"
    }
    $detected = Get-ObserverKind $Folder
    $isEn = $detected -eq 'en'
    $isIwakawa = $detected -eq 'iwakawa'
    if ($Kind -eq 'auto') {
        if ($isEn) { $Kind = 'en' }
        elseif ($isIwakawa) { $Kind = 'iwakawa' }
        else { Fail "どちらの版か分かりません (ElectronicObserver.runtimeconfig.json も ElectronicObserver.exe.config もありません): $Folder" }
    } elseif ($Kind -eq 'iwakawa' -and $isEn) {
        Fail "このフォルダーは EN 版 (.NET 10) のようです: $Folder`nEN 版は start-en.bat で起動してください。"
    } elseif ($Kind -eq 'en' -and -not $isEn) {
        $why = if ($isIwakawa) { '岩川版 (.NET Framework) のようです' } else { 'EN 版のフォルダーではないようです (ElectronicObserver.runtimeconfig.json がありません)' }
        Fail "このフォルダーは$why : $Folder`n岩川版は start-iwakawa.bat で起動してください。"
    }
    Ok "観測儀のフォルダーを確認しました ($($script:KindNames[$Kind])): $Folder"
    return @{ Folder = $Folder; Exe = $exe; Kind = $Kind }
}

<#
ペアリングキー (航海日誌改の「MessageFlow 設定」に表示されるキー) の形か。base64url の 43 文字 = 32 バイト。
#>
function Test-PairingKey([string]$Key) {
    if ($Key -cnotmatch '^[A-Za-z0-9_-]{43}$') { return $false }
    try {
        return ([Convert]::FromBase64String(($Key -replace '-', '+' -replace '_', '/') + '=')).Length -eq 32
    } catch {
        return $false
    }
}

<#
フックが読むペアリングキーが、設定されているか (環境変数 EO_MESSAGEFLOW_KEY か、settings.ini の key=)。
#>
function Test-HookKeySet([string]$SettingsFile) {
    if ($env:EO_MESSAGEFLOW_KEY) { return (Test-PairingKey ($env:EO_MESSAGEFLOW_KEY -replace '\s', '')) }
    if (-not (Test-Path -LiteralPath $SettingsFile)) { return $false }
    foreach ($line in @(Get-Content -LiteralPath $SettingsFile -Encoding UTF8)) {
        if ($line -match '^\s*key\s*=\s*(\S*)\s*$' -and (Test-PairingKey $Matches[1])) { return $true }
    }
    return $false
}

function Get-HookFileNames([string]$Kind) {
    if ($Kind -eq 'iwakawa') { return @('EoLauncher.exe', 'EoForward.dll') }
    return @('EoForward.dll')
}

function Test-HookFiles([string]$Kind, [string]$HookDir) {
    foreach ($name in (Get-HookFileNames $Kind)) {
        if (-not (Test-Path -LiteralPath (Join-Path $HookDir $name))) { return $false }
    }
    return $true
}
