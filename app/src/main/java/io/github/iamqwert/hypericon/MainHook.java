package io.github.iamqwert.hypericon;

import android.util.Log;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

public final class MainHook extends XposedModule {
    static final String TAG = "HyperIconRefresh";

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if ("com.android.systemui".equals(param.getPackageName())) {
            log(Log.INFO, TAG, "Loading SystemUI hook (libxposed API " + getApiVersion() + ")");
            SystemUiHook.install(this, param.getClassLoader());
        }
    }

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        log(Log.INFO, TAG, "Loading SystemServer hook (libxposed API " + getApiVersion() + ")");
        SystemServerHook.install(this, param.getClassLoader());
    }
}
