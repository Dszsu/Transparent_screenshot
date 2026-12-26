package com.dszsu.tss;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.os.Bundle;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;

import androidx.annotation.Nullable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

final class AppHooks {

    private static final String TAG = "TransScreenshot";
    private static final int FLAG_NOT_FOCUSABLE = 0x00000008;
    private static final int FLAG_NOT_TOUCHABLE = 0x00000010;
    private static final int FLAG_NOT_TOUCH_MODAL = 0x00000020;

    private final XposedInterface xposed;
    private final Object lock = new Object();
    private final List<XposedInterface.HookHandle> hookHandles = new ArrayList<>();
    private final Map<Object, Object> appliedSecureSurface =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, Object> appliedAntiSecureSurface =
            Collections.synchronizedMap(new WeakHashMap<>());

    private volatile boolean cacheReady = false;
    private volatile boolean hooksInstalled = false;
    private volatile ClassLoader hookClassLoader;
    private volatile Set<String> enabledFeatures = Collections.emptySet();
    private volatile String windowTitle;
    private volatile long lastBlockLog = 0L;

    private volatile Field surfaceControlField;
    private volatile Class<?> scClass;
    private volatile Method scIsValid;
    private volatile Constructor<?> txnConstructor;
    private volatile Method txnSetSkipScreenshot;
    private volatile Method txnSetSkipScreenshotLegacy;
    private volatile Method txnSetSecure;
    private volatile Method txnApply;
    private volatile Method txnClose;

    AppHooks(XposedInterface xposed) {
        this.xposed = xposed;
    }

    void updateConfig(Set<String> features, @Nullable String title) {
        Set<String> prev = this.enabledFeatures;
        this.enabledFeatures = features == null ? Collections.emptySet() : features;
        this.windowTitle = title;

        boolean prevSkip = prev.contains(ConfigResolver.KEY_ENABLE_SKIP_SCREENSHOT);
        boolean prevForce = prev.contains(ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT);
        boolean nextSkip = this.enabledFeatures.contains(ConfigResolver.KEY_ENABLE_SKIP_SCREENSHOT);
        boolean nextForce = this.enabledFeatures.contains(ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT);
        if (prevSkip != nextSkip || prevForce != nextForce) {
            appliedSecureSurface.clear();
            appliedAntiSecureSurface.clear();
        }
    }

    boolean isInstalled() {
        return hooksInstalled;
    }

    @Nullable
    ClassLoader getHookClassLoader() {
        return hookClassLoader;
    }

    void installAll(ClassLoader cl) {
        if (hooksInstalled) return;
        synchronized (lock) {
            if (hooksInstalled) return;
            hookClassLoader = cl;
            try {
                initReflection(cl);
            } catch (Throwable t) {
                xposed.log(Log.ERROR, TAG, "App reflection init failed", t);
                return;
            }
            installHooks(cl);
            hooksInstalled = true;
            xposed.log(Log.INFO, TAG, "App hooks installed", null);
        }
    }

    void reinstallAfterHotReload(ClassLoader cl) {
        synchronized (lock) {
            installHooks(cl);
            hooksInstalled = true;
        }
    }

    void clearAfterUninstall() {
        synchronized (lock) {
            hookHandles.clear();
            appliedSecureSurface.clear();
            appliedAntiSecureSurface.clear();
            hooksInstalled = false;
        }
    }

    void uninstall() {
        synchronized (lock) {
            for (XposedInterface.HookHandle h : hookHandles) {
                try {
                    h.unhook();
                } catch (Throwable ignored) {
                }
            }
            hookHandles.clear();
            appliedSecureSurface.clear();
            appliedAntiSecureSurface.clear();
            hooksInstalled = false;
            xposed.log(Log.INFO, TAG, "App hooks uninstalled", null);
        }
    }

