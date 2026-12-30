# HyperIconRefresh

简体中文 | [English](README_EN.md)

修复 HyperOS 4 在切换桌面壁纸或系统主题后，桌面主题图标（Themed Icon）不刷新的问题。采用与系统深色模式一致的“息屏后无感刷新”策略，不打断当前亮屏操作。

## 要求

- HyperOS 4 / Android 16+（`minSdk 36`）
- libxposed API 102 框架
- 模块作用域：`com.android.systemui` 与 `system`

## 原理

### SystemUI：壁纸取色放行

`SystemUiHook` 拦截 `ThemeOverlayController` 的 `onColorsChanged(WallpaperColors, int, int)` 监听器（监听器类在运行时解析）：

- 对 `which & 1 != 0`（桌面壁纸）且颜色非空的回调，先 `chain.proceed()` 执行原监听逻辑，再读 `Settings.Secure` 的 `wallpaper_changed_*` 壁纸来源：若为 `com.miui.aod` / `com.miui.android.fashiongallery`（HyperOS 原逻辑会提前 return 的来源），则重置延迟状态并手动调用 `ThemeOverlayController.handleWallpaperColors`，让换壁纸后 Monet 取色立即重算；其余来源交由原逻辑处理。来源读不到时退回比较 `mCurrentColors` 是否已更新。
- 锁屏壁纸、空颜色、未知 controller 等场景原样 `chain.proceed()`。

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

- 脚本从环境变量读取 JDK 与 Android SDK：`JAVA_HOME`（未设置时回退 Android Studio 自带 JBR）、`ANDROID_HOME` / `ANDROID_SDK_ROOT`（未设置时回退 `%LOCALAPPDATA%\Android\Sdk`），找不到会给出明确报错；libxposed API jar 从本机 Gradle 缓存中查找。
- `versionCode` / `versionName` 从 `app/build.gradle.kts` 解析（解析不到时回退 `build.ps1` 内置的 10 / 4.0.1），产物为项目根目录下的 `HyperIconRefresh-v<versionName>-api102.apk`。

## 发布

推送 `v*` tag 会触发 GitHub Actions 构建并签名 APK，自动创建或更新 GitHub Release，并同步发布到 LSPosed 官方模块仓库 `Xposed-Modules-Repo/io.github.iamqwert.hypericon`（Release tag 为 `<versionCode>-<versionName>`）；也可在 Actions 页面手动触发。签名密钥库及密码通过仓库 Secrets（`KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`）注入，官方模块仓库发布使用 `MODULE_REPO_TOKEN`，均不随仓库分发。

## 排查 / 兼容性

### 兼容性

- 已知只支持 HyperOS 4 / Android 16+（`minSdk 36`），其他版本不适用。
- 已测试版本 / 设备：作者未公布完整测试矩阵，目前公开信息只说明 HyperOS 4 / Android 16+。

### 确认 hook 是否生效

安装并重启后，过滤 logcat（关键字 `HyperIconRefresh`、`HyperIconRefresh-SystemUI`、`HyperIconRefresh-SystemServer`）：

```bash
adb logcat -s HyperIconRefresh HyperIconRefresh-SystemUI HyperIconRefresh-SystemServer
```

- 出现 `Hooked ...` 行即表示对应 hook 已生效，例如 `Hooked <listenerClass>.onColorsChanged (listener resolved via ...)`（SystemUI）、`Hooked WindowProcessController (v4.0.1 system-style screen-off refresh)`（system_server）。
- 出现 `Failed to install ... hook` / `hook error` 则未生效，查看同一行日志。

### 卸载 / 恢复

在 LSPosed 中停用模块后重启。模块不改数据；但会清除 `com.miui.home` 缓存，停用后重开桌面（或重启）即可恢复。

### 限制

主题图标需息屏 → 亮屏后才刷新（详见「局限」）。

完整的手动验证步骤见 [docs/test-checklist.md](docs/test-checklist.md)。

## 许可

GPL-3.0，见 `LICENSE`。
