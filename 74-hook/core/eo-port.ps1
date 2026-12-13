<#
フックの送り先のポート (航海日誌改の messageflow のポート) を変える。change-port.bat から呼ぶ。
値は 74-hook\settings.ini の port= の行に書く (ほかの行は残す)。フックは、観測儀の起動時に読む。
  -Port を省くと、入力を聞く。空のまま Enter なら、既定の 8890 に戻す。
  -File は、テスト用 (settings.ini の場所を変える)。
#>
param([string]$Port, [string]$File)
. (Join-Path $PSScriptRoot 'eo-common.ps1')

$Default = 8890
if (-not $File) { $File = Join-Path (Split-Path $PSScriptRoot -Parent) 'settings.ini' }

$lines = @()
if (Test-Path -LiteralPath $File) { $lines = @(Get-Content -LiteralPath $File -Encoding UTF8) }
$current = $Default
foreach ($line in $lines) {
    if ($line -match '^\s*port\s*=\s*(\d+)\s*$') { $current = [int]$Matches[1] }
}
Write-Host "今の送り先のポート: $current"

if (-not $PSBoundParameters.ContainsKey('Port')) {
    $Port = Read-Host "新しいポート (1 から 65535。航海日誌改の MessageFlow の設定と同じ番号。空のまま Enter で $Default に戻す)"
}
$Port = "$Port".Trim()
if ($Port -eq '') { $Port = "$Default" }
$number = 0
if (-not [int]::TryParse($Port, [ref]$number) -or $number -lt 1 -or $number -gt 65535) {
    Fail "ポートは 1 から 65535 の数字で入れてください: $Port"
}

$kept = @($lines | Where-Object { $_ -notmatch '^\s*port\s*=' })
if ($kept.Count -eq 0) { $kept = @('; 七四式フックの設定 (change-port.bat で変更できます)') }
try {
    Set-Content -LiteralPath $File -Value ($kept + "port=$number") -Encoding UTF8
} catch {
    Fail "保存できませんでした: $File ($($_.Exception.Message))"
}
Ok "送り先のポートを $number にしました ($File)。"

if ($env:EO_MESSAGEFLOW_PORT) {
    Warn "環境変数 EO_MESSAGEFLOW_PORT ($env:EO_MESSAGEFLOW_PORT) が設定されています。環境変数が優先されるため、使わない場合は削除してください。"
}
if (Get-Process -Name 'ElectronicObserver', 'EoLauncher' -ErrorAction SilentlyContinue) {
    Warn '観測儀が起動中です。いったん閉じて、ショートカットから起動し直すと反映されます。'
} else {
    Ok '次に観測儀をショートカットから起動したときから反映されます。'
}
exit 0
