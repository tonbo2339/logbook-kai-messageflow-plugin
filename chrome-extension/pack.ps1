# 配布用の zip を作る: dist\logbook-messageflow-chrome-<バージョン>.zip
# 拡張機能の動作に要るファイルだけを入れる (テスト・node_modules・メモは入れない)。
# 使い方: powershell -ExecutionPolicy Bypass -File pack.ps1
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot

$manifest = Get-Content -LiteralPath 'manifest.json' -Raw -Encoding UTF8 | ConvertFrom-Json
$version = $manifest.version
$name = "logbook-messageflow-chrome-$version"

$files = @('manifest.json', 'background.js', 'lib.js', 'hook.js', 'relay.js', 'options.html', 'options.js', 'Chrome拡張の導入方法.md')

$staging = Join-Path 'dist' $name
if (Test-Path -LiteralPath $staging) { Remove-Item -LiteralPath $staging -Recurse -Force }
New-Item -ItemType Directory -Force -Path $staging | Out-Null
foreach ($f in $files) { Copy-Item -LiteralPath $f -Destination $staging }
# ライセンスは、リポジトリの直下のものを入れる
Copy-Item -LiteralPath (Join-Path '..' 'LICENSE') -Destination $staging
Copy-Item -LiteralPath 'icons' -Destination $staging -Recurse

$zip = Join-Path 'dist' "$name.zip"
if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }
# Compress-Archive (PowerShell 5.1) は、区切りが「\」になり、日本語のファイル名が化けるので使わない。
# zip の中は「logbook-messageflow-chrome-<バージョン>/manifest.json …」の形 (展開するとフォルダーが 1 つできる)
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$root = (Resolve-Path -LiteralPath $staging).Path
$archive = [System.IO.Compression.ZipFile]::Open((Join-Path (Get-Location) $zip), 'Create', [System.Text.Encoding]::UTF8)
try {
  Get-ChildItem -LiteralPath $root -Recurse -File | ForEach-Object {
    $entry = $name + '/' + $_.FullName.Substring($root.Length + 1).Replace([string][char]92, '/')
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $_.FullName, $entry) | Out-Null
  }
} finally {
  $archive.Dispose()
}
Write-Output "作成: $zip"
