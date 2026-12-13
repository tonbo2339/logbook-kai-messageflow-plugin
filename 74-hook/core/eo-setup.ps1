<#
セットアップ。七四式電子観測儀 (iwakawa 版 / EN 版) を、航海日誌改へ送るフックつきで起動できるようにする。初めに 1 度だけ実行する。
  1. 観測儀のフォルダーが、正しい場所かを確かめる (版は、フォルダーの中身から見分ける)
  2. フックをビルドする (まだ作っていなければ)
  3. ショートカットを、74-hook (setup.bat と同じ所) に作る (観測儀と同じアイコン)
  4. ペアリングキーが未設定なら、set-key.bat で入力するよう知らせる (キーが無いと、フックは送らない)
結果は [成功] [失敗] [注意] で知らせる。観測儀のフォルダーには、何も作らない・書き換えない。終了コード: 0 = 成功、1 = 失敗。

  -Folder <フォルダー>  ElectronicObserver.exe のあるフォルダー。省略すると、74-hook と同じ階層から探す
  -SearchDir         省略したときに、観測儀を探す場所 (既定: このフォルダーの 1 つ上。テスト用)
  -Kind auto|iwakawa|en  既定の auto は、フォルダーの中身から見分ける
  -ShortcutDir       ショートカットを作る場所 (既定: 74-hook。setup.bat と同じ所)
  -HookDir           フックのある場所 (既定: このスクリプトのあるフォルダー。テスト用)
  -SkipBuild         ビルドしない (テスト用)
  -SettingsFile      ペアリングキーを探す settings.ini (既定: 74-hook\settings.ini。テスト用)
#>
param(
    [string]$Folder = '',
    [ValidateSet('auto', 'iwakawa', 'en')][string]$Kind = 'auto',
    [string]$SearchDir = '',
    [string]$ShortcutDir = '',
    [string]$HookDir = '',
    [switch]$SkipBuild,
    [string]$SettingsFile = ''
)
$ErrorActionPreference = 'Stop'
# param の既定値の中では、$PSScriptRoot が空になる (PowerShell 5.1) ので、ここで入れる
if (-not $HookDir) { $HookDir = $PSScriptRoot }
# このスクリプトは、74-hook の中の core フォルダーにある。ショートカットは 74-hook (setup.bat と同じ所) に作り、観測儀は 74-hook と同じ階層から探す
$RootDir = Split-Path $PSScriptRoot -Parent
if (-not $ShortcutDir) { $ShortcutDir = $RootDir }
if (-not $SearchDir) { $SearchDir = Split-Path $RootDir -Parent }
if (-not $SettingsFile) { $SettingsFile = Join-Path $RootDir 'settings.ini' }
. (Join-Path $PSScriptRoot 'eo-common.ps1')
$Usage = 'setup.bat <観測儀のフォルダー>'