    @SuppressLint("PrivateApi")
    void initReflection(ClassLoader cl) throws Exception {
        if (cacheReady) return;
        synchronized (lock) {
            if (cacheReady) return;

            Class<?> vriClass = Class.forName("android.view.ViewRootImpl", false, cl);
            for (String name : new String[]{
                    "mSurfaceControl", "mSurface", "mLeash", "mSurfaceControlLocked"}) {
                try {
                    Field f = vriClass.getDeclaredField(name);
                    f.setAccessible(true);
                    surfaceControlField = f;
                    xposed.log(Log.DEBUG, TAG, "VRI SC field: " + name, null);
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (surfaceControlField == null) {
                xposed.log(Log.WARN, TAG, "No SurfaceControl field found in ViewRootImpl", null);
            }

            scClass = Class.forName("android.view.SurfaceControl", false, cl);
            scIsValid = scClass.getDeclaredMethod("isValid");
            scIsValid.setAccessible(true);

            Class<?> txnClass = Class.forName("android.view.SurfaceControl$Transaction", false, cl);
            txnConstructor = txnClass.getDeclaredConstructor();
            txnConstructor.setAccessible(true);
            txnApply = txnClass.getDeclaredMethod("apply");
            txnApply.setAccessible(true);
            txnClose = txnClass.getDeclaredMethod("close");
            txnClose.setAccessible(true);

            try {
                txnSetSkipScreenshot = txnClass.getDeclaredMethod(
                        "setSkipScreenshot", scClass, boolean.class);
                txnSetSkipScreenshot.setAccessible(true);
            } catch (Throwable ignored) {
            }
            try {
                txnSetSkipScreenshotLegacy = txnClass.getDeclaredMethod(
                        "setSkipScreenshot", boolean.class);
                txnSetSkipScreenshotLegacy.setAccessible(true);
            } catch (Throwable ignored) {
            }
            try {
                txnSetSecure = txnClass.getDeclaredMethod("setSecure", scClass, boolean.class);
                txnSetSecure.setAccessible(true);
            } catch (Throwable ignored) {
            }

            cacheReady = true;
        }
    }

    private void installHooks(ClassLoader cl) {
        try {
            installWindowManagerHook(cl);
        } catch (Throwable t) {
            xposed.log(Log.ERROR, TAG, "WindowManager hook install failed", t);
        }
        try {
            installAntiScreenshotHook(cl);
        } catch (Throwable t) {
            xposed.log(Log.ERROR, TAG, "AntiScreenshot hook install failed", t);
        }
        try {
            installForceScreenshotHook();
        } catch (Throwable t) {
            xposed.log(Log.ERROR, TAG, "ForceScreenshot hook install failed", t);
        }
        try {
            installHideRecentsHook();
        } catch (Throwable t) {
            xposed.log(Log.ERROR, TAG, "HideRecents hook install failed", t);
        }
    }

    @SuppressLint("PrivateApi")
    private void installWindowManagerHook(ClassLoader cl) throws Exception {
        Class<?> wmg = Class.forName("android.view.WindowManagerGlobal", false, cl);
        for (Method method : wmg.getDeclaredMethods()) {
            String name = method.getName();
            if (!"addView".equals(name) && !"updateViewLayout".equals(name)) continue;
            hookHandles.add(xposed.hook(method)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        for (Object arg : chain.getArgs()) {
                            if (arg instanceof WindowManager.LayoutParams) {
                                modifyLayoutParams((WindowManager.LayoutParams) arg);
                                break;
                            }
                        }
                        return chain.proceed();
                    }));
        }
    }

