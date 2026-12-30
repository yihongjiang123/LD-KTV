# 清理构建产物与本地 Gradle 缓存目录
# 用法：在项目根目录执行  powershell -File tools\clean.ps1
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$targets = @(
    (Join-Path $root 'app\build'),
    (Join-Path $root 'build'),
    (Join-Path $root '.gradle')
)
foreach ($t in $targets) {
    if (Test-Path $t) {
        Remove-Item $t -Recurse -Force
        Write-Host "已清理：$t"
    }
}
Write-Host '清理完成。'
