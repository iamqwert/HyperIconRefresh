package io.github.iamqwert.hypericon;

import android.annotation.SuppressLint;
import android.app.WallpaperColors;
import android.util.Log;
import android.util.SparseArray;
import android.util.SparseIntArray;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;

@SuppressLint("PrivateApi") // LSPosed 模块依赖反射访问隐藏 API
final class SystemUiHook {
    private static final String TAG = MainHook.TAG + "-SystemUI";

    private SystemUiHook() {}

    static void install(XposedModule module, ClassLoader classLoader) {
        try {
            Class<?> listenerClass = Class.forName(
                    "com.android.systemui.theme.ThemeOverlayController$2",
                    false,
                    classLoader
            );
            Class<?> controllerClass = Class.forName(
                    "com.android.systemui.theme.ThemeOverlayController",
                    false,
                    classLoader
            );

            Method onColorsChanged = listenerClass.getDeclaredMethod(
                    "onColorsChanged",
                    WallpaperColors.class,
                    int.class,
                    int.class
            );
            Method handleWallpaperColors = controllerClass.getDeclaredMethod(
                    "handleWallpaperColors",
                    WallpaperColors.class,
                    int.class,
                    int.class
            );
            handleWallpaperColors.setAccessible(true);

            Field outerThisField = listenerClass.getDeclaredField("this$0");
            outerThisField.setAccessible(true);

            Field currentColorsField = controllerClass.getDeclaredField("mCurrentColors");
            currentColorsField.setAccessible(true);

            Field acceptColorEventsField = findFieldQuietly(controllerClass, "mAcceptColorEvents");
            Field deferredColorsField = findFieldQuietly(controllerClass, "mDeferredWallpaperColors");
            Field deferredFlagsField = findFieldQuietly(controllerClass, "mDeferredWallpaperColorsFlags");

            module.hook(onColorsChanged).intercept(chain -> {
                try {
                    WallpaperColors colors = (WallpaperColors) chain.getArg(0);
                    int which = (Integer) chain.getArg(1);
                    int userId = (Integer) chain.getArg(2);

                    // Only bypass the lock-screen filter for home wallpaper colors.
                    // All other cases (lock-only updates, null colors, unknown controller)
                    // must proceed through the original listener unchanged.
                    if ((which & 1) == 0 || colors == null) {
                        return chain.proceed();
                    }

                    Object controller = outerThisField.get(chain.getThisObject());
                    if (controller == null) {
                        return chain.proceed();
                    }

                    SparseArray<?> currentColors = (SparseArray<?>) currentColorsField.get(controller);
                    if (currentColors != null) {
                        Object existing = currentColors.get(userId);
                        if (colors.equals(existing)) {
                            return chain.proceed();
                        }
                    }

                    if (acceptColorEventsField != null) {
                        acceptColorEventsField.setBoolean(controller, true);
                    }
                    if (deferredColorsField != null) {
                        SparseArray<?> deferred = (SparseArray<?>) deferredColorsField.get(controller);
                        if (deferred != null) {
                            deferred.put(userId, null);
                        }
                    }
                    if (deferredFlagsField != null) {
                        SparseIntArray deferredFlags = (SparseIntArray) deferredFlagsField.get(controller);
                        if (deferredFlags != null) {
                            deferredFlags.put(userId, 0);
                        }
                    }

                    String msg = "Forwarding wallpaper colors immediately: which="
                            + which + ", userId=" + userId + ", colors=" + colors;
                    Log.i(TAG, msg);
                    module.log(Log.INFO, TAG, msg);
                    handleWallpaperColors.invoke(controller, colors, which, userId);
                    return null;
                } catch (Throwable t) {
                    Log.e(TAG, "onColorsChanged hook failed, falling back", t);
                    module.log(Log.ERROR, TAG, "onColorsChanged hook failed, falling back", t);
                    return chain.proceed();
                }
            });

            Log.i(TAG, "Hooked ThemeOverlayController$2.onColorsChanged");
            module.log(Log.INFO, TAG, "Hooked ThemeOverlayController$2.onColorsChanged");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to install SystemUI hook", t);
            module.log(Log.ERROR, TAG, "Failed to install SystemUI hook", t);
        }
    }

    private static Field findFieldQuietly(Class<?> clazz, String name) {
        try {
            Field f = clazz.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
