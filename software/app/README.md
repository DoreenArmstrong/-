# app —— 手机 App（源码在 ../android/）

> App 源码不在本目录，在 [`../android/`](../android/)（完整 Gradle 工程）。
> 本文件按车端文档的清单逐条回答。

## 清单逐条回答

- **用什么开发**：Java + Android 原生 View。没用 Kotlin/Compose/AndroidX/任何第三方库 —— 零依赖，编译没有版本冲突。
- **怎么编译**：Gradle 8.9 + AGP 8.7.3 + JDK 17；Android SDK platform-35 / build-tools 34。命令行 `gradle assembleDebug`，或 Android Studio 直接打开 `../android/`。
- **怎么安装**：`adb install -r ../android/dist/CarControl-v0.6.apk`，或把 apk 微信发手机直接装。详见 `../android/如何安装和运行.md`。
- **配对与连接**：系统蓝牙里先配对 `CAR01`（密码 `1234`），再进 App → 连接 → 蓝牙（HC-05）。赛前配好，现场不再配对。
- **摇杆映射**：摇杆 -1..+1 经指数曲线（x^1.7）映射到 throttle/steer -100..+100；另有速度-转向联动（越快允许转向越小）和变化率限制（禁止一帧内满舵反打）；油门还有蠕行挡 ×0.3。
- **与车端协议对应**：完全按 `../docs/车端接口说明_v1.md` 实现，帧格式和 flags 位定义一致；另见 `../protocol.md` v1.3。
- **额外功能**：急停（ESTOP bit1，自锁）、圈速计时、延迟/丢包统计、**诊断面板**（自动检测蓝牙/权限/配对/连接/遥测故障，提示找谁修）。

## 目录（真实位置）

```
../android/
├── app/src/main/java/com/team/carcontrol/   7 个源文件
├── app/src/main/AndroidManifest.xml
├── dist/                                     打包好的 APK
├── 如何安装和运行.md
└── 网络配置.md                               （国内镜像/代理说明）
```
