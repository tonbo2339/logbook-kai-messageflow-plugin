<#
eo-setup.ps1 の確認 (観測儀は起動しない。ビルドもしない (-SkipBuild)。一時フォルダーに、にせの観測儀のフォルダーを作って、確かめる)。
  powershell -File test\test-setup.ps1
#>
$ErrorActionPreference = 'Stop'
$script = Join-Path (Split-Path $PSScriptRoot -Parent) 'eo-setup.ps1'
$root = Join-Path ([IO.Path]::GetTempPath()) ('eo-setup-test-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
New-Item -ItemType Directory -Path $root | Out-Null
$failed = 0

function Check([bool]$ok, [string]$name) {
    if ($ok) { Write-Host "  ok   $name" } else { Write-Host "  FAIL $name" -ForegroundColor Red; $script:failed++ }
}
function Make-Folder([string]$name, [string[]]$files) {
    $dir = Join-Path $root $name
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
    foreach ($f in $files) { Set-Content -LiteralPath (Join-Path $dir $f) -Value 'x' }
    return $dir
}
function Run([string[]]$arguments) {
    $text = & powershell -NoProfile -ExecutionPolicy Bypass -File $script @arguments 2>&1 | Out-String
    return @{ Code = $LASTEXITCODE; Text = $text }
}

try {
    $iwakawa = Make-Folder 'iwakawa' @('ElectronicObserver.exe', 'ElectronicObserver.exe.config')
    $iwakawa2 = Make-Folder 'iwakawa2' @('ElectronicObserver.exe', 'ElectronicObserver.exe.config')
    $en = Make-Folder 'en' @('ElectronicObserver.exe', 'ElectronicObserver.runtimeconfig.json')
    $bare = Make-Folder 'bare' @('ElectronicObserver.exe')
    $empty = Make-Folder 'empty' @()
    $parent = Make-Folder 'parent' @()
    Make-Folder 'parent\ElectronicObserver' @('ElectronicObserver.exe', 'ElectronicObserver.exe.config') | Out-Null
    $hooks = Make-Folder 'hooks' @('EoForward.dll', 'EoLauncher.exe')
    $noHooks = Make-Folder 'nohooks' @()
    $noSearch = Make-Folder 'nosearch' @()
    $links = Make-Folder 'links' @()
    $shell = New-Object -ComObject WScript.Shell

    Write-Host '正しくない場所では、失敗して、理由を言う (ショートカットは作らない)'
    $r = Run @('-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links, '-SearchDir', $noSearch)
    Check ($r.Code -eq 1 -and $r.Text -match '同じ階層に置いてください') 'フォルダーの指定がなく、同じ階層にも観測儀が無い'
    $r = Run @('-Folder', (Join-Path $root 'nothing'), '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links)
    Check ($r.Code -eq 1 -and $r.Text -match 'フォルダーが見つかりません') '存在しないフォルダー'
    $r = Run @('-Folder', $empty, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links)
    Check ($r.Code -eq 1 -and $r.Text -match 'ElectronicObserver.exe がありません') '観測儀のフォルダーではない'
    $r = Run @('-Folder', $parent, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links)
    Check ($r.Code -eq 1 -and $r.Text -match '1 つ下') '1 つ上のフォルダー (下を案内する)'
    $r = Run @('-Folder', $bare, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links)
    Check ($r.Code -eq 1 -and $r.Text -match 'どちらの版か分かりません') 'どちらの版か分からないフォルダー'
    $r = Run @('-Folder', $iwakawa, '-Kind', 'en', '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links)
    Check ($r.Code -eq 1 -and $r.Text -match '岩川版') '版を指定して、食い違うフォルダー'
    $r = Run @('-Folder', $iwakawa, '-SkipBuild', '-HookDir', $noHooks, '-ShortcutDir', $links)
    Check ($r.Code -eq 1 -and $r.Text -match 'フックがありません') 'フックが無く、ビルドもしない (-SkipBuild)'
    Check ((Get-ChildItem -LiteralPath $links).Count -eq 0) '失敗したときは、ショートカットを作っていない'

    Write-Host 'ショートカットの作成'
    $r = Run @('-Folder', $iwakawa, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links)
    $lnk = Join-Path $links 'ElectronicObserver (岩川・航海日誌改連携).lnk'
    Check ($r.Code -eq 0 -and $r.Text -match 'ショートカットを作りました' -and $r.Text -match 'セットアップが終わりました' -and (Test-Path -LiteralPath $lnk)) 'iwakawa 版: 版を見分けて、作って、「作りました」と言う'
    $made = $shell.CreateShortcut($lnk)
    Check ($made.TargetPath -eq (Join-Path $hooks 'EoLauncher.exe') -and $made.Arguments -eq "`"$iwakawa`"") 'iwakawa 版: リンク先と引数'
    Check ($made.IconLocation -like "$iwakawa\ElectronicObserver.exe*") 'iwakawa 版: アイコンは、観測儀の exe のもの'
    Check ($made.WorkingDirectory -eq $iwakawa) 'iwakawa 版: 作業フォルダーは、観測儀のフォルダー'
    $stamp = (Get-Item -LiteralPath $lnk).LastWriteTimeUtc
    Start-Sleep -Milliseconds 1100
    $r = Run @('-Folder', $iwakawa, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links)
    Check ($r.Code -eq 0 -and $r.Text -match 'すでにあります' -and (Get-Item -LiteralPath $lnk).LastWriteTimeUtc -eq $stamp) '2 回目: 「すでにあります」と言い、作り直さない'
    $r = Run @('-Folder', $iwakawa2, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links)
    Check ($r.Code -eq 0 -and $r.Text -match '別のフォルダー') '別のフォルダーを指しているショートカットがあれば、注意する (上書きしない)'
    $r = Run @('-Folder', $en, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links)
    $lnkEn = Join-Path $links 'ElectronicObserver (EN・航海日誌改連携).lnk'
    Check ($r.Code -eq 0 -and (Test-Path -LiteralPath $lnkEn)) 'EN 版: 版を見分けて、作る'
    $madeEn = $shell.CreateShortcut($lnkEn)
    Check ($madeEn.TargetPath -like '*powershell.exe' -and $madeEn.Arguments -match '-Kind en' -and $madeEn.Arguments -match '-GuiErrors' -and $madeEn.Arguments -match 'eo-launch.ps1') 'EN 版: eo-launch.ps1 経由 (環境変数を付けるため)。失敗は、メッセージ ボックスで知らせる'
    $r = Run @('-Folder', $iwakawa, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', (Join-Path $root 'no-such-dir'))
    Check ($r.Code -eq 1 -and $r.Text -match 'ショートカットを作れませんでした') '作れなかったときは、「作れませんでした」と言って、失敗にする'

    Write-Host 'フォルダーを指定しないとき: 同じ階層から、観測儀を探す'
    $s1 = Make-Folder 'search1' @()
    Make-Folder 'search1\MyObserver' @('ElectronicObserver.exe', 'ElectronicObserver.exe.config') | Out-Null
    Make-Folder 'search1\other' @('readme.txt') | Out-Null
    $l1 = Make-Folder 'links1' @()
    $r = Run @('-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $l1, '-SearchDir', $s1)
    $m1 = $shell.CreateShortcut((Join-Path $l1 'ElectronicObserver (岩川・航海日誌改連携).lnk'))
    Check ($r.Code -eq 0 -and $m1.Arguments -eq "`"$(Join-Path $s1 'MyObserver')`"") '1 つ見つかる (フォルダーの名前は何でもよい): 見つけて、ショートカットを作る'
    $s2 = Make-Folder 'search2' @()
    Make-Folder 'search2\a' @('ElectronicObserver.exe', 'ElectronicObserver.exe.config') | Out-Null
    Make-Folder 'search2\b' @('ElectronicObserver.exe', 'ElectronicObserver.runtimeconfig.json') | Out-Null
    $l2 = Make-Folder 'links2' @()
    $r = Run @('-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $l2, '-SearchDir', $s2)
    Check ($r.Code -eq 0 -and (Test-Path -LiteralPath (Join-Path $l2 'ElectronicObserver (岩川・航海日誌改連携).lnk')) -and (Test-Path -LiteralPath (Join-Path $l2 'ElectronicObserver (EN・航海日誌改連携).lnk'))) 'iwakawa 版と EN 版の両方が見つかる: 両方のショートカットを作る'
    $s3 = Make-Folder 'search3' @()
    Make-Folder 'search3\a' @('ElectronicObserver.exe', 'ElectronicObserver.exe.config') | Out-Null
    Make-Folder 'search3\b' @('ElectronicObserver.exe', 'ElectronicObserver.exe.config') | Out-Null
    $l3 = Make-Folder 'links3' @()
    $r = Run @('-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $l3, '-SearchDir', $s3)
    Check ($r.Code -eq 1 -and $r.Text -match '複数見つかりました' -and (Get-ChildItem -LiteralPath $l3).Count -eq 0) '同じ版が 2 つ見つかる: 決められないので、断る (ショートカットは作らない)'
    $s4 = Make-Folder 'search4' @()
    Make-Folder 'search4\a' @('ElectronicObserver.exe') | Out-Null
    $r = Run @('-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', (Make-Folder 'links4' @()), '-SearchDir', $s4)
    Check ($r.Code -eq 1 -and $r.Text -match '分からない') '版が分からないフォルダーだけ: 飛ばして、見つからないと言う'
} finally {
    Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Host ($(if ($failed -eq 0) { 'ALL OK' } else { "$failed FAILED" }))
exit ([int]($failed -ne 0))
