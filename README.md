# Nikon Connect Android

面向尼康相机的 Android 16+ 照片传输和遥控应用。手机连接相机的 Wi‑Fi 后，应用通过 PTP/IP 浏览存储卡、预览照片和批量导入 JPEG / RAW。

## 使用方法

1. 在相机上开启与智能设备连接的 Wi‑Fi。
2. 在 App 中点击连接，选择以 `NIKON` 开头的相机热点。按手机提示授予附近设备权限。
3. 在全部、JPEG、RAW 三页之间切换。双击照片进入全屏，双指捏合缩放。选中照片后点击保存。
4. 相机支持时，可打开遥控，使用实时取景、长按对焦、单张拍摄和相机允许的曝光设置。双击取景画面可进入横屏。

JPEG 等媒体保存到 `DCIM/Nikon Connect`，RAW 保存到 `Download/Nikon Connect`。下载实况通知需要允许通知，状态栏显示形式由系统决定。

## 构建

在 Android Studio 中打开仓库根目录。使用 JDK 17 和 Android SDK 36，Gradle Wrapper 固定为 8.13。

```sh
./gradlew :ptp-core:test :app:testDebugUnitTest :app:lintRelease :app:assembleDebug
```

Windows PowerShell 使用 `.\gradlew.bat`。调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。自行构建的 APK 使用本机调试签名，覆盖安装要求两份 APK 使用相同签名。

## 目录

- `app/` 包含 Compose 界面、Wi‑Fi 连接、相机会话、遥控、MediaStore 保存和通知。
- `ptp-core/` 包含纯 Kotlin PTP/IP 编解码、数据模型和协议测试。
- `gradle/wrapper/` 包含固定版本的 Gradle Wrapper。

## 兼容性

遥控选项取决于相机所报告的能力、固件和机身档位。此前有 Z fc 对焦、拍摄、固定 ISO 和 EV 的实机反馈。荣耀与 OPPO 的 Wi‑Fi 选择器和实况通知表现可能不同。0.2.6 在部分 Z f 环境可能出现图库读取错误。

应用使用本地相机网络进行传输。记录问题时请注明设备、系统及相机固件，并去除照片文件名、SSID 等私人信息。

版本记录见 [CHANGELOG.md](CHANGELOG.md)。项目代码采用 [MIT 许可证](LICENSE)，第三方依赖、原始项目和商标声明见 [NOTICE](NOTICE)。
