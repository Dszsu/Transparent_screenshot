package com.dszsu.tss;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;

import androidx.annotation.NonNull;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

public class MainXposedModule extends XposedModule {

    private static final String TAG = "TransScreenshot";
    private static final String SYSTEM_HIDE_GROUP = "system_hide";
    private static final String SYSTEM_UI_ENHANCEMENT_KEY = "system_ui_enhancement_enabled";
    private static final String SYSTEM_UI_PACKAGE = "com.android.systemui";

    private static volatile boolean sIsSystemServer = false;
    private static volatile boolean sIsSystemUi = false;
    private static volatile String sProcessName;

    private final AppHooks appHooks = new AppHooks(this);
    private final SystemServerHooks systemServerHooks = new SystemServerHooks(this);
    private final OplusSystemUiHooks systemUiHooks = new OplusSystemUiHooks(this, appHooks);

    private final Map<String, SharedPreferences> appPrefs = new ConcurrentHashMap<>();
    private final Map<String, SharedPreferences.OnSharedPreferenceChangeListener> appPrefsListeners =
            new ConcurrentHashMap<>();
    private volatile SharedPreferences globalPrefsRef;
    private SharedPreferences.OnSharedPreferenceChangeListener globalPrefsListener;
    private volatile SharedPreferences systemPrefsRef;
    private volatile String currentConfigPackage;
    private volatile ClassLoader systemUiClassLoader;

    private final SharedPreferences.OnSharedPreferenceChangeListener systemPrefsListener =
            (prefs, key) -> {
                if ("packages".equals(key) && sIsSystemServer) {
                    systemServerHooks.onPackagesUpdated(prefs);
                } else if (SYSTEM_UI_ENHANCEMENT_KEY.equals(key) && sIsSystemUi) {
                    boolean enabled = prefs.contains(SYSTEM_UI_ENHANCEMENT_KEY);
                    systemUiHooks.setEnabled(enabled, true);
                    ClassLoader cl = systemUiClassLoader;
                    if (enabled && cl != null) {
                        systemUiHooks.installIfNeeded(cl);
                    }
                    log(Log.INFO, TAG, "Oplus enhancement toggled (SystemUI): " + enabled);
                }
            };

    @Override
    public void onSystemServerStarting(
            @NonNull XposedModuleInterface.SystemServerStartingParam param) {
        super.onSystemServerStarting(param);
        sIsSystemServer = true;
        try {
            initSystemPrefs();
            systemServerHooks.install(param.getClassLoader());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to init system hooks: " + t);
        }
    }

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        if (SYSTEM_UI_PACKAGE.equals(param.getPackageName())) {
            sIsSystemUi = true;
            systemUiClassLoader = param.getClassLoader();
            initSystemUiPrefs();
            systemUiHooks.installIfNeeded(param.getClassLoader());
            return;
        }

