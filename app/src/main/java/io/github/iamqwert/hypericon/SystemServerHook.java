package io.github.iamqwert.hypericon;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;

/**
 * Mirrors HyperOS's auto dark-mode switching policy for launcher icon refresh:
 *  - If a theme-relevant configuration change arrives while the screen is
 *    already off (or the device is not interactive), refresh immediately.
 *  - If it arrives while the screen is on, keep it pending and refresh as
 *    soon as the next screen-off event arrives.
 *
 * Refreshing while the screen is off is invisible to the user: the launcher
 * process is stopped and its cache is cleared, so it cold-starts later with
 * fresh icon caches / overlays.
 */
@SuppressLint("PrivateApi") // LSPosed 模块依赖反射访问隐藏 API
final class SystemServerHook {
    private static final String TAG = MainHook.TAG + "-SystemServer";
    private static final String TARGET_PROCESS = "com.miui.home";
    // Coalesce dispatchConfiguration + updateAssetConfiguration callbacks that
    // belong to the same logical change before acting.
    private static final long REFRESH_DEBOUNCE_MS = 120L;
    private static final long COOLDOWN_MS = 2000L;

    private static final Object LOCK = new Object();
    private static int sLastNightMode = -1;
    private static int sLastAssetsSeq = -1;
    private static boolean sPendingRefresh = false;
    private static String sPendingReason = null;
    private static int sPendingUserId = 0;
    private static int sPendingPid = -1;
    private static long sLastRefreshUptimeMs = 0L;
    private static boolean sReceiverRegistered = false;
    private static BroadcastReceiver sScreenStateReceiver = null;
    private static Runnable sScheduledTask = null;

    private SystemServerHook() {}

