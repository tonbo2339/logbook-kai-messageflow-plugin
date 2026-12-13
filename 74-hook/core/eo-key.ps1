<#
フックのペアリングキー (航海日誌改の「MessageFlow 設定」に表示されるキー) を設定する。set-key.bat から呼ぶ。
値は 74-hook\settings.ini の key= の行に書く (ほかの行は残す)。フックは、観測儀の起動時に読む。
キーが無いと、フックは航海日誌改へつなぎにいかない (ほかのプロセスへ通信を送らないため)。
  -Key を省くと、入力を聞く。前後の空白・改行は取り除く。
  -File は、テスト用 (settings.ini の場所を変える)。
#>
param([string]$Key, [string]$File)
. (Join-Path $PSScriptRoot 'eo-common.ps1')

if (-not $File) { $File = Join-Path (Split-Path $PSScriptRoot -Parent) 'settings.ini' }

$lines = @()
if (Test-Path -LiteralPath $File) { $lines = @(Get-Content -LiteralPath $File -Encoding UTF8) }
$current = ''
foreach ($line in $lines) {
    if ($line -match '^\s*key\s*=\s*(\S*)\s*$') { $current = $Matches[1] }
}
# キーの値そのものは、画面に出さない
Write-Host "現在のペアリングキー: $(if (Test-PairingKey $current) { '設定済み' } else { '未設定' })"

if (-not $PSBoundParameters.ContainsKey('Key')) {
    $Key = Read-Host 'ペアリングキーを貼り付けて Enter (航海日誌改の「MessageFlow 設定」に表示されるキー)'
}
$Key = "$Key" -replace '\s', ''
if (-not (Test-PairingKey $Key)) {
    Fail 'キーの形式が正しくありません。航海日誌改に表示されるキー (43 文字) をそのまま貼り付けてください。'
}

$kept = @($lines | Where-Object { $_ -notmatch '^\s*key\s*=' })
if ($kept.Count -eq 0) { $kept = @('; 七四式フックの設定 (change-port.bat・set-key.bat で変更できます)') }
try {
    Set-Content -LiteralPath $File -Value ($kept + "key=$Key") -Encoding UTF8
} catch {
    Fail "保存できませんでした: $File ($($_.Exception.Message))"
}
Ok "ペアリングキーを保存しました ($File)。"

if ($env:EO_MESSAGEFLOW_KEY) {
    Warn '環境変数 EO_MESSAGEFLOW_KEY が設定されています。環境変数が優先されるため、使わない場合は削除してください。'
}
if (Get-Process -Name 'ElectronicObserver', 'EoLauncher' -ErrorAction SilentlyContinue) {
    Warn '観測儀が起動中です。いったん閉じて、ショートカットから起動し直すと反映されます。'
} else {
    Ok '次に観測儀をショートカットから起動したときから反映されます。'
}
exit 0
