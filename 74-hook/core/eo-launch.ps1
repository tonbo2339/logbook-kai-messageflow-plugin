<#
七四式電子観測儀 (iwakawa 版 / EN 版) を、航海日誌改へ送るフックつきで起動する。start-iwakawa.bat / start-en.bat と、
セットアップ (eo-setup.ps1) が作ったショートカットから呼ばれる。順に確かめて、結果を [成功] [失敗] [注意] で知らせる。
ショートカットは、ここでは作らない (セットアップで作る)。

  -Kind iwakawa|en   どちらの版か
  -Folder <フォルダー>  ElectronicObserver.exe のあるフォルダー
  -CheckOnly         確かめるだけ (起動しない)
  -HookDir           EoForward.dll などのある場所 (既定: このスクリプトのあるフォルダー。テスト用)
  -GuiErrors         失敗を、メッセージ ボックスでも知らせる (黒い窓を出さない、EN 版のショートカット用)

観測儀のフォルダーには、何も作らない・書き換えない。終了コード: 0 = 成功、1 = 失敗 (起動していない)。
#>
param(
    [Parameter(Mandatory = $true)][ValidateSet('iwakawa', 'en')][string]$Kind,
    [string]$Folder = '',
    [switch]$CheckOnly,
    [string]$HookDir = '',
    [switch]$GuiErrors
)
$ErrorActionPreference = 'Stop'
# param の既定値の中では、$PSScriptRoot が空になる (PowerShell 5.1) ので、ここで入れる
if (-not $HookDir) { $HookDir = $PSScriptRoot }
. (Join-Path $PSScriptRoot 'eo-common.ps1')
$global:EoGuiErrors = [bool]$GuiErrors

# ---- 1. 観測儀のフォルダーが、正しい場所か ----
$target = Resolve-ObserverFolder $Folder $Kind "start-$Kind.bat <観測儀のフォルダー>"
$Folder = $target.Folder

# ---- 2. フックが作ってあるか ----
if (-not (Test-HookFiles $Kind $HookDir)) {
    Fail "$((Get-HookFileNames $Kind) -join ', ') がありません ($HookDir)。先に setup.bat か build.bat を実行してください。"
}
Ok "フックのファイルを確認しました: $((Get-HookFileNames $Kind) -join ', ')"

# ---- 3. EN 版は、.NET 10 の Desktop ランタイムが要る ----
if ($Kind -eq 'en') {
    $runtimes = Join-Path $env:ProgramFiles 'dotnet\shared\Microsoft.WindowsDesktop.App'
    $found = $false
    if (Test-Path -LiteralPath $runtimes) {
        $found = @(Get-ChildItem -LiteralPath $runtimes -Directory | Where-Object { $_.Name -like '10.*' }).Count -gt 0
    }
    if ($found) { Ok '.NET 10 の Desktop ランタイムを確認しました' }
    else { Warn ".NET 10 の Desktop ランタイムが見つかりません。起動すると、EN 版が『足りないもの』の確認を出します (Install を押すと入ります)。" }
}

if ($CheckOnly) {
    Ok '確認だけ行いました (起動していません)。'
    exit 0
}

# ---- 4. 起動 ----
try {
    if ($Kind -eq 'iwakawa') {
        $process = Start-Process -FilePath (Join-Path $HookDir 'EoLauncher.exe') -ArgumentList "`"$Folder`"" -PassThru
    } else {
        $env:EO_HOOK_DIR = $HookDir
        $env:DOTNET_STARTUP_HOOKS = Join-Path $HookDir 'EoForward.dll'
        $process = Start-Process -FilePath $target.Exe -WorkingDirectory $Folder -PassThru
    }
} catch {
    Fail "起動できませんでした: $($_.Exception.Message)"
}
Start-Sleep -Seconds 3
if ($process.HasExited) {
    Fail "起動しましたが、すぐに終了しました (終了コード $($process.ExitCode))。$HookDir\forward.log を見てください。"
}
Ok "起動しました (プロセス $($process.Id))。"
exit 0
