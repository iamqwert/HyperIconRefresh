# HyperIconRefresh

修复 HyperOS 4（Android 17）在切换桌面壁纸或系统深浅色后，桌面主题图标（Themed Icons）不刷新的问题。采用与系统深色模式一致的“息屏后无感刷新”策略，不打断当前亮屏操作。

## 要求

- HyperOS 4 / Android 16+（当前在 Android 17 实机验证；`compileSdk 37`，`minSdk 36`）
- LSPosed，libxposed API 102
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

1. 安装 `HyperIconRefresh-v4.0.1-api102.apk`。
2. 在 LSPosed 中启用模块，作用域勾选“系统界面”（`com.android.systemui`）和“系统”（`system`）。
3. 重启设备后生效。
4. 切换壁纸或系统深浅色后，息屏再亮屏即可看到图标更新。

## 构建

`build.ps1` 使用 Android Studio JBR、Android SDK（Platform 37、Build Tools 37.0.0）、Gradle 缓存中的 libxposed API 102 jar 以及 `~/.android/debug.keystore` 直接编译、打包并签名：

```powershell
pwsh -File build.ps1
```

脚本顶部写死了本机 Android Studio JBR 与 SDK 路径，环境不同时按实际位置修改；产物为 `HyperIconRefresh-v4.0.1-api102.apk`。

## 日志

过滤 `HyperIconRefresh`、`HyperIconRefresh-SystemUI`、`HyperIconRefresh-SystemServer`：

```bash
adb logcat -s HyperIconRefresh HyperIconRefresh-SystemUI HyperIconRefresh-SystemServer
```

## 许可

GPL-3.0，见 `LICENSE`。