    @SuppressLint("WrongConstant")
    private void modifyLayoutParams(WindowManager.LayoutParams lp) {
        Set<String> features = enabledFeatures;
        if (features.contains(ConfigResolver.KEY_DIM_BEHIND_0)) {
            lp.flags &= ~WindowManager.LayoutParams.FLAG_DIM_BEHIND;
            lp.dimAmount = 0f;
        }
        if (features.contains(ConfigResolver.KEY_SHOW_WALLPAPER)) {
            lp.flags |= WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER;
        }
        if (features.contains(ConfigResolver.KEY_MAGIC_FLAGS)) {
            lp.flags |= FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_NOT_TOUCH_MODAL;
        }
        if (features.contains(ConfigResolver.KEY_NOFOCUS_ONLY)) {
            lp.flags |= FLAG_NOT_FOCUSABLE;
        }
        if (features.contains(ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT)) {
            int had = lp.flags & WindowManager.LayoutParams.FLAG_SECURE;
            lp.flags &= ~WindowManager.LayoutParams.FLAG_SECURE;
            if (had != 0) {
                xposed.log(Log.DEBUG, TAG, "LayoutParams FLAG_SECURE stripped", null);
            }
        }
        String title = windowTitle;
        if (title != null) {
            try {
                lp.setTitle(title);
            } catch (Throwable ignored) {
            }
        }
    }

