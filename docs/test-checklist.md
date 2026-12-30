# HyperIconRefresh 手动验证清单

适用：HyperOS 4 / Android 16+（`minSdk 36`），LSPosed 已启用模块（作用域 `com.android.systemui` 与 `system`）并已重启。

先在另一个终端持续过滤日志：

```bash
adb logcat -s HyperIconRefresh HyperIconRefresh-SystemUI HyperIconRefresh-SystemServer
```

## 0. 安装确认

- [ ] 安装 APK，在 LSPosed 启用模块并勾选两个作用域后重启。
- [ ] 日志出现 `Hooked <listenerClass>.onColorsChanged (listener resolved via ...)`（SystemUI；listener 类运行时解析）。
- [ ] 日志出现 `Hooked WindowProcessController (v4.0.1 system-style screen-off refresh)`（system_server）。

## 1. 换壁纸 → system_accent 是否变

- [ ] 记录当前值：`adb shell cmd overlay lookup android android:color/system_accent1_500`
- [ ] 设置 → 壁纸，换一张颜色明显不同的主屏壁纸。
- [ ] 息屏 → 亮屏，等待桌面重新加载。
- [ ] 再执行上面的 lookup，`system_accent1_500` 应随新壁纸变化。

## 2. 切换深浅色 → 息屏亮屏看图标

- [ ] 开启桌面主题图标（设置 → 桌面 → 图标 → 主题图标）。
- [ ] 切换系统深色 / 浅色模式。
- [ ] 息屏 → 亮屏，等待桌面冷启动。
- [ ] 桌面主题图标随深浅色变化。

## 3. logcat 关键字

- `Hooked ...`：hook 已安装
- `Queued com.miui.home refresh`：刷新已排队（等下一次息屏）
- `Screen off: scheduling com.miui.home refresh immediately`：息屏后立即调度
- `Executing silent refresh for com.miui.home`：执行清除缓存并停止桌面
- `Failed to install ... hook` / `hook error`：hook 失败

## 4. 卸载 / 恢复

- [ ] 在 LSPosed 中停用模块并重启。
- [ ] 桌面恢复即可：模块不改数据，但会清除 `com.miui.home` 缓存，重开桌面（或重启）即可恢复。
