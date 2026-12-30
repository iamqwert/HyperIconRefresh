package io.github.iamqwert.hypericon;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Binder;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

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
    // deleteApplicationCacheFilesAsUser is asynchronous. Wait for its
    // IPackageDataObserver.onRemoveCompleted callback, but never longer than this:
    // the screen-off refresh must still happen if the callback is lost.
    private static final long OBSERVER_TIMEOUT_MS = 2500L;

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
            Class<?> wpcClass = requireClass(
                    "com.android.server.wm.WindowProcessController",
                    classLoader
            );
            Class<?> atmClass = requireClass(
                    "com.android.server.wm.ActivityTaskManagerService",
                    classLoader
            );

            Field wpcNameField = requireField(wpcClass, "mName");
            Field wpcAtmField = requireField(wpcClass, "mAtm");
            Field wpcUserIdField = requireField(wpcClass, "mUserId");
            Field wpcPidField = requireField(wpcClass, "mPid");
            Field atmContextField = requireField(atmClass, "mContext");
            Field atmHandlerField = requireField(atmClass, "mH");

            Field assetsSeqField = findFieldQuietly(Configuration.class, "assetsSeq");
            if (assetsSeqField == null) {
                Log.i(TAG, "Optional field Configuration.assetsSeq not found; assetsSeq detection disabled");
            }

            Method dispatchConfigMethod = requireMethod(
                    wpcClass,
                    "dispatchConfiguration",
                    Configuration.class
            );
            Method updateAssetConfigMethod = requireMethod(
                    wpcClass,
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
            String failMsg = "Failed to install system_server hook: " + t.getMessage()
                    + " — 该 HyperOS 构建不匹配 (this HyperOS build does not match)";
            Log.e(TAG, failMsg, t);
            module.log(Log.ERROR, TAG, failMsg, t);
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
            Log.w(TAG, "isScreenOff check failed; treating screen as on", t);
            return false;
        }
    }

    private static void registerScreenStateReceiver(
            XposedModule module,
            Context context,
            Handler handler
    ) {
        try {
            BroadcastReceiver previousReceiver;
            synchronized (LOCK) {
                previousReceiver = sScreenStateReceiver;
            }
            if (previousReceiver != null) {
                try {
                    context.unregisterReceiver(previousReceiver);
                    Log.i(TAG, "Unregistered previous screen-state receiver before re-registering");
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to unregister previous screen-state receiver (ignored)", t);
                    module.log(Log.WARN, TAG, "Failed to unregister previous screen-state receiver (ignored)", t);
                }
            }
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
            synchronized (LOCK) {
                sScreenStateReceiver = receiver;
            }
            context.registerReceiver(
                    receiver, filter, null, handler, Context.RECEIVER_NOT_EXPORTED);
            Log.i(TAG, "Registered ACTION_SCREEN_OFF/SCREEN_ON refresh receiver (RECEIVER_NOT_EXPORTED)");
            module.log(Log.INFO, TAG, "Registered ACTION_SCREEN_OFF/SCREEN_ON refresh receiver (RECEIVER_NOT_EXPORTED)");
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
        performSilentHomeRefresh(module, context, handler, userId, pid, reason);
    }

    private static void performSilentHomeRefresh(
            XposedModule module,
            Context context,
            Handler handler,
            int userId,
            int lastKnownPid,
            String reason
    ) {
        String msg = "Executing silent refresh for com.miui.home: userId="
                + userId + ", reason=" + reason + " (screenOff=" + isScreenOff(context) + ")";
        Log.i(TAG, msg);
        module.log(Log.INFO, TAG, msg);

        // 1. Clear com.miui.home disk cache (never touches user layout/data).
        //    deleteApplicationCacheFilesAsUser is asynchronous: the old code passed a
        //    null observer and force-stopped the launcher immediately, so the cache
        //    might not have been cleared before the process was killed. Use an
        //    IPackageDataObserver proxy and only force-stop from onRemoveCompleted.
        final AtomicBoolean observerFinished = new AtomicBoolean(false);
        final Runnable forceStopNow = () -> {
            if (observerFinished.compareAndSet(false, true)) {
                if (!isScreenOff(context)) {
                    synchronized (LOCK) {
                        sPendingRefresh = true;
                    }
                    String m = "Refresh aborted before forceStop: screen became interactive; "
                            + "keeping pending for next screen-off";
                    Log.i(TAG, m);
                    module.log(Log.INFO, TAG, m);
                    return;
                }
                forceStopHomePackage(module, context, userId, lastKnownPid);
            }
        };
        final Runnable observerTimeout = () -> {
            if (observerFinished.compareAndSet(false, true)) {
                if (!isScreenOff(context)) {
                    synchronized (LOCK) {
                        sPendingRefresh = true;
                    }
                    String m = "Observer timeout after screen became interactive; "
                            + "keeping pending for next screen-off";
                    Log.i(TAG, m);
                    module.log(Log.INFO, TAG, m);
                    return;
                }
                String timeoutMsg = "deleteApplicationCacheFilesAsUser observer timeout after "
                        + OBSERVER_TIMEOUT_MS + "ms; force-stopping com.miui.home anyway";
                Log.w(TAG, timeoutMsg);
                module.log(Log.WARN, TAG, timeoutMsg);
                forceStopHomePackage(module, context, userId, lastKnownPid);
            }
        };

        boolean observerArmed = false;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm != null) {
                Class<?> observerClass = Class.forName("android.content.pm.IPackageDataObserver");
                ClassLoader observerLoader = observerClass.getClassLoader();
                if (observerLoader == null) {
                    observerLoader = SystemServerHook.class.getClassLoader();
                }
                final Binder observerBinder = new Binder();
                InvocationHandler invocationHandler = (proxy, method, args) -> {
                    String methodName = method.getName();
                    if ("onRemoveCompleted".equals(methodName)) {
                        boolean succeeded = args != null
                                && args.length > 1
                                && Boolean.TRUE.equals(args[1]);
                        String callbackMsg = "deleteApplicationCacheFilesAsUser onRemoveCompleted: package="
                                + (args != null && args.length > 0 ? args[0] : null)
                                + ", succeeded=" + succeeded;
                        Log.i(TAG, callbackMsg);
                        module.log(Log.INFO, TAG, callbackMsg);
                        handler.post(forceStopNow);
                        return null;
                    }
                    if ("toString".equals(methodName)) {
                        return "IPackageDataObserver proxy";
                    }
                    if ("hashCode".equals(methodName)) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(methodName)) {
                        return args != null && args.length == 1 && proxy == args[0];
                    }
                    if ("asBinder".equals(methodName)) {
                        return observerBinder;
                    }
                    return null;
                };
                Object observer = Proxy.newProxyInstance(
                        observerLoader,
                        new Class<?>[] { observerClass },
                        invocationHandler
                );
                boolean deleteRequested = invokeDeleteApplicationCache(pm, observerClass, observer, userId);
                if (deleteRequested) {
                    // Mark armed only after the timeout is posted, so a postDelayed
                    // failure still falls through to the direct-forceStop fallback.
                    handler.postDelayed(observerTimeout, OBSERVER_TIMEOUT_MS);
                    observerArmed = true;
                    String armedMsg = "Armed IPackageDataObserver for deleteApplicationCacheFilesAsUser; "
                            + "waiting for onRemoveCompleted (timeout " + OBSERVER_TIMEOUT_MS + "ms)";
                    Log.i(TAG, armedMsg);
                    module.log(Log.INFO, TAG, armedMsg);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to arm cache-clear observer; falling back to direct forceStop", t);
            module.log(Log.WARN, TAG, "Failed to arm cache-clear observer; falling back to direct forceStop", t);
        }

        if (!observerArmed) {
            // Proxy construction/invocation failed (or pm is null): keep the
            // original behaviour and force-stop com.miui.home immediately.
            forceStopNow.run();
        }
    }

    private static boolean invokeDeleteApplicationCache(
            PackageManager pm,
            Class<?> observerClass,
            Object observer,
            int userId
    ) throws Throwable {
        try {
            Method m = pm.getClass().getMethod(
                    "deleteApplicationCacheFilesAsUser",
                    String.class, int.class, observerClass);
            Object ret = m.invoke(pm, TARGET_PROCESS, userId, observer);
            return !Boolean.FALSE.equals(ret);
        } catch (NoSuchMethodException ignored) {
            Method m = pm.getClass().getMethod(
                    "deleteApplicationCacheFiles", String.class, observerClass);
            Object ret = m.invoke(pm, TARGET_PROCESS, observer);
            return !Boolean.FALSE.equals(ret);
        }
    }

    private static void forceStopHomePackage(
            XposedModule module,
            Context context,
            int userId,
            int lastKnownPid
    ) {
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

    private static Class<?> requireClass(String name, ClassLoader classLoader) {
        try {
            return Class.forName(name, false, classLoader);
        } catch (Throwable t) {
            throw new IllegalStateException(
                    "Required class not found: " + name
                            + " — 该 HyperOS 构建不匹配 (this HyperOS build does not match)", t);
        }
    }

    private static Field requireField(Class<?> clazz, String name) {
        try {
            Field f = clazz.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            throw new IllegalStateException(
                    "Required field not found: " + clazz.getName() + "." + name
                            + " — 该 HyperOS 构建不匹配 (this HyperOS build does not match)", t);
        }
    }

    private static Method requireMethod(Class<?> clazz, String name, Class<?>... parameterTypes) {
        try {
            return clazz.getDeclaredMethod(name, parameterTypes);
        } catch (Throwable t) {
            throw new IllegalStateException(
                    "Required method not found: " + clazz.getName() + "." + name
                            + " — 该 HyperOS 构建不匹配 (this HyperOS build does not match)", t);
        }
    }

    private static Field findFieldQuietly(Class<?> clazz, String name) {
        try {
            Field f = clazz.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            Log.i(TAG, "Optional field not found: " + clazz.getName() + "." + name + " (continuing)");
            return null;
        }
    }
}
