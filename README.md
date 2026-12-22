# HyperIconRefresh

简体中文 | [English](README_EN.md)

修复 HyperOS 4 在切换桌面壁纸或系统主题后，桌面主题图标（Themed Icon）不刷新的问题。采用与系统深色模式一致的“息屏后无感刷新”策略，不打断当前亮屏操作。

## 要求

- HyperOS 4 / Android 16+
- libxposed API 102 框架
- 模块作用域：`com.android.systemui` 与 `system`

## 原理

### SystemUI：壁纸取色放行

`SystemUiHook` 拦截 `com.android.systemui.theme.ThemeOverlayController$2.onColorsChanged(WallpaperColors, int, int)`：

- 当 `which & 1 != 0`（桌面壁纸）且颜色非空、颜色与当前值不同时，重置延迟状态并直接调用 `ThemeOverlayController.handleWallpaperColors`，绕过 HyperOS 对 `com.miui.aod` 等壁纸来源的拦截，让换壁纸后 Monet 取色立即重算。
- 锁屏壁纸、空颜色、未知 controller 或颜色未变化时原样 `chain.proceed()`。

### system_server：息屏后刷新桌面

`SystemServerHook` Hook `WindowProcessController.dispatchConfiguration(Configuration)` 与 `updateAssetConfiguration(int)`，只处理 `com.miui.home`：

- 比较 `Configuration.uiMode` 的 night 位与 `Configuration.assetsSeq`（反射），检测到深浅色或资源配置变化时挂起刷新任务。
- 屏幕已灭（`PowerManager.isInteractive() == false`）：120ms 防抖合并事件后立即执行。
- 屏幕亮着：注册 `ACTION_SCREEN_OFF` 接收器，等到下次息屏立即执行；若提前亮屏则取消本次调度并继续挂起。
- 执行前再次确认屏幕非交互且距上次刷新超过 2s 冷却；清除 `com.miui.home` 缓存（`deleteApplicationCacheFilesAsUser`）并 `forceStopPackageAsUser` 停止桌面，使桌面下次冷启动时重新生成图标缓存。
- 任一反射或系统 API 不可用时 fail-closed，仅记录日志，不影响系统进程正常运行。

## 安装

1. 从 Release 下载最新版 APK 并安装。
2. 在 LSPosed 中启用模块，作用域勾选“系统界面”（`com.android.systemui`）与“系统框架”（`system`）。
3. 重启设备后生效；由于作用域包含系统框架，后续更新也需重启。
4. 切换壁纸或系统深浅色后，息屏再亮屏即可看到图标更新。

## 局限

受桌面图标缓存机制限制，本模块无法做到即时、无缝、不打断的图标切换：

- 切换壁纸或主题时不会立即刷新图标，需息屏后由模块清除桌面缓存并停止桌面，亮屏后桌面冷启动重建缓存时才生效。
- 所有即时切换方案，无一例外要求桌面立刻重载。
- 这是息屏后的延迟更新方案，不适用于要求实时同步或零打断的场景。

## 构建

`build.ps1` 直接调用 Android Studio JBR 与 Android SDK 命令行工具完成编译、dex、打包、对齐和签名，签名使用 `~/.android/debug.keystore`（不存在时自动生成）：

```powershell
pwsh -File build.ps1
```

- 脚本顶部配置 JDK、Android SDK Platform / Build Tools 路径，libxposed API jar 从本机 Gradle 缓存中查找；环境不同时按实际位置修改。
- SDK 版本、版本号与 APK 输出名在 `app/build.gradle.kts` 与 `build.ps1` 中维护，产物为项目根目录下的 `HyperIconRefresh-v<version>-api102.apk`。

## 发布

推送 `v*` tag 会触发 GitHub Actions 构建并签名 APK，自动创建或更新 GitHub Release，并同步发布到 LSPosed 官方模块仓库 `Xposed-Modules-Repo/io.github.iamqwert.hypericon`（Release tag 为 `<versionCode>-<versionName>`）；也可在 Actions 页面手动触发。签名密钥库及密码通过仓库 Secrets（`KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`）注入，官方模块仓库发布使用 `MODULE_REPO_TOKEN`，均不随仓库分发。

## 日志

过滤 `HyperIconRefresh`、`HyperIconRefresh-SystemUI`、`HyperIconRefresh-SystemServer`：

```bash
adb logcat -s HyperIconRefresh HyperIconRefresh-SystemUI HyperIconRefresh-SystemServer
```

## 许可

GPL-3.0，见 `LICENSE`。
