package io.github.iamqwert.hypericon;

import android.annotation.SuppressLint;
import android.app.WallpaperColors;
import android.content.ContentResolver;
import android.content.Context;
import android.provider.Settings;
import android.util.Log;
import android.util.SparseArray;
import android.util.SparseIntArray;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedModule;

@SuppressLint("PrivateApi") // LSPosed 模块依赖反射访问隐藏 API
final class SystemUiHook {
    private static final String TAG = MainHook.TAG + "-SystemUI";

    private static final String CONTROLLER_CLASS =
            "com.android.systemui.theme.ThemeOverlayController";
    private static final String HELPER_CLASS =
            "com.miui.keyguard.utils.ThemeOverlayControllerHelper";
    // The two wallpaper source values HyperOS's onColorsChanged early-returns for.
    private static final String BLOCKED_SOURCE_AOD = "com.miui.aod";
    private static final String BLOCKED_SOURCE_FASHION_GALLERY =
            "com.miui.android.fashiongallery";
    // Upper bound for the legacy ThemeOverlayController$N anonymous-class name probe.
    private static final int MAX_ANON_CLASS_PROBE = 20;

    private SystemUiHook() {}

    /**
     * @return true if the onColorsChanged hook was installed, false otherwise.
     */
    static boolean install(XposedModule module, ClassLoader classLoader) {
        try {
            Class<?> controllerClass;
            try {
                controllerClass = Class.forName(CONTROLLER_CLASS, false, classLoader);
            } catch (Throwable t) {
                logRequiredMissing(module, CONTROLLER_CLASS + " class", t);
                return false;
            }

            // The old code hard-coded ThemeOverlayController$2. Resolve the real listener
            // class dynamically instead (anonymous-class numbering changes per build).
            ListenerResolution resolution = findListenerClass(controllerClass, classLoader);
            if (resolution == null) {
                logRequiredMissing(
                        module,
                        "listener class for " + CONTROLLER_CLASS
                                + " (tried mOnColorsChangedListener field type, "
                                + "getDeclaredClasses(), and ThemeOverlayController$N probe 1.."
                                + MAX_ANON_CLASS_PROBE + ")",
                        null);
                return false;
            }
            Class<?> listenerClass = resolution.listenerClass;

            Method onColorsChanged;
            try {
                onColorsChanged = listenerClass.getDeclaredMethod(
                        "onColorsChanged",
                        WallpaperColors.class,
                        int.class,
                        int.class
                );
            } catch (Throwable t) {
                logRequiredMissing(module,
                        listenerClass.getName()
                                + ".onColorsChanged(WallpaperColors, int, int) method", t);
                return false;
            }

            Method handleWallpaperColors;
            try {
                handleWallpaperColors = controllerClass.getDeclaredMethod(
                        "handleWallpaperColors",
                        WallpaperColors.class,
                        int.class,
                        int.class
                );
                handleWallpaperColors.setAccessible(true);
            } catch (Throwable t) {
                logRequiredMissing(module,
                        CONTROLLER_CLASS
                                + ".handleWallpaperColors(WallpaperColors, int, int) method", t);
                return false;
            }

            Field outerThisField;
            try {
                outerThisField = listenerClass.getDeclaredField("this$0");
                outerThisField.setAccessible(true);
            } catch (Throwable t) {
                logRequiredMissing(module, listenerClass.getName() + ".this$0 field", t);
                return false;
            }

            Field currentColorsField;
            try {
                currentColorsField = controllerClass.getDeclaredField("mCurrentColors");
                currentColorsField.setAccessible(true);
            } catch (Throwable t) {
                logRequiredMissing(module, CONTROLLER_CLASS + ".mCurrentColors field", t);
                return false;
            }

            // Optional symbols: absence only warns and install still proceeds.
            Field contextField = findFieldQuietly(controllerClass, "mContext");
            Field acceptColorEventsField =
                    findFieldQuietly(controllerClass, "mAcceptColorEvents");
            Field deferredColorsField =
                    findFieldQuietly(controllerClass, "mDeferredWallpaperColors");
            Field deferredFlagsField =
                    findFieldQuietly(controllerClass, "mDeferredWallpaperColorsFlags");

            Class<?> helperClass = null;
            try {
                helperClass = Class.forName(HELPER_CLASS, false, classLoader);
            } catch (Throwable ignored) {
                // Optional: the helper class is absent on some HyperOS builds.
            }
            Field helperDeferredColorsField = helperClass == null
                    ? null : findFieldQuietly(helperClass, "mDeferredWallpaperColors");
            Field helperDeferredFlagsField = helperClass == null
                    ? null : findFieldQuietly(helperClass, "mDeferredWallpaperColorsFlags");

            if (contextField == null) {
                warnOptionalMissing(module, CONTROLLER_CLASS + ".mContext");
            }
            if (acceptColorEventsField == null) {
                warnOptionalMissing(module, CONTROLLER_CLASS + ".mAcceptColorEvents");
            }
            if (deferredColorsField == null) {
                warnOptionalMissing(module, CONTROLLER_CLASS + ".mDeferredWallpaperColors");
            }
            if (deferredFlagsField == null) {
                warnOptionalMissing(module, CONTROLLER_CLASS + ".mDeferredWallpaperColorsFlags");
            }
            if (helperClass == null) {
                warnOptionalMissing(module, HELPER_CLASS + " class");
            } else {
                if (helperDeferredColorsField == null) {
                    warnOptionalMissing(module, HELPER_CLASS + ".mDeferredWallpaperColors");
                }
                if (helperDeferredFlagsField == null) {
                    warnOptionalMissing(module, HELPER_CLASS + ".mDeferredWallpaperColorsFlags");
                }
            }

            module.hook(onColorsChanged).intercept(chain -> {
                boolean proceeded = false;
                Object proceedResult = null;
                try {
                    WallpaperColors colors = (WallpaperColors) chain.getArg(0);
                    int which = (Integer) chain.getArg(1);
                    int userId = (Integer) chain.getArg(2);

                    // Only home wallpaper colors are eligible. All other cases
                    // (lock-only updates, null colors, unknown controller) go
                    // through the original listener unchanged.
                    if ((which & 1) == 0 || colors == null) {
                        proceeded = true;
                        return chain.proceed();
                    }

                    Object controller = outerThisField.get(chain.getThisObject());
                    if (controller == null) {
                        proceeded = true;
                        return chain.proceed();
                    }

                    SparseArray<?> currentColorsBefore =
                            (SparseArray<?>) currentColorsField.get(controller);
                    Object beforeColors = currentColorsBefore == null
                            ? null : currentColorsBefore.get(userId);

                    // Run the original listener first so HyperOS's own state updates at
                    // the top of onColorsChanged (ThemeOverlayControllerHelper
                    // .updateWallpaperType / currentWallpaperType, ...) are preserved.
                    // Set proceeded BEFORE the call: chain.proceed() is one-shot, so the
                    // catch block must never call it again once we reach this point.
                    proceeded = true;
                    proceedResult = chain.proceed();

                    SparseArray<?> currentColorsAfter =
                            (SparseArray<?>) currentColorsField.get(controller);
                    Object afterColors = currentColorsAfter == null
                            ? null : currentColorsAfter.get(userId);
                    // If the original listener already consumed this event (e.g. a build
                    // where it does not early-return), never call handleWallpaperColors
                    // a second time.
                    if (colors.equals(afterColors) || colors.equals(beforeColors)) {
                        return proceedResult;
                    }

                    // Explicit criterion: read the Settings.Secure wallpaper source that
                    // HyperOS's own onColorsChanged compares against. Only the two values
                    // HyperOS early-returns for need the manual handleWallpaperColors
                    // path; a readable but different source is handled by the original.
                    Boolean blockedSource =
                            readBlockedWallpaperSource(controller, contextField, which);
                    if (blockedSource != null && !blockedSource.booleanValue()) {
                        return proceedResult;
                    }
                    // blockedSource == null (mContext / ContentResolver / Settings
                    // unreadable): unknown case, fall back to the mCurrentColors
                    // comparison above; reaching here means colors didn't change.

                    // Blocked source (com.miui.aod / com.miui.android.fashiongallery):
                    // reset the deferred state and call handleWallpaperColors ourselves.
                    if (acceptColorEventsField != null) {
                        acceptColorEventsField.setBoolean(controller, true);
                    }
                    if (deferredColorsField != null) {
                        Object deferred = deferredColorsField.get(controller);
                        if (deferred instanceof SparseArray<?>) {
                            ((SparseArray<?>) deferred).put(userId, null);
                        }
                    }
                    if (deferredFlagsField != null) {
                        Object deferredFlags = deferredFlagsField.get(controller);
                        if (deferredFlags instanceof SparseIntArray) {
                            ((SparseIntArray) deferredFlags).put(userId, 0);
                        }
                    }
                    // HyperOS also keeps the same deferred state in static fields of
                    // ThemeOverlayControllerHelper (optional; guarded by null checks).
                    if (helperDeferredColorsField != null
                            && Modifier.isStatic(helperDeferredColorsField.getModifiers())) {
                        Object deferred = helperDeferredColorsField.get(null);
                        if (deferred instanceof SparseArray<?>) {
                            ((SparseArray<?>) deferred).put(userId, null);
                        }
                    }
                    if (helperDeferredFlagsField != null
                            && Modifier.isStatic(helperDeferredFlagsField.getModifiers())) {
                        Object deferredFlags = helperDeferredFlagsField.get(null);
                        if (deferredFlags instanceof SparseIntArray) {
                            ((SparseIntArray) deferredFlags).put(userId, 0);
                        }
                    }

                    String msg = "Forwarding wallpaper colors immediately: which="
                            + which + ", userId=" + userId + ", colors=" + colors;
                    Log.i(TAG, msg);
                    module.log(Log.INFO, TAG, msg);
                    handleWallpaperColors.invoke(controller, colors, which, userId);
                    return proceedResult;
                } catch (Throwable t) {
                    Log.e(TAG, "onColorsChanged hook failed, falling back", t);
                    module.log(Log.ERROR, TAG, "onColorsChanged hook failed, falling back", t);
                    if (proceeded) {
                        // chain.proceed() was already attempted (it is one-shot): never
                        // call it again from the catch. Rethrow instead.
                        throw t;
                    }
                    return chain.proceed();
                }
            });

            String msg = "Hooked " + listenerClass.getName() + ".onColorsChanged"
                    + " (listener resolved via " + resolution.via + ")";
            Log.i(TAG, msg);
            module.log(Log.INFO, TAG, msg);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to install SystemUI hook", t);
            module.log(Log.ERROR, TAG, "Failed to install SystemUI hook", t);
            return false;
        }
    }

