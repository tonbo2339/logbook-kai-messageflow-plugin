<#
eo-launch.ps1 の確認 (観測儀は起動しない。一時フォルダーに、にせの観測儀のフォルダーを作って、確かめる)。
  powershell -File test\test-launch.ps1
#>
$ErrorActionPreference = 'Stop'
$script = Join-Path (Split-Path $PSScriptRoot -Parent) 'eo-launch.ps1'
$root = Join-Path ([IO.Path]::GetTempPath()) ('eo-launch-test-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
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
    $en = Make-Folder 'en' @('ElectronicObserver.exe', 'ElectronicObserver.runtimeconfig.json')
    $bare = Make-Folder 'bare' @('ElectronicObserver.exe')
    $empty = Make-Folder 'empty' @()
    $parent = Make-Folder 'parent' @()
    Make-Folder 'parent\ElectronicObserver' @('ElectronicObserver.exe', 'ElectronicObserver.exe.config') | Out-Null
    $hooks = Make-Folder 'hooks' @('EoForward.dll', 'EoLauncher.exe')
    $noHooks = Make-Folder 'nohooks' @()

    Write-Host '正しくない場所では、失敗して、理由を言う'
    $r = Run @('-Kind', 'iwakawa', '-CheckOnly', '-HookDir', $hooks)
    Check ($r.Code -eq 1 -and $r.Text -match '失敗' -and $r.Text -match '指定してください') 'フォルダーが空'
    $r = Run @('-Kind', 'iwakawa', '-Folder', (Join-Path $root 'nothing'), '-CheckOnly', '-HookDir', $hooks)
    Check ($r.Code -eq 1 -and $r.Text -match 'フォルダーが見つかりません') '存在しないフォルダー'
    $r = Run @('-Kind', 'iwakawa', '-Folder', $empty, '-CheckOnly', '-HookDir', $hooks)
    Check ($r.Code -eq 1 -and $r.Text -match 'ElectronicObserver.exe がありません') '観測儀のフォルダーではない (exe が無い)'
    $r = Run @('-Kind', 'iwakawa', '-Folder', $parent, '-CheckOnly', '-HookDir', $hooks)
    Check ($r.Code -eq 1 -and $r.Text -match '1 つ下') '1 つ上のフォルダーを指定した (下を案内する)'
    $r = Run @('-Kind', 'iwakawa', '-Folder', $en, '-CheckOnly', '-HookDir', $hooks)
    Check ($r.Code -eq 1 -and $r.Text -match 'EN 版') 'iwakawa 版として、EN 版のフォルダーを指定した'
    $r = Run @('-Kind', 'en', '-Folder', $iwakawa, '-CheckOnly', '-HookDir', $hooks)
    Check ($r.Code -eq 1 -and $r.Text -match '岩川版') 'EN 版として、iwakawa 版のフォルダーを指定した'
    $r = Run @('-Kind', 'en', '-Folder', $bare, '-CheckOnly', '-HookDir', $hooks)
    Check ($r.Code -eq 1 -and $r.Text -match 'EN 版のフォルダーではない') 'EN 版として、どちらの版か分からないフォルダーを指定した'
    $r = Run @('-Kind', 'iwakawa', '-Folder', $iwakawa, '-CheckOnly', '-HookDir', $noHooks)
    Check ($r.Code -eq 1 -and $r.Text -match 'setup.bat') 'フックを作っていない (setup.bat / build.bat を案内する)'

    Write-Host '正しい場所では、成功する (確認だけ。起動しない)'
    $r = Run @('-Kind', 'iwakawa', '-Folder', $iwakawa, '-CheckOnly', '-HookDir', $hooks)
    Check ($r.Code -eq 0 -and $r.Text -match '成功' -and $r.Text -notmatch '失敗') 'iwakawa 版'
    $r = Run @('-Kind', 'en', '-Folder', $en, '-CheckOnly', '-HookDir', $hooks)
    Check ($r.Code -eq 0 -and $r.Text -notmatch '失敗') 'EN 版'
    Check ((Get-ChildItem -LiteralPath (Split-Path $script -Parent) -Filter '*.lnk' | Where-Object { $_.LastWriteTime -gt (Get-Date).AddMinutes(-2) }).Count -eq 0) '起動のスクリプトは、ショートカットを作らない (セットアップで作る)'
    # -HookDir を省いたとき、スクリプトのあるフォルダーを使う (param の既定値の $PSScriptRoot は空になる、という不具合の回帰)
    $realHooks = Split-Path $script -Parent
    $r = Run @('-Kind', 'iwakawa', '-Folder', $iwakawa, '-CheckOnly')
    if ((Test-Path -LiteralPath (Join-Path $realHooks 'EoLauncher.exe')) -and (Test-Path -LiteralPath (Join-Path $realHooks 'EoForward.dll'))) {
        Check ($r.Code -eq 0 -and $r.Text -notmatch '失敗') '-HookDir を省くと、スクリプトのあるフォルダーのフックを使う (iwakawa 版)'
    } else {
        Check ($r.Code -eq 1 -and $r.Text -match 'build.bat') '-HookDir を省いて、フックが未ビルドなら、build.bat を案内する'
    }
} finally {
    Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Host ($(if ($failed -eq 0) { 'ALL OK' } else { "$failed FAILED" }))
exit ([int]($failed -ne 0))
