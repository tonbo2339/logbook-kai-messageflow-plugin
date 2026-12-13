<#
eo-key.ps1 (set-key.bat) と、eo-setup.ps1 のペアリングキーの知らせの確認 (観測儀は起動しない。一時フォルダーの settings.ini で確認する)。
  powershell -File test\test-key.ps1
#>
$ErrorActionPreference = 'Stop'
$core = Split-Path $PSScriptRoot -Parent
$keyScript = Join-Path $core 'eo-key.ps1'
$setupScript = Join-Path $core 'eo-setup.ps1'
$root = Join-Path ([IO.Path]::GetTempPath()) ('eo-key-test-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
New-Item -ItemType Directory -Path $root | Out-Null
$failed = 0
# プラグイン (Java)・拡張機能 (lib.js)・フック (C#) のテストと同じキー
$TestKey = 'AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8'

function Check([bool]$ok, [string]$name) {
    if ($ok) { Write-Host "  ok   $name" } else { Write-Host "  FAIL $name" -ForegroundColor Red; $script:failed++ }
}
function Run([string]$script, [string[]]$arguments) {
    $text = & powershell -NoProfile -ExecutionPolicy Bypass -File $script @arguments 2>&1 | Out-String
    return @{ Code = $LASTEXITCODE; Text = $text }
}

$savedEnv = $env:EO_MESSAGEFLOW_KEY
$env:EO_MESSAGEFLOW_KEY = $null
try {
    Write-Host 'eo-key.ps1 (set-key.bat)'
    $ini = Join-Path $root 'settings.ini'
    Set-Content -LiteralPath $ini -Value @('; comment', 'port=8891', 'images=0') -Encoding UTF8
    $r = Run $keyScript @('-Key', $TestKey, '-File', $ini)
    $lines = @(Get-Content -LiteralPath $ini -Encoding UTF8)
    Check ($r.Code -eq 0 -and $r.Text -match '保存しました') '正しいキー: 保存して、成功と言う'
    Check (($lines -contains "key=$TestKey") -and ($lines -contains 'port=8891') -and ($lines -contains 'images=0') -and ($lines -contains '; comment')) 'key= の行を書き、ほかの行は残す'
    Check ($r.Text -notmatch [regex]::Escape($TestKey)) 'キーの値そのものは、画面に出さない'
    $r = Run $keyScript @('-Key', "  $($TestKey.Substring(0, 20))`r`n$($TestKey.Substring(20))  ", '-File', $ini)
    Check ($r.Code -eq 0 -and $r.Text -match '現在のペアリングキー: 設定済み' -and @(Get-Content -LiteralPath $ini -Encoding UTF8 | Where-Object { $_ -match '^key=' }).Count -eq 1) '貼り付けの空白・改行は取り除く。key= の行は 1 つだけ'

    $before = [IO.File]::ReadAllText($ini)
    foreach ($bad in @('short', ($TestKey + 'A'), ($TestKey + '='), $TestKey.Replace('A', '+'))) {
        $r = Run $keyScript @('-Key', $bad, '-File', $ini)
        Check ($r.Code -eq 1 -and $r.Text -match 'キーの形式が正しくありません') "形の違うキーは断る: $($bad.Length) 文字"
    }
    Check ([IO.File]::ReadAllText($ini) -eq $before) '断ったときは、settings.ini を変えない'

    $fresh = Join-Path $root 'fresh.ini'
    $r = Run $keyScript @('-Key', $TestKey, '-File', $fresh)
    Check ($r.Code -eq 0 -and $r.Text -match '現在のペアリングキー: 未設定' -and (Get-Content -LiteralPath $fresh -Encoding UTF8) -contains "key=$TestKey") 'settings.ini が無ければ、作る'

    Write-Host 'eo-setup.ps1 (ペアリングキーの知らせ)'
    $eo = Join-Path $root 'eo'
    New-Item -ItemType Directory -Path $eo | Out-Null
    foreach ($f in @('ElectronicObserver.exe', 'ElectronicObserver.exe.config')) { Set-Content -LiteralPath (Join-Path $eo $f) -Value 'x' }
    $hooks = Join-Path $root 'hooks'
    New-Item -ItemType Directory -Path $hooks | Out-Null
    foreach ($f in @('EoForward.dll', 'EoLauncher.exe')) { Set-Content -LiteralPath (Join-Path $hooks $f) -Value 'x' }
    $links = Join-Path $root 'links'
    New-Item -ItemType Directory -Path $links | Out-Null
    $noKey = Join-Path $root 'nokey.ini'
    Set-Content -LiteralPath $noKey -Value 'port=8890' -Encoding UTF8
    $r = Run $setupScript @('-Folder', $eo, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links, '-SettingsFile', $noKey)
    Check ($r.Code -eq 0 -and $r.Text -match 'ペアリングキーが未設定です' -and $r.Text -match 'set-key.bat') 'キーが未設定なら、set-key.bat を案内する (セットアップは成功のまま)'
    $r = Run $setupScript @('-Folder', $eo, '-SkipBuild', '-HookDir', $hooks, '-ShortcutDir', $links, '-SettingsFile', $ini)
    Check ($r.Code -eq 0 -and $r.Text -match 'ペアリングキーは設定済みです') 'キーがあれば、設定済みと言う'
} finally {
    $env:EO_MESSAGEFLOW_KEY = $savedEnv
    Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Host ($(if ($failed -eq 0) { 'ALL OK' } else { "$failed FAILED" }))
exit ([int]($failed -ne 0))