    /**
     * Resolve the ThemeOverlayController listener class without relying on a fixed
     * anonymous-class number. Order:
     *   1. the declared type of ThemeOverlayController.mOnColorsChangedListener;
     *   2. an inner class declaring onColorsChanged(WallpaperColors, int, int);
     *   3. a small-range ThemeOverlayController$N probe.
     */
    private static ListenerResolution findListenerClass(
            Class<?> controllerClass, ClassLoader classLoader) {
        try {
            Field listenerField = controllerClass.getDeclaredField("mOnColorsChangedListener");
            Class<?> fieldType = listenerField.getType();
            if (isListenerClass(fieldType)) {
                return new ListenerResolution(fieldType, "mOnColorsChangedListener field type");
            }
        } catch (Throwable ignored) {
            // fall through to the next strategy
        }

        try {
            Class<?>[] declaredClasses = controllerClass.getDeclaredClasses();
            for (Class<?> inner : declaredClasses) {
                if (isListenerClass(inner)) {
                    return new ListenerResolution(inner, "getDeclaredClasses()");
                }
            }
        } catch (Throwable ignored) {
            // fall through to the next strategy
        }

        for (int i = 1; i <= MAX_ANON_CLASS_PROBE; i++) {
            try {
                Class<?> candidate = Class.forName(
                        controllerClass.getName() + "$" + i, false, classLoader);
                if (isListenerClass(candidate)) {
                    return new ListenerResolution(
                            candidate, "ThemeOverlayController$" + i + " probe");
                }
            } catch (Throwable ignored) {
                // keep probing
            }
        }
        return null;
    }

