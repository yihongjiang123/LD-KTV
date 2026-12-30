# 打包源码压缩包到 download 文件夹（排除 .git、构建产物、本地配置）
# 用法：在项目根目录执行  powershell -File tools\package-source.ps1
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$gradle = Get-Content (Join-Path $root 'app\build.gradle.kts') -Raw
$version = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
if (-not $version) { throw '未能从 app/build.gradle.kts 读取 versionName' }

$dest = Join-Path $root "download\LD-KTV-$version-源码.zip"
if (Test-Path $dest) { Remove-Item $dest -Force }

$excluded = @('.git', '.gradle', 'app\build', '.idea', 'local.properties')
$files = Get-ChildItem $root -Recurse -File |
    Where-Object {
        $rel = $_.FullName.Substring($root.Length + 1)
        -not ($excluded | Where-Object { $rel -eq $_ -or $rel -like "$_\*" -or $rel -like "$_\*" })
    }

Compress-Archive -Path $files.FullName -DestinationPath $dest -Force
Write-Host "完成：$dest ($([math]::Round((Get-Item $dest).Length/1MB,1)) MB，含 $($files.Count) 个文件)"
