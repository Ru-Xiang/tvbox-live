# TVBoxOS-Live

> 本分支基于独立开发的 1.0.1 版本，包含组播发现、线路质量评分和播放恢复功能。主线版本及发布记录见 [main](https://github.com/Ru-Xiang/tvbox-live/tree/main)。本分支不能直接覆盖主线。

基于 TVBoxOS 的 Android 直播播放器，支持遥控器操作、频道管理、线路测速与自动故障恢复。

## 播放与恢复

- 支持 HTTP 直播、原生 UDP/RTP 组播和 udpxy 转发。组播是否可用取决于接入网络和路由器配置。
- 根据测速与实际播放表现选择线路。首次起播超时可独立设置，自动换源与重连共用 30 秒恢复预算。
- 频道源更新时重新检查候选线路。断网后保留待播放的频道和手动选择，恢复联网后重新校验。
- 地区与运营商匹配可参考 [区域源库示例](examples/regional-index.example.json)。示例中的 example.org 是占位域名，使用时请替换成有权访问的频道列表。

## 构建与测试

使用 JDK 11 和 Android SDK Platform 33。将 ANDROID_HOME 指向本机 SDK，或参考 [本地配置示例](local.properties.example) 设置 SDK 路径。项目使用 Gradle Wrapper。

| 操作 | Windows PowerShell | macOS / Linux |
| --- | --- | --- |
| 运行单元测试 | `.\gradlew.bat :app:testReleaseUnitTest` | `./gradlew :app:testReleaseUnitTest` |
| 构建调试版 | `.\gradlew.bat :app:assembleDebug` | `./gradlew :app:assembleDebug` |
| 构建发布版 | `.\gradlew.bat :app:assembleRelease` | `./gradlew :app:assembleRelease` |

APK 输出到 [构建目录](app/build/outputs/apk/)。发布签名由环境变量 TVBOX_KEYSTORE、TVBOX_KEYSTORE_PASSWORD、TVBOX_KEY_ALIAS 和 TVBOX_KEY_PASSWORD 提供。仓库不包含签名密钥或密码。未提供密钥文件时，Release 构建产物需要另行签名。