    static void install(XposedModule module, ClassLoader classLoader) {
        try {
            Class<?> wpcClass = Class.forName(
                    "com.android.server.wm.WindowProcessController",
                    false,
                    classLoader
            );
            Class<?> atmClass = Class.forName(
                    "com.android.server.wm.ActivityTaskManagerService",
                    false,
                    classLoader
            );

            Field wpcNameField = wpcClass.getDeclaredField("mName");
            wpcNameField.setAccessible(true);

            Field wpcAtmField = wpcClass.getDeclaredField("mAtm");
            wpcAtmField.setAccessible(true);

            Field wpcUserIdField = wpcClass.getDeclaredField("mUserId");
            wpcUserIdField.setAccessible(true);

            Field wpcPidField = wpcClass.getDeclaredField("mPid");
            wpcPidField.setAccessible(true);

            Field atmContextField = atmClass.getDeclaredField("mContext");
            atmContextField.setAccessible(true);

            Field atmHandlerField = atmClass.getDeclaredField("mH");
            atmHandlerField.setAccessible(true);

            Field assetsSeqField = findFieldQuietly(Configuration.class, "assetsSeq");

            Method dispatchConfigMethod = wpcClass.getDeclaredMethod(
                    "dispatchConfiguration",
                    Configuration.class
            );
            Method updateAssetConfigMethod = wpcClass.getDeclaredMethod(
                    "updateAssetConfiguration",
                    int.class
            );

            module.hook(dispatchConfigMethod).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object wpc = chain.getThisObject();
                    if (wpc == null || !TARGET_PROCESS.equals(wpcNameField.get(wpc))) {
                        return result;
                    }
                    Configuration config = (Configuration) chain.getArg(0);
                    if (config == null) {
                        return result;
                    }

                    int nightMode = config.uiMode & Configuration.UI_MODE_NIGHT_MASK;
                    int assetsSeq = assetsSeqField != null ? assetsSeqField.getInt(config) : -1;

                    String reason = null;
                    synchronized (LOCK) {
                        if (sLastNightMode == -1) {
                            sLastNightMode = nightMode;
                            if (assetsSeq >= 0) {
                                sLastAssetsSeq = assetsSeq;
                            }
                        } else {
                            boolean nightChanged = (nightMode != sLastNightMode);
                            boolean assetsChanged = (assetsSeq >= 0
                                    && sLastAssetsSeq != -1
                                    && assetsSeq != sLastAssetsSeq);
                            if (nightChanged || assetsChanged) {
                                reason = "dispatchConfig(night=" + sLastNightMode + "->" + nightMode
                                        + ", assetsSeq=" + sLastAssetsSeq + "->" + assetsSeq + ")";
                                sLastNightMode = nightMode;
                                if (assetsSeq >= 0) {
                                    sLastAssetsSeq = assetsSeq;
                                }
                            } else if (sLastAssetsSeq == -1 && assetsSeq >= 0) {
                                sLastAssetsSeq = assetsSeq;
                            }
                        }
                    }

                    if (reason != null) {
                        markPendingRefresh(
                                module, wpc, wpcAtmField, wpcUserIdField, wpcPidField,
                                atmContextField, atmHandlerField, reason
                        );
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "dispatchConfiguration hook error", t);
                    module.log(Log.ERROR, TAG, "dispatchConfiguration hook error", t);
                }
                return result;
            });

            module.hook(updateAssetConfigMethod).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object wpc = chain.getThisObject();
                    if (wpc == null || !TARGET_PROCESS.equals(wpcNameField.get(wpc))) {
                        return result;
                    }

                    int newAssetsSeq = (Integer) chain.getArg(0);
                    String reason = null;
                    synchronized (LOCK) {
                        if (sLastAssetsSeq == -1) {
                            sLastAssetsSeq = newAssetsSeq;
                        } else if (newAssetsSeq != sLastAssetsSeq) {
                            reason = "updateAssetConfig(assetsSeq=" + sLastAssetsSeq + "->" + newAssetsSeq + ")";
                            sLastAssetsSeq = newAssetsSeq;
                        }
                    }

                    if (reason != null) {
                        markPendingRefresh(
                                module, wpc, wpcAtmField, wpcUserIdField, wpcPidField,
                                atmContextField, atmHandlerField, reason
                        );
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "updateAssetConfiguration hook error", t);
                    module.log(Log.ERROR, TAG, "updateAssetConfiguration hook error", t);
                }
                return result;
            });

            Log.i(TAG, "Hooked WindowProcessController (v4.0.1 system-style screen-off refresh)");
            module.log(Log.INFO, TAG, "Hooked WindowProcessController (v4.0.1 system-style screen-off refresh)");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to install system_server hook", t);
            module.log(Log.ERROR, TAG, "Failed to install system_server hook", t);
        }
    }

    private static void markPendingRefresh(
            XposedModule module,
            Object wpc,
            Field wpcAtmField,
            Field wpcUserIdField,
            Field wpcPidField,
            Field atmContextField,
            Field atmHandlerField,
            String reason
    ) throws Throwable {
        Object atm = wpcAtmField.get(wpc);
        if (atm == null) return;
        Context context = (Context) atmContextField.get(atm);
        Handler handler = (Handler) atmHandlerField.get(atm);
        if (context == null || handler == null) return;

        int userId = wpcUserIdField.getInt(wpc);
        int pid = wpcPidField.getInt(wpc);
        boolean screenOff = isScreenOff(context);

        boolean needRegister;
        synchronized (LOCK) {
            sPendingRefresh = true;
            sPendingReason = reason;
            sPendingUserId = userId;
            sPendingPid = pid;
            needRegister = !sReceiverRegistered;
            if (needRegister) {
                sReceiverRegistered = true;
            }
        }

        String msg = "Queued com.miui.home refresh: " + reason
                + (screenOff ? " [screen already off -> immediate]" : " [waiting next screen-off]");
        Log.i(TAG, msg);
        module.log(Log.INFO, TAG, msg);

        if (needRegister) {
            handler.post(() -> registerScreenStateReceiver(module, context, handler));
        }
        if (screenOff) {
            // Already non-interactive (screen off / dozing): do not wait for the
            // next SCREEN_OFF broadcast, which may not happen for a long time.
            handler.post(() -> scheduleRefreshTask(module, context, handler, REFRESH_DEBOUNCE_MS));
        }
    }

    private static boolean isScreenOff(Context context) {
        try {
            PowerManager pm = context.getSystemService(PowerManager.class);
            return pm != null && !pm.isInteractive();
        } catch (Throwable t) {
            return false;
        }
    }

    private static void registerScreenStateReceiver(
            XposedModule module,
            Context context,
            Handler handler
    ) {
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_ON.equals(action)) {
                        boolean cancelled = false;
                        synchronized (LOCK) {
                            if (sScheduledTask != null) {
                                handler.removeCallbacks(sScheduledTask);
                                sScheduledTask = null;
                                cancelled = true;
                            }
                        }
                        if (cancelled) {
                            String m = "Screen turned on before scheduled refresh; keeping pending for next screen-off";
                            Log.i(TAG, m);
                            module.log(Log.INFO, TAG, m);
                        }
                        return;
                    }
                    if (!Intent.ACTION_SCREEN_OFF.equals(action)) {
                        return;
                    }
                    boolean hasPending;
                    synchronized (LOCK) {
                        hasPending = sPendingRefresh;
                    }
                    if (hasPending) {
                        String m = "Screen off: scheduling com.miui.home refresh immediately";
                        Log.i(TAG, m);
                        module.log(Log.INFO, TAG, m);
                        scheduleRefreshTask(module, context, handler, REFRESH_DEBOUNCE_MS);
                    }
                }
            };
            sScreenStateReceiver = receiver;
            context.registerReceiver(receiver, filter, null, handler);
            Log.i(TAG, "Registered ACTION_SCREEN_OFF/SCREEN_ON refresh receiver");
            module.log(Log.INFO, TAG, "Registered ACTION_SCREEN_OFF/SCREEN_ON refresh receiver");
        } catch (Throwable t) {
            synchronized (LOCK) {
                sReceiverRegistered = false;
                sScreenStateReceiver = null;
            }
            Log.e(TAG, "Failed to register screen-state receiver", t);
            module.log(Log.ERROR, TAG, "Failed to register screen-state receiver", t);
        }
    }

    private static void scheduleRefreshTask(
            XposedModule module,
            Context context,
            Handler handler,
            long delayMs
    ) {
        synchronized (LOCK) {
            if (!sPendingRefresh) {
                return;
            }
            if (sScheduledTask != null) {
                handler.removeCallbacks(sScheduledTask);
            }
            Runnable task = () -> runRefreshTask(module, context, handler);
            sScheduledTask = task;
            handler.postDelayed(task, Math.max(0L, delayMs));
        }
    }

    private static void runRefreshTask(
            XposedModule module,
            Context context,
            Handler handler
    ) {
        int userId;
        int pid;
        String reason;
        synchronized (LOCK) {
            sScheduledTask = null;
            if (!sPendingRefresh) {
                return;
            }
            if (!isScreenOff(context)) {
                // Screen came back on (e.g. receiver/race missed): never restart the
                // launcher visibly; keep pending and wait for the next screen-off.
                sScheduledTask = null;
                String m = "Refresh task skipped: screen is interactive again, keeping pending";
                Log.i(TAG, m);
                module.log(Log.INFO, TAG, m);
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (sLastRefreshUptimeMs > 0L
                    && (now - sLastRefreshUptimeMs) < COOLDOWN_MS) {
                long remaining = COOLDOWN_MS - (now - sLastRefreshUptimeMs);
                Runnable retry = () -> runRefreshTask(module, context, handler);
                sScheduledTask = retry;
                handler.postDelayed(retry, remaining);
                return;
            }
            sPendingRefresh = false;
            sLastRefreshUptimeMs = now;
            userId = sPendingUserId;
            pid = sPendingPid;
            reason = sPendingReason;
        }
        performSilentHomeRefresh(module, context, userId, pid, reason);
    }

    private static void performSilentHomeRefresh(
            XposedModule module,
            Context context,
            int userId,
            int lastKnownPid,
            String reason
    ) {
        String msg = "Executing silent refresh for com.miui.home: userId="
                + userId + ", reason=" + reason + " (screenOff=" + isScreenOff(context) + ")";
        Log.i(TAG, msg);
        module.log(Log.INFO, TAG, msg);

        // 1. Clear com.miui.home disk cache (never touches user layout/data).
        try {
            PackageManager pm = context.getPackageManager();
            if (pm != null) {
                Class<?> observerClass = Class.forName("android.content.pm.IPackageDataObserver");
                try {
                    Method m = pm.getClass().getMethod(
                            "deleteApplicationCacheFilesAsUser",
                            String.class, int.class, observerClass);
                    m.invoke(pm, TARGET_PROCESS, userId, null);
                } catch (NoSuchMethodException ignored) {
                    Method m = pm.getClass().getMethod(
                            "deleteApplicationCacheFiles", String.class, observerClass);
                    m.invoke(pm, TARGET_PROCESS, null);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to clear com.miui.home cache", t);
            module.log(Log.WARN, TAG, "Failed to clear com.miui.home cache", t);
        }

        // 2. Restart com.miui.home silently while screen is off so IconCacheV2 reloads fresh icons.
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            if (am != null) {
                try {
                    Method m = am.getClass().getMethod("forceStopPackageAsUser", String.class, int.class);
                    m.invoke(am, TARGET_PROCESS, userId);
                    return;
                } catch (NoSuchMethodException ignored) {
                    Method m = am.getClass().getMethod("forceStopPackage", String.class);
                    m.invoke(am, TARGET_PROCESS);
                    return;
                }
            }
            String failMsg = "forceStopPackage unavailable; skipping refresh (fail-closed), lastKnownPid="
                    + lastKnownPid;
            Log.w(TAG, failMsg);
            module.log(Log.WARN, TAG, failMsg);
        } catch (Throwable t) {
            Log.w(TAG, "forceStopPackage failed; skipping refresh (fail-closed)", t);
            module.log(Log.WARN, TAG, "forceStopPackage failed; skipping refresh (fail-closed)", t);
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
