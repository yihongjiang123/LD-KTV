# 构建 APK 并复制到 download 文件夹
# 用法：在项目根目录执行  powershell -File tools\build-apk.ps1
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

& (Join-Path $root 'gradlew.bat') assembleRelease
if ($LASTEXITCODE -ne 0) { throw "gradlew assembleRelease 失败，退出码 $LASTEXITCODE" }

$apk = Get-ChildItem (Join-Path $root 'app\build\outputs\apk\release') -Filter *.apk |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $apk) { throw '未找到构建产物 APK' }

# 从 app/build.gradle.kts 读取版本号，命名为 LD-KTV-<版本>.apk
$gradle = Get-Content (Join-Path $root 'app\build.gradle.kts') -Raw
$version = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
if (-not $version) { $version = [regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value }

$dest = Join-Path $root "download\LD-KTV-$version.apk"
Copy-Item $apk.FullName $dest -Force
Write-Host "完成：$dest ($([math]::Round($apk.Length/1MB,1)) MB)"
