# HyperIconRefresh

[简体中文](README.md) | English

Fixes themed icons on the launcher not refreshing after switching the launcher wallpaper or system theme on HyperOS 4. It uses the same "seamless refresh after screen-off" approach as the system dark mode, so it does not interrupt what you are doing while the screen is on.

## Requirements

- HyperOS 4 / Android 16+
- libxposed API 102 framework
- Module scope: `com.android.systemui` and `system`

## How It Works

### SystemUI: allow wallpaper color extraction

`SystemUiHook` intercepts `com.android.systemui.theme.ThemeOverlayController$2.onColorsChanged(WallpaperColors, int, int)`:

- When `which & 1 != 0` (launcher wallpaper), the colors are non-null, and differ from the current value, it resets the deferred state and calls `ThemeOverlayController.handleWallpaperColors` directly, bypassing HyperOS's blocking of wallpaper sources such as `com.miui.aod` so Monet recolors immediately after a wallpaper change.
- For lock screen wallpapers, null colors, unknown controllers, or unchanged colors, it calls `chain.proceed()` unchanged.

### system_server: refresh launcher after screen-off

`SystemServerHook` hooks `WindowProcessController.dispatchConfiguration(Configuration)` and `updateAssetConfiguration(int)`, only for `com.miui.home`:

- It compares the night bit of `Configuration.uiMode` and `Configuration.assetsSeq` (via reflection); when a dark/light or asset configuration change is detected, it schedules a pending refresh.
- Screen already off (`PowerManager.isInteractive() == false`): executes immediately after a 120ms debounce that merges events.
- Screen on: registers an `ACTION_SCREEN_OFF` receiver and executes on the next screen-off; if the screen turns on earlier, it cancels this schedule and keeps the refresh pending.
- Before executing, it re-checks that the screen is non-interactive and that more than 2s have passed since the last refresh; then it clears the `com.miui.home` cache (`deleteApplicationCacheFilesAsUser`) and stops the launcher with `forceStopPackageAsUser`, so the launcher rebuilds its icon cache on next cold start.
- If any reflection or system API is unavailable, it fails closed and only logs, without affecting normal operation of system processes.

## Installation

1. Download the latest APK from Releases and install it.
2. Enable the module in LSPosed and select both "System UI" (`com.android.systemui`) and "System Framework" (`system`) in scope.
3. Reboot to take effect; since the scope includes the system framework, later updates also require a reboot.
4. After switching the wallpaper or system dark/light mode, turn the screen off and back on to see the updated icons.

## Limitations

Limited by the launcher's icon cache mechanism, this module cannot achieve instant, seamless, non-disruptive icon switching:

- Icons are not refreshed immediately when switching wallpapers or themes. The module clears the launcher cache and stops the launcher only after screen-off, and the new icons take effect when the launcher cold-starts and rebuilds its cache after the screen turns back on.
- Every instant switching approach, without exception, requires the launcher to reload immediately.
- This is a deferred update after screen-off; it is not suitable for scenarios that require real-time sync or zero interruption.

## Building

`build.ps1` directly invokes Android Studio JBR and Android SDK command-line tools to compile, dex, package, align, and sign, using `~/.android/debug.keystore` for signing (generated automatically if missing):

```powershell
pwsh -File build.ps1
```

- JDK and Android SDK Platform / Build Tools paths are configured at the top of the script; the libxposed API jar is located in the local Gradle cache. Adjust them to your environment.
- SDK versions, version number, and APK output name are maintained in `app/build.gradle.kts` and `build.ps1`. The output is `HyperIconRefresh-v<version>-api102.apk` in the project root.

## Releases

Pushing a `v*` tag triggers GitHub Actions to build and sign the APK, create or update the GitHub Release, and publish the same APK to the LSPosed official module repository `Xposed-Modules-Repo/io.github.iamqwert.hypericon` (Release tag `<versionCode>-<versionName>`); it can also be triggered manually from the Actions page. The signing keystore and passwords are injected via repository Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`), and `MODULE_REPO_TOKEN` is used for the official module repository; none are distributed with the repository.

## Logs

Filter by `HyperIconRefresh`, `HyperIconRefresh-SystemUI`, and `HyperIconRefresh-SystemServer`:

```bash
adb logcat -s HyperIconRefresh HyperIconRefresh-SystemUI HyperIconRefresh-SystemServer
```

## License

GPL-3.0, see `LICENSE`.