    private static boolean isListenerClass(Class<?> clazz) {
        if (clazz == null) {
            return false;
        }
        try {
            clazz.getDeclaredMethod(
                    "onColorsChanged", WallpaperColors.class, int.class, int.class);
        } catch (Throwable ignored) {
            return false;
        }
        // The hook needs the synthetic this$0 field to reach the controller instance.
        try {
            clazz.getDeclaredField("this$0");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final class ListenerResolution {
        final Class<?> listenerClass;
        final String via;

        ListenerResolution(Class<?> listenerClass, String via) {
            this.listenerClass = listenerClass;
            this.via = via;
        }
    }

    /**
     * Read the Settings.Secure wallpaper source HyperOS's onColorsChanged checks.
     *
     * @return Boolean.TRUE  source is one of the two blocked values (com.miui.aod,
     *                       com.miui.android.fashiongallery) -> manual path needed;
     *         Boolean.FALSE source was read and is not blocked -> original handles it;
     *         null          source could not be read -> caller falls back to the
     *                       mCurrentColors comparison
     */
    private static Boolean readBlockedWallpaperSource(
            Object controller, Field contextField, int which) {
        if (contextField == null) {
            return null;
        }
        try {
            Object context = contextField.get(controller);
            if (context == null) {
                return null;
            }
            ContentResolver resolver = ((Context) context).getContentResolver();
            if (resolver == null) {
                return null;
            }
            // HyperOS maps "both" (which == 3) to wallpaper_changed_1.
            String key = (which == 3)
                    ? "wallpaper_changed_1"
                    : "wallpaper_changed_" + which;
            String source = Settings.Secure.getString(resolver, key);
            if (source == null) {
                // No source recorded (or the setting is absent): unknown, fall back
                // to the mCurrentColors comparison instead of treating it as "not blocked".
                return null;
            }
            return isBlockedWallpaperSource(source) ? Boolean.TRUE : Boolean.FALSE;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isBlockedWallpaperSource(String source) {
        return BLOCKED_SOURCE_AOD.equals(source)
                || BLOCKED_SOURCE_FASHION_GALLERY.equals(source);
    }

    private static void logRequiredMissing(XposedModule module, String symbol, Throwable cause) {
        String msg = "Required symbol missing, aborting SystemUI hook install: " + symbol;
        Log.e(TAG, msg, cause);
        module.log(Log.ERROR, TAG, msg, cause);
    }

    private static void warnOptionalMissing(XposedModule module, String symbol) {
        String msg = "Optional symbol missing, ignored: " + symbol;
        Log.w(TAG, msg);
        module.log(Log.WARN, TAG, msg);
    }

    private static Field findFieldQuietly(Class<?> clazz, String name) {
        if (clazz == null) {
            return null;
        }
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            try {
                Field f = current.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }
}
