# 工商通（GongShangTong）

河南新乡工商职业学院校园 App，iOS / 安卓双端原生实现。把完美校园（校园卡余额、水电、饮用水、热水）与学校请假平台装进一个 App：首页 / 课表 / 请假 / 生活。设计语言为「一格 · 校园生活」（粉笔灰白底 + 松墨绿，主题色可切换，白天/黑夜跟随系统）。

本仓库由原 iOS、安卓、更新源三个仓库合并而成，代码与更新源都在这里维护。

## 仓库结构

```
GongShangTong/
├── ios/            # iOS 版（SwiftUI，iOS 18+，工程由 XcodeGen 生成，见 ios/README.md）
├── android/        # 安卓版（Kotlin / Jetpack Compose，见 android/README.md）
├── version.json    # 内置更新检查的更新源（两端 App 启动/手动检查时拉取）
└── .github/workflows/
    ├── ios-build.yml      # iOS CI（ios/ 有变更时构建未签名 IPA）
    └── android-build.yml  # 安卓 CI（android/ 有变更时构建 debug APK）
```

## 下载

安装包在 [Releases](https://github.com/Yukioooooo0/GongShangTong/releases) 里：

- 安卓：`app-debug.apk`（debug 签名，覆盖安装要求新旧签名一致）
- iOS：`Yige-unsigned.ipa`（未签名，下载后需用签名工具安装，App 内不能直接升级）

## 内置更新检查

两端 App 启动时静默检查（每天最多一次）、账号页可手动「检查更新」，拉取本仓库根目录的
`version.json`（`https://raw.githubusercontent.com/Yukioooooo0/GongShangTong/main/version.json`）对比版本：
安卓比 `android.versionCode`，iOS 比 `ios.build`（即 CURRENT_PROJECT_VERSION）。
有新版弹窗显示 `notes`，可选「立即更新」/「跳过本次更新」/「跳过此版本」。

`version.json` 结构：

```json
{
  "android": { "versionCode": 2, "versionName": "1.1.0", "apkUrl": "https://github.com/Yukioooooo0/GongShangTong/releases/download/v1.1.0/app-debug.apk", "notes": "更新说明" },
  "ios": { "version": "1.1.0", "build": 2, "ipaUrl": "https://github.com/Yukioooooo0/GongShangTong/releases/download/v1.1.0/Yige-unsigned.ipa", "notes": "更新说明" }
}
```

## 每版发布流程

1. 两端改代码时递增版本号：安卓 `android/app/build.gradle.kts` 里 `versionCode` +1、`versionName` 按语义版本递增；iOS `ios/project.yml` 里 `CURRENT_PROJECT_VERSION` +1、`MARKETING_VERSION` 同步。整数版本号只增不减、永不复用，更新检查靠它比大小。
2. push 到 `main`，等两端 CI 都绿（只改一端时只有对应 CI 触发），下载新 APK / IPA artifact。
3. 在本仓库建 Release（tag 用 `v<versionName>`，如 `v1.1.0`），上传两个安装包：
   `gh release create v1.1.0 app-debug.apk Yige-unsigned.ipa --title "工商通 v1.1.0" --notes "..."`
4. **最后**更新根目录 `version.json`（版本号、下载链接、notes）并 push 到 `main`。App 拉的是 main 分支的 raw 文件，push 后即生效（raw 有几分钟缓存）。先更新 version.json 会让用户点到旧版或失效链接。
5. 只发一端时，另一端字段保持不变。

## 构建

- iOS：`cd ios && xcodegen generate` 后打开 `Yige.xcodeproj`；CI 在 macos runner 上构建未签名 IPA，artifact 名 `Yige-unsigned-ipa`。
- 安卓：`cd android && gradle assembleDebug`（需 Android SDK）；CI 构建 debug APK，artifact 名 `Yige-debug-apk`。

## 安全

- 仓库内无任何硬编码凭据/密钥；账号凭据只存设备本地（iOS Keychain / 安卓加密存储），不落明文文件。
- 余额接口返回的 PII 不读取、不存储、不展示、不打日志。
