# 一格 · 校园生活

原生 iOS App（SwiftUI，iOS 18+），把校园生活装进一格。

## 第一版范围

- **今天**：周格、生活小条（水电余额）、校园卡余额、日脊占位
- **生活**：电费/水费大卡（20 格电表刻度条、预计可用天数）、近 7 天用电柱状图、饮用水本月统计、校园卡余额
- **课表 / 请假**：占位页，接口未接入前不编造数据
- 数据源：完美校园（17wanxiao）——短信登录、token 静默重登、校园卡余额、智慧水电（电表/水表）、饮用水

## 设计

粉笔灰白底 `#F1F4F1` + 松墨绿 `#1D6B57`（只用于现在/下一步/主操作/选中态），
琥珀管电费与低余额，水蓝管水费，砖红管错误。签名元素：周格、日脊、电表刻度条。
深色模式：底 `#0E1412`、卡 `#18211E`、主色 `#5FC3A6`。

## 构建

工程由 XcodeGen 生成（`project.yml`），CI 在 GitHub Actions macos runner 上
构建未签名 IPA（仓库根目录 `.github/workflows/ios-build.yml`，`ios/` 有变更时触发，
working-directory 为 `ios/`，与 NativeBox 同一套做法）。

本地：在本目录 `xcodegen generate` 后打开 `Yige.xcodeproj`。

## 版本与更新

版本号只在 `project.yml` 顶层 `settings.base` 维护一处，
主 App 与 Widget Extension 共同继承、始终一致；
两个 target 的 `CFBundleShortVersionString` / `CFBundleVersion`
分别引用 `$(MARKETING_VERSION)` / `$(CURRENT_PROJECT_VERSION)`，不要写死数字。

每发一版的递增约定：

- `CURRENT_PROJECT_VERSION`（build）**必须 +1**，只增不减、永不复用；
  App 内置更新检查靠它比大小，build 没变用户就收不到更新提示。
- `MARKETING_VERSION` 按语义化版本递增：修 bug 升修订号（如 1.1.0 → 1.1.1），
  加功能升次版本号（如 1.1.0 → 1.2.0），大改版升主版本号。
- 当前版本：`MARKETING_VERSION 1.3.0` / `CURRENT_PROJECT_VERSION 5`。

更新源是公开仓库 `Yukioooooo0/GongShangTong` 的 `version.json`，
App 启动时静默检查（每天最多一次），账号页也可手动「检查更新」；
更新弹窗可「跳过本次更新」（下次启动再提醒）或「跳过此版本」
（该 build 不再静默提醒，出更高 build 再提醒；手动检查仍会弹窗）；
结构（iOS 只读 `ios` 字段，`build` 大于当前 build 即提示新版）：

```json
{"android":{},"ios":{"version":"1.1.0","build":2,"ipaUrl":"https://…","notes":"更新说明"}}
```

发版顺序：先递增版本号并推送、等 CI 绿、把新 IPA 放到 `ipaUrl` 指向的地址，
**最后**再更新 `version.json` 的 `ios` 字段，避免用户点到旧版或失效链接。
点「立即更新」只是打开下载链接，下载后需用签名工具安装，App 内不能直接升级。

## 安全

- 账号凭据（token/session/key）存 Keychain，不落明文文件
- 余额接口返回的 `idNo` 等 PII 不读取、不存储、不展示、不打日志
- `lastFareDate` 是后端刷新时间而非消费时间，App 不展示它
