# HyperIconRefresh

[简体中文](README.md) | English

Fixes themed icons on the launcher not refreshing after switching the launcher wallpaper or system theme on HyperOS 4. It uses the same "seamless refresh after screen-off" approach as the system dark mode, so it does not interrupt what you are doing while the screen is on.

## Requirements

- HyperOS 4 / Android 16+ (`minSdk 36`)
- libxposed API 102 framework
- Module scope: `com.android.systemui` and `system`

## How It Works

### SystemUI: allow wallpaper color extraction

`SystemUiHook` intercepts `ThemeOverlayController`'s `onColorsChanged(WallpaperColors, int, int)` listener (the listener class is resolved at runtime):

- For callbacks with `which & 1 != 0` (launcher wallpaper) and non-null colors, it first calls `chain.proceed()` (the original listener logic), then reads the wallpaper source from `Settings.Secure`'s `wallpaper_changed_*`: only `com.miui.aod` / `com.miui.android.fashiongallery` (the sources HyperOS returns early for) reset the deferred state and call `ThemeOverlayController.handleWallpaperColors` manually, so Monet recolors immediately after a wallpaper change; other sources are handled by the original logic. If the source cannot be read, it falls back to comparing whether `mCurrentColors` was updated.
- Lock screen wallpapers, null colors, unknown controllers, and similar cases go through `chain.proceed()` unchanged.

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

- The script reads the JDK and Android SDK from environment variables: `JAVA_HOME` (falls back to Android Studio's bundled JBR) and `ANDROID_HOME` / `ANDROID_SDK_ROOT` (falls back to `%LOCALAPPDATA%\Android\Sdk`); it reports a clear error if they are missing. The libxposed API jar is located in the local Gradle cache.
- `versionCode` / `versionName` are parsed from `app/build.gradle.kts` (falling back to the 10 / 4.0.1 defaults in `build.ps1`); the output is `HyperIconRefresh-v<versionName>-api102.apk` in the project root.

## Releases

Pushing a `v*` tag triggers GitHub Actions to build and sign the APK, create or update the GitHub Release, and publish the same APK to the LSPosed official module repository `Xposed-Modules-Repo/io.github.iamqwert.hypericon` (Release tag `<versionCode>-<versionName>`); it can also be triggered manually from the Actions page. The signing keystore and passwords are injected via repository Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`), and `MODULE_REPO_TOKEN` is used for the official module repository; none are distributed with the repository.

## Troubleshooting / Compatibility

### Compatibility

- Known support: HyperOS 4 / Android 16+ (`minSdk 36`) only.
- Tested versions / devices: the author has not published a full test matrix; public information only says HyperOS 4 / Android 16+.

### Confirm the hook is active

After installing and rebooting, filter logcat (keywords `HyperIconRefresh`, `HyperIconRefresh-SystemUI`, `HyperIconRefresh-SystemServer`):

```bash
adb logcat -s HyperIconRefresh HyperIconRefresh-SystemUI HyperIconRefresh-SystemServer
```

- A `Hooked ...` line means the corresponding hook is active, e.g. `Hooked <listenerClass>.onColorsChanged (listener resolved via ...)` (SystemUI), `Hooked WindowProcessController (v4.0.1 system-style screen-off refresh)` (system_server).
- `Failed to install ... hook` / `hook error` means it is not active; check the same log line.

### Uninstall / restore

Disable the module in LSPosed and reboot. The module does not change any data; it does clear the `com.miui.home` cache, so reopen the launcher (or reboot) to restore.

### Limitation

Themed icons only refresh after screen off → on (see Limitations).

See [docs/test-checklist.md](docs/test-checklist.md) for the manual verification checklist.

## License

GPL-3.0, see `LICENSE`.
