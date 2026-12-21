# 工商通（安卓版）

河南新乡工商职业学院校园 App 安卓版：首页 / 课表 / 请假 / 生活，完美校园（校园卡、水电、饮用水、热水、蓝牙洗浴）+ 学校请假平台。设计语言与 iOS 版「一格 · 校园生活」一致（主题色可切换，白天/黑夜跟随系统）。

蓝牙洗浴（蓝牙水控）在生活页热水卡之后单独一张卡：已绑定终端点按连接、输 6 位终端码绑定新终端，BLE 直连终端（FF12/FF01/FF02），云端只做帧编解码与下单记账；单次限额存在手机本地。需要蓝牙权限（Android 12+ 为扫描/连接权限且不推导位置，旧版还需定位权限与定位开关）。

## 版本号约定（每版必做）

- 每发一版，`app/build.gradle.kts` 里 **versionCode +1**（整数、只增不减，更新检查靠它判断新旧），**versionName 递增**（如 `1.1.0` → `1.2.0`，小修 `1.1.1`）。
- 发版后同步更新本仓库根目录 `version.json` 的安卓节点，并把新 APK 传到本仓库的 Release，`apkUrl` 指向它：

```json
{
  "android": {
    "versionCode": 2,
    "versionName": "1.1.0",
    "apkUrl": "https://github.com/Yukioooooo0/GongShangTong/releases/download/v1.1.0/app-debug.apk",
    "notes": "本版更新说明，会原样显示在 App 的更新弹窗里。"
  },
  "ios": { "...": "iOS 节点与安卓互不影响" }
}
```

- `version.json` 里的 `versionCode` 必须与 APK 内的 `versionCode` 一致；大于用户已装版本时 App 才提示更新。
- 注意：覆盖安装要求新旧 APK 签名一致（目前是 debug 签名，同一台构建机/CI 产出的包才能互相覆盖）。

## 内置更新检查

- 更新源：`GET https://raw.githubusercontent.com/Yukioooooo0/GongShangTong/main/version.json`，对比 `android.versionCode`。
- 启动时静默检查，每天最多一次（SharedPreferences 记上次检查时间），失败完全静默；账号页「关于 → 检查更新」可手动检查（显示当前版本），失败/已是最新有中文提示。
- 有新版居中弹窗（新版本号 + `notes` 更新说明），三个选项：「立即更新」在 App 内下载 APK（显示进度、可取消），下完调系统安装器（FileProvider + `ACTION_VIEW`），未授予安装未知应用权限时引导去系统设置开启、回来自动接着下载，下载失败中文提示可重试；「跳过本次更新」关弹窗并清检查节流，下次启动再提醒；「跳过此版本」把该 versionCode 存 SharedPreferences，启动静默检查不再提醒这个版本（出更高版本再提醒），账号页手动检查时仍正常弹窗。
- 实现：`data/UpdateChecker.kt`（检查/下载/安装 Intent）+ `ui/UpdateDialog.kt`（状态机与弹窗）。

## 构建

推 `main` 后 GitHub Actions（仓库根目录 `.github/workflows/android-build.yml`，`android/` 有变更时触发，working-directory 为 `android/`）自动构建 debug APK，产物 artifact 名 `Yige-debug-apk`。本地有 Android SDK 时在本目录也可 `gradle assembleDebug`。
