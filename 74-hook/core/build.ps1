<#
フックと起動役をビルドする (.NET Framework 付属の csc.exe、C# 5。SDK は不要)。
EoForward.dll は、iwakawa 版 (.NET Framework) と EN 版 (.NET 10) の、両方で使える。
できたものごとに、[成功] [失敗] を知らせる。1 つでも失敗したら、終了コード 1。
#>
param([string]$Out = '')
$ErrorActionPreference = 'Stop'
if (-not $Out) { $Out = $PSScriptRoot }  # param の既定値の中では、$PSScriptRoot が空になる (PowerShell 5.1)
$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path -LiteralPath $csc)) {
    Write-Host "[失敗] csc.exe が見つかりません: $csc" -ForegroundColor Red
    exit 1
}
$src = $PSScriptRoot
$jobs = @(
    @{ File = 'EoProbe.dll';   Args = @('-target:library', '-out:EoProbe.dll', 'EoProbe.cs') },
    @{ File = 'EoForward.dll'; Args = @('-target:library', '-out:EoForward.dll', '-r:System.Core.dll', '-r:Microsoft.CSharp.dll', 'EoForward.cs') },
    @{ File = 'EoLauncher.exe'; Args = @('-target:winexe', '-out:EoLauncher.exe', '-r:System.Windows.Forms.dll', 'EoLauncher.cs') }
)
$failed = 0
Push-Location $Out
try {
    foreach ($job in $jobs) {
        # $args は PowerShell が自分で使う変数なので、別の名前にする
        $cscArgs = @('-nologo', '-codepage:65001') + $job.Args | ForEach-Object { if ($_ -like '*.cs') { Join-Path $src $_ } else { $_ } }
        $before = if (Test-Path -LiteralPath $job.File) { (Get-Item -LiteralPath $job.File).LastWriteTime } else { $null }
        $output = & $csc @cscArgs 2>&1 | Out-String
        $built = (Test-Path -LiteralPath $job.File) -and ($null -eq $before -or (Get-Item -LiteralPath $job.File).LastWriteTime -gt $before)
        if ($LASTEXITCODE -eq 0 -and $built) {
            Write-Host "[成功] $($job.File) を作りました" -ForegroundColor Green
        } else {
            $failed++
            Write-Host "[失敗] $($job.File) を作れませんでした" -ForegroundColor Red
            if ($output -match 'CS0016') {
                Write-Host '       書き込めません。観測儀 (フックつき) が動いているあいだは、上書きできないことがあります。観測儀を閉じてから、もう一度。' -ForegroundColor Red
            }
            if ($output.Trim()) { Write-Host $output.Trim() -ForegroundColor DarkRed }
        }
    }
} finally {
    Pop-Location
}
if ($failed -gt 0) {
    Write-Host "[失敗] $failed 個、作れませんでした。" -ForegroundColor Red
    exit 1
}
Write-Host '[成功] すべて作りました。' -ForegroundColor Green
exit 0
