# tools

开发辅助脚本（PowerShell 7 / Windows），均在**项目根目录**下执行。

| 脚本 | 功能 |
| --- | --- |
| `build-apk.ps1` | 调用 Gradle Wrapper 执行 `assembleRelease`，并把 APK 以 `LD-KTV-<版本>.apk` 命名复制到 `download` 文件夹 |
| `package-source.ps1` | 打包源码为 `download\LD-KTV-<版本>-源码.zip`，自动排除 `.git`、`app/build`、`.gradle`、`.idea`、`local.properties` |
| `clean.ps1` | 清理 `app/build`、`build`、`.gradle` 构建产物 |

```
powershell -File tools\build-apk.ps1
powershell -File tools\package-source.ps1
powershell -File tools\clean.ps1
```

版本号自动读取自 `app/build.gradle.kts` 的 `versionName`。构建环境要求见 [docs/构建指南.md](../docs/构建指南.md)。