        String configPackage = ConfigResolver.resolveConfigPackage(
                getProcessName(), param.getPackageName());
        loadConfig(configPackage);
        appHooks.installAll(param.getClassLoader());
    }

    @Override
    public boolean onHotReloading(@NonNull HotReloadingParam param) {
        if (sIsSystemServer || sIsSystemUi) {
            unregisterSystemPrefsListener();
        } else {
            unregisterAppPrefsListeners();
        }
        log(Log.INFO, TAG, "Hot reload accepted (systemServer=" + sIsSystemServer
                + ", systemUi=" + sIsSystemUi + ")");
        return true;
    }

    @Override
    public void onHotReloaded(@NonNull HotReloadedParam param) {
        Bundle reloadExtras = param.getExtras();
        boolean uninstallOnly = reloadExtras != null
                && reloadExtras.getBoolean("uninstall_hook", false);

        if (param.isSystemServer()) {
            handleSystemServerHotReload(param, uninstallOnly);
            return;
        }

        if (SYSTEM_UI_PACKAGE.equals(param.getProcessName())) {
            handleSystemUiHotReload(param, uninstallOnly);
            return;
        }

        handleAppHotReload(param, uninstallOnly);
    }

    private void handleSystemServerHotReload(HotReloadedParam param, boolean uninstallOnly) {
        if (uninstallOnly) {
            systemServerHooks.revertAllAppliedSurfaces();
            super.onHotReloaded(param);
            log(Log.INFO, TAG, "Hot reloaded system_server: uninstall only, hooks removed");
            return;
        }

        ClassLoader cl = ReflectionUtils.extractTargetClassLoader(
                param.getOldHookHandles(), "com.android.server.");
        if (cl == null) {
            log(Log.ERROR, TAG,
                    "Hot reload system_server: classloader not found, keep old hooks");
            return;
        }
        try {
            initSystemPrefs();
            systemServerHooks.initReflection(cl);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Hot reload system_server: init failed, keep old hooks: " + t);
            return;
        }
        super.onHotReloaded(param);
        try {
            systemServerHooks.install(cl);
            log(Log.INFO, TAG, "Hot reloaded system_server: system hooks reinstalled");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Hot reload system_server: reinstall failed: " + t);
        }
    }

    private void handleSystemUiHotReload(HotReloadedParam param, boolean uninstallOnly) {
        if (uninstallOnly) {
            super.onHotReloaded(param);
            log(Log.INFO, TAG, "Hot reloaded SystemUI: uninstall only, hooks removed");
            return;
        }
        initSystemUiPrefs();
        if (!systemUiHooks.isEnabled()) {
            super.onHotReloaded(param);
            log(Log.INFO, TAG, "Hot reloaded SystemUI: enhancement disabled, hooks removed");
            return;
        }
        ClassLoader cl = ReflectionUtils.extractTargetClassLoader(
                param.getOldHookHandles(), "com.oplus.", "com.android.systemui.");
        if (cl == null || !ReflectionUtils.canLoadFlexibleMenuManager(cl)) {
            log(Log.ERROR, TAG,
                    "Hot reload SystemUI: target classloader unusable, keep old hooks");
            return;
        }
        try {
            appHooks.initReflection(cl);
        } catch (Throwable t) {
            log(Log.ERROR, TAG,
                    "Hot reload SystemUI: reflection init failed, keep old hooks: " + t);
            return;
        }
        systemUiClassLoader = cl;
        super.onHotReloaded(param);
        systemUiHooks.installIfNeeded(cl);
        log(Log.INFO, TAG, "Hot reloaded SystemUI: enhancement hooks reinstalled");
    }

    private void handleAppHotReload(HotReloadedParam param, boolean uninstallOnly) {
        String configPackage = ConfigResolver.resolveConfigPackage(
                getProcessName(), param.getProcessName());
        if (uninstallOnly) {
            super.onHotReloaded(param);
            appHooks.clearAfterUninstall();
            log(Log.INFO, TAG,
                    "Hot reloaded for " + configPackage + ": uninstall only, hooks removed");
            return;
        }

        ClassLoader cl = ReflectionUtils.resolveRuntimeClassLoader();
        try {
            appHooks.initReflection(cl);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Hot reload app: reflection init failed, keep old hooks: " + t);
            return;
        }
        loadConfig(configPackage);
        super.onHotReloaded(param);
        appHooks.reinstallAfterHotReload(cl);
        log(Log.INFO, TAG, "Hot reloaded for " + configPackage + ": app hooks reinstalled");
    }

    private void initSystemPrefs() {
        SharedPreferences sysPrefs = getRemotePreferences(SYSTEM_HIDE_GROUP);
        systemServerHooks.loadHiddenPackages(sysPrefs);
        registerSystemPrefsListener(sysPrefs);
    }

    private void initSystemUiPrefs() {
        try {
            SharedPreferences sysPrefs = getRemotePreferences(SYSTEM_HIDE_GROUP);
            systemUiHooks.setEnabled(sysPrefs.contains(SYSTEM_UI_ENHANCEMENT_KEY), false);
            registerSystemPrefsListener(sysPrefs);
        } catch (Throwable t) {
            systemUiHooks.setEnabled(false, false);
        }
    }

    private void registerSystemPrefsListener(SharedPreferences sysPrefs) {
        unregisterSystemPrefsListener();
        sysPrefs.registerOnSharedPreferenceChangeListener(systemPrefsListener);
        systemPrefsRef = sysPrefs;
    }

    private void unregisterSystemPrefsListener() {
        SharedPreferences ref = systemPrefsRef;
        if (ref != null) {
            try {
                ref.unregisterOnSharedPreferenceChangeListener(systemPrefsListener);
            } catch (Throwable ignored) {
            }
            systemPrefsRef = null;
        }
    }

    private void loadConfig(String configPackage) {
        try {
            currentConfigPackage = configPackage;
            SharedPreferences globalPrefs = getRemotePreferences("global");
            ensureGlobalPrefsListener(globalPrefs);
            SharedPreferences prefs = getRemotePreferences(
                    ConfigResolver.normalizePackageName(configPackage));

            if (prefs.contains(ConfigResolver.KEY_DISABLE_HOOK)) {
                appHooks.updateConfig(ConfigResolver.resolveEnabledFeatures(
                        Set.of(ConfigResolver.KEY_DISABLE_HOOK)), null);
                appHooks.uninstall();
                registerAppPrefsListener(configPackage, prefs);
                log(Log.INFO, TAG, "Config[" + configPackage + "] disabled by disable_hook");
                return;
            }

            Set<String> presentKeys = new HashSet<>(prefs.getAll().keySet());
            Set<String> features = ConfigResolver.resolveEnabledFeatures(presentKeys);
            String resolvedTitle = ConfigResolver.resolveWindowTitle(
                    prefs.getString(ConfigResolver.KEY_WINDOW_TITLE, null),
                    globalPrefs.getString(ConfigResolver.KEY_GLOBAL_TITLE, null));

            appHooks.updateConfig(features, resolvedTitle);
            registerAppPrefsListener(configPackage, prefs);

            if (!sIsSystemServer && !sIsSystemUi
                    && !appHooks.isInstalled() && appHooks.getHookClassLoader() != null) {
                appHooks.installAll(appHooks.getHookClassLoader());
            }

            log(Log.INFO, TAG, "Config[" + configPackage + "] features=" + features
                    + " title=" + resolvedTitle);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Config load failed [" + configPackage + "]: " + t);
        }
    }

    private void registerAppPrefsListener(String configPackage, SharedPreferences prefs) {
        String lowerPkg = configPackage.toLowerCase(Locale.ROOT);
        appPrefs.put(lowerPkg, prefs);
        if (!appPrefsListeners.containsKey(lowerPkg)) {
            SharedPreferences.OnSharedPreferenceChangeListener listener =
                    (p, key) -> loadConfig(configPackage);
            prefs.registerOnSharedPreferenceChangeListener(listener);
            appPrefsListeners.put(lowerPkg, listener);
        }
    }

    private void ensureGlobalPrefsListener(SharedPreferences globalPrefs) {
        if (globalPrefsListener == null) {
            SharedPreferences.OnSharedPreferenceChangeListener l = (p, key) -> {
                String pkg = currentConfigPackage;
                if (pkg != null) loadConfig(pkg);
            };
            globalPrefs.registerOnSharedPreferenceChangeListener(l);
            globalPrefsListener = l;
            globalPrefsRef = globalPrefs;
        }
    }

    private void unregisterAppPrefsListeners() {
        for (Map.Entry<String, SharedPreferences.OnSharedPreferenceChangeListener> e
                : appPrefsListeners.entrySet()) {
            SharedPreferences p = appPrefs.get(e.getKey());
            if (p != null) {
                try {
                    p.unregisterOnSharedPreferenceChangeListener(e.getValue());
                } catch (Throwable ignored) {
                }
            }
        }
        appPrefsListeners.clear();
        appPrefs.clear();
        SharedPreferences global = globalPrefsRef;
        SharedPreferences.OnSharedPreferenceChangeListener listener = globalPrefsListener;
        if (global != null && listener != null) {
            try {
                global.unregisterOnSharedPreferenceChangeListener(listener);
            } catch (Throwable ignored) {
            }
            globalPrefsListener = null;
            globalPrefsRef = null;
        }
    }

    private static String getProcessName() {
        String name = sProcessName;
        if (name != null) return name;
        try {
            name = Application.getProcessName();
        } catch (Throwable ignored) {
        }
        if (name == null || name.isEmpty()) {
            name = ReflectionUtils.getProcessNameReflective();
        }
        sProcessName = name;
        return name;
    }
}