<#
1 つの観測儀について、フックのビルド (まだなら) とショートカットの作成を行う。$Target は Resolve-ObserverFolder の結果。
#>
function Install-Target($Target) {
    $folder = $Target.Folder
    $kind = $Target.Kind

    # ---- 2. フックのビルド ----
    if (Test-HookFiles $kind $HookDir) {
        Ok "フックは、すでに作ってあります: $((Get-HookFileNames $kind) -join ', ')"
    } elseif ($SkipBuild) {
        Fail "フックがありません ($HookDir)。-SkipBuild を外して、もう一度実行してください。"
    } else {
        Write-Host 'フックを作ります (build.ps1)...'
        & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'build.ps1')
        if ($LASTEXITCODE -ne 0 -or -not (Test-HookFiles $kind $HookDir)) {
            Fail 'フックを作れませんでした。上のメッセージを見てください。'
        }
        Ok 'フックを作りました'
    }

    # ---- 3. ショートカット ----
    $label = $script:Labels[$kind]
    $kindName = $script:KindNames[$kind]
    $linkPath = Join-Path $ShortcutDir "ElectronicObserver ($label・航海日誌改連携).lnk"
    try {
        $shell = New-Object -ComObject WScript.Shell
        if (Test-Path -LiteralPath $linkPath) {
            $existing = $shell.CreateShortcut($linkPath)
            # 引用符ごと、文字どおりに探す (-like だと、[ ] がパターンになる。引用符なしだと、C:\EO が C:\EO2 に一致する)
            if ($existing.Arguments.IndexOf("`"$folder`"", [StringComparison]::OrdinalIgnoreCase) -ge 0) {
                Ok "ショートカットは、すでにあります: $linkPath"
            } else {
                Warn "ショートカットが、別のフォルダーを指しています (そのままにします。作り直すなら、消してからもう一度): $linkPath"
            }
        } else {
            $link = $shell.CreateShortcut($linkPath)
            if ($kind -eq 'iwakawa') {
                $link.TargetPath = Join-Path $HookDir 'EoLauncher.exe'
                $link.Arguments = "`"$folder`""
            } else {
                $link.TargetPath = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
                $link.Arguments = "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$(Join-Path $PSScriptRoot 'eo-launch.ps1')`" -Kind en -Folder `"$folder`" -GuiErrors"
                $link.WindowStyle = 7  # 最小化 (黒い窓を目立たせない)
            }
            $link.WorkingDirectory = $folder
            $link.IconLocation = "$($Target.Exe),0"  # 観測儀と同じアイコン
            $link.Description = "七四式電子観測儀 ($kindName) を、航海日誌改へ送るフックつきで起動する"
            $link.Save()
            if (-not (Test-Path -LiteralPath $linkPath)) { Fail "ショートカットを保存しましたが、ファイルが見つかりません: $linkPath" }
            Ok "ショートカットを作りました: $linkPath"
        }
    } catch {
        Fail "ショートカットを作れませんでした: $($_.Exception.Message)"
    }

    Ok "セットアップが終わりました ($kindName)。次からは、ショートカットを開けば、フックつきで起動します。"
}

# ---- 1. 観測儀のフォルダー ----
$targets = @()
if ([string]::IsNullOrWhiteSpace($Folder)) {
    # 指定がなければ、74-hook と同じ階層のフォルダーから、観測儀を探す
    foreach ($d in Get-ChildItem -LiteralPath $SearchDir -Directory -ErrorAction SilentlyContinue) {
        if ($d.FullName.TrimEnd('\') -eq $RootDir.TrimEnd('\')) { continue }
        if (-not (Test-Path -LiteralPath (Join-Path $d.FullName 'ElectronicObserver.exe'))) { continue }
        if (Get-ObserverKind $d.FullName) { $targets += Resolve-ObserverFolder $d.FullName $Kind $Usage }
        else { Warn "どちらの版か分からないので、飛ばします: $($d.FullName)" }
    }
    if ($targets.Count -eq 0) {
        Fail "観測儀のフォルダーが見つかりません (探した場所: $SearchDir)。`n74-hook フォルダーを、観測儀 (ElectronicObserver.exe があるフォルダー) と同じ階層に置いてください。`n別の場所に置くときは、観測儀のフォルダーを指定してください。使い方: $Usage"
    }
    foreach ($g in ($targets | Group-Object { $_.Kind })) {
        if ($g.Count -gt 1) {
            Fail "同じ版 ($($script:KindNames[$g.Name])) の観測儀が、複数見つかりました。どれか決められません:`n$((($g.Group | ForEach-Object { '  ' + $_.Folder }) -join "`n"))`n使うフォルダーを指定してください。使い方: $Usage"
        }
    }
} else {
    $targets = @(Resolve-ObserverFolder $Folder $Kind $Usage)
}

foreach ($target in $targets) { Install-Target $target }

# ---- 4. ペアリングキー ----
if (Test-HookKeySet $SettingsFile) {
    Ok 'ペアリングキーは設定済みです。'
} else {
    Warn 'ペアリングキーが未設定です。74-hook の set-key.bat を開いて、航海日誌改の「MessageFlow 設定」に表示されたキーを入力してください (キーが無いと、フックは航海日誌改へ送りません)。'
}
exit 0