    @SuppressLint("PrivateApi")
    private void installAntiScreenshotHook(ClassLoader cl) throws Exception {
        Class<?> vriClass = Class.forName("android.view.ViewRootImpl", false, cl);
        for (Method m : vriClass.getDeclaredMethods()) {
            final String name = m.getName();
            if (!"setView".equals(name) && !"relayoutWindow".equals(name)) continue;

            hookHandles.add(xposed.hook(m)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Set<String> features = enabledFeatures;
                        if (!features.contains(ConfigResolver.KEY_ENABLE_SKIP_SCREENSHOT)
                                && !features.contains(ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT)) {
                            return chain.proceed();
                        }
                        Object vri = chain.getThisObject();
                        if ("setView".equals(name)) {
                            chain.proceed();
                            applyWindowVisibility(vri, features);
                            return null;
                        } else {
                            Object result = chain.proceed();
                            applyWindowVisibility(vri, features);
                            return result;
                        }
                    }));
        }

        try {
            Class<?> txnClass = Class.forName("android.view.SurfaceControl$Transaction", false, cl);
            String[] blockedFlags = {"setSkipScreenshot", "setSecure"};
            for (final String flagName : blockedFlags) {
                for (Method m : txnClass.getDeclaredMethods()) {
                    if (!flagName.equals(m.getName())) continue;
                    Class<?>[] types = m.getParameterTypes();
                    if (types.length < 1 || types.length > 2) continue;
                    if (types[types.length - 1] != boolean.class) continue;

                    hookHandles.add(xposed.hook(m)
                            .setPriority(XposedInterface.PRIORITY_DEFAULT)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                if (!enabledFeatures.contains(
                                        ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT)) {
                                    return chain.proceed();
                                }
                                List<Object> args = chain.getArgs();
                                if (!args.isEmpty()
                                        && args.get(args.size() - 1) instanceof Boolean
                                        && Boolean.TRUE.equals(args.get(args.size() - 1))) {
                                    long now = System.currentTimeMillis();
                                    if (now - lastBlockLog > 3000L) {
                                        lastBlockLog = now;
                                        xposed.log(Log.DEBUG, TAG,
                                                flagName + "(true) blocked (skip apply)", null);
                                    }
                                    return chain.getThisObject();
                                }
                                return chain.proceed();
                            }));
                }
            }
        } catch (Throwable t) {
            xposed.log(Log.DEBUG, TAG, "anti-screenshot flag blocker hook failed", t);
        }
    }

    private void applyWindowVisibility(Object vri, Set<String> features) {
        if (features.contains(ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT)) {
            applySurfaceFlag(vri, false, true);
        } else if (features.contains(ConfigResolver.KEY_ENABLE_SKIP_SCREENSHOT)) {
            applySurfaceFlag(vri, true, true);
        }
    }

    void applySurfaceFlag(Object vri, boolean skip, boolean useCache) {
        if (!cacheReady) return;
        Object sc = getValidSurface(vri);
        if (sc == null) {
            if (!skip) {
                xposed.log(Log.DEBUG, TAG, "applyAntiSecure: no valid surface yet", null);
            }
            return;
        }

        Map<Object, Object> cache = skip ? appliedSecureSurface : appliedAntiSecureSurface;
        if (useCache && sc == cache.get(vri)) return;

        Object txn = null;
        try {
            txn = txnConstructor.newInstance();
            boolean applied = false;

            Method mSkip = txnSetSkipScreenshot;
            if (mSkip != null) {
                try {
                    mSkip.invoke(txn, sc, skip);
                    applied = true;
                } catch (Throwable ignored) {
                }
            }
            if (!applied) {
                Method mLegacy = txnSetSkipScreenshotLegacy;
                if (mLegacy != null) {
                    try {
                        mLegacy.invoke(txn, skip);
                        applied = true;
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (!applied) {
                Method mSecure = txnSetSecure;
                if (mSecure != null) {
                    try {
                        mSecure.invoke(txn, sc, skip);
                        applied = true;
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (applied) {
                txnApply.invoke(txn);
                if (useCache) {
                    cache.put(vri, sc);
                }
                if (!skip) {
                    xposed.log(Log.DEBUG, TAG,
                            "force allow screenshot: skipScreenshot cleared", null);
                }
            }
        } catch (Throwable t) {
            xposed.log(Log.DEBUG, TAG, "applySurfaceFlag failed (skip=" + skip + ")", t);
        } finally {
            if (txn != null) {
                try {
                    txnClose.invoke(txn);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void installForceScreenshotHook() throws Exception {
        Method setFlags = Window.class.getDeclaredMethod("setFlags", int.class, int.class);
        hookHandles.add(xposed.hook(setFlags)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!enabledFeatures.contains(ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT)) {
                        return chain.proceed();
                    }
                    Object[] args = {chain.getArg(0), chain.getArg(1)};
                    if (args[0] instanceof Integer
                            && (((Integer) args[0]) & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                        args[0] = (Integer) args[0] & ~WindowManager.LayoutParams.FLAG_SECURE;
                        xposed.log(Log.DEBUG, TAG, "Window.setFlags FLAG_SECURE stripped", null);
                    }
                    return chain.proceed(args);
                }));

        try {
            Method setSecure = android.view.SurfaceView.class.getDeclaredMethod(
                    "setSecure", boolean.class);
            hookHandles.add(xposed.hook(setSecure)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!enabledFeatures.contains(ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT)) {
                            return chain.proceed();
                        }
                        return chain.proceed(new Object[]{false});
                    }));
        } catch (NoSuchMethodException ignored) {
        }
    }

    private void installHideRecentsHook() throws Exception {
        hookHandles.add(xposed.hook(Activity.class.getDeclaredMethod("onCreate", Bundle.class))
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    chain.proceed();
                    Activity act = (Activity) chain.getThisObject();
                    if (!enabledFeatures.contains(ConfigResolver.KEY_HIDE_RECENT_CARD)) return null;
                    try {
                        ActivityManager am = (ActivityManager)
                                act.getSystemService(Activity.ACTIVITY_SERVICE);
                        if (am == null) return null;
                        int myTaskId = act.getTaskId();
                        for (ActivityManager.AppTask task : am.getAppTasks()) {
                            ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                            if (info != null && info.taskId == myTaskId) {
                                task.setExcludeFromRecents(true);
                                break;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return null;
                }));
    }

    @Nullable
    private Object getValidSurface(Object vri) {
        Field f = surfaceControlField;
        Class<?> cls = scClass;
        Method isValid = scIsValid;
        if (f == null || cls == null || isValid == null) return null;
        try {
            Object sc = f.get(vri);
            if (sc != null && cls.isInstance(sc) && Boolean.TRUE.equals(isValid.invoke(sc))) {
                return sc;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
