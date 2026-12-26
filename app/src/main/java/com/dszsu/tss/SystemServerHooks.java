package com.dszsu.tss;

import android.annotation.SuppressLint;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.WindowManager;

import androidx.annotation.Nullable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;

final class SystemServerHooks {

    private static final String TAG = "TransScreenshot";

    private final XposedInterface xposed;
    private final Object lock = new Object();
    private final AtomicInteger cacheVersion = new AtomicInteger(0);

    private final Map<Object, Boolean> windowHideCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Set<Object> processedWindows =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<Object> processedRelayoutWindows =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<Object> systemSecureApplied =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<Object> taskSecureApplied =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Map<Object, String> appliedSurfacePackages =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Object, String> appliedTaskPackages =
            Collections.synchronizedMap(new WeakHashMap<>());

    private volatile boolean hooksInstalled = false;
    private volatile boolean systemHideEnabled = false;
    private volatile Set<String> systemHiddenPackages = Collections.emptySet();
    private int localCacheVersion = -1;
    private int txnMethodType = 0;

    private Class<?> windowStateClass;
    private Class<?> windowStateAnimatorClass;
    private Class<?> surfaceControlClass;
    @Nullable
    private Field windowStateAttrsField;
    private Method getOwningPackageMethod;
    @Nullable
    private Field layoutParamsPackageNameField;
    @Nullable
    private Method getTaskMethod;
    @Nullable
    private Method taskGetSurfaceControlMethod;
    @Nullable
    private Method scIsValidMethod;
    private Field animatorWinField;
    @Nullable
    private Field animatorSurfaceControllerField;
    @Nullable
    private Field surfaceControllerSurfaceField;
    @Nullable
    private Field windowStateScField;
    private Constructor<?> txnConstructor;
    @Nullable
    private Method txnSetSkipScreenshot;
    @Nullable
    private Method txnSetSecure;
    private Method txnApply;
    private Method txnClose;

    SystemServerHooks(XposedInterface xposed) {
        this.xposed = xposed;
    }

    void loadHiddenPackages(SharedPreferences prefs) {
        if (!prefs.contains("packages")) {
            systemHideEnabled = false;
            systemHiddenPackages = Collections.emptySet();
            return;
        }
        Set<String> raw = prefs.getStringSet("packages", Collections.emptySet());
        Set<String> lower = new HashSet<>(raw.size() * 2);
        for (String p : raw) {
            if (p != null && !p.isEmpty()) lower.add(p.toLowerCase(Locale.ROOT));
        }
        systemHiddenPackages = Collections.unmodifiableSet(lower);
        systemHideEnabled = true;
    }

    void onPackagesUpdated(SharedPreferences prefs) {
        loadHiddenPackages(prefs);
        cacheVersion.incrementAndGet();
        int reverted = revertRemovedPackageSurfaces();
        xposed.log(Log.INFO, TAG,
                "System hide packages updated, reverted surfaces=" + reverted, null);
    }

    void revertAllAppliedSurfaces() {
        List<Object> windowSurfaces;
        synchronized (appliedSurfacePackages) {
            windowSurfaces = new ArrayList<>(appliedSurfacePackages.keySet());
            appliedSurfacePackages.clear();
        }
        for (Object sc : windowSurfaces) {
            applySkipScreenshotState(sc, false);
        }
        synchronized (appliedTaskPackages) {
            appliedTaskPackages.clear();
        }
        systemSecureApplied.clear();
        taskSecureApplied.clear();
        windowHideCache.clear();
        processedWindows.clear();
        processedRelayoutWindows.clear();
        cacheVersion.incrementAndGet();
    }

    private int revertRemovedPackageSurfaces() {
        Set<String> active = systemHideEnabled ? systemHiddenPackages : Collections.emptySet();
        List<Object> toRevert = new ArrayList<>();
        synchronized (appliedSurfacePackages) {
            java.util.Iterator<Map.Entry<Object, String>> it =
                    appliedSurfacePackages.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Object, String> e = it.next();
                String pkg = e.getValue();
                if (pkg == null || !active.contains(pkg)) {
                    toRevert.add(e.getKey());
                    it.remove();
                }
            }
        }
        for (Object sc : toRevert) {
            systemSecureApplied.remove(sc);
            applySkipScreenshotState(sc, false);
        }
        synchronized (appliedTaskPackages) {
            java.util.Iterator<Map.Entry<Object, String>> it =
                    appliedTaskPackages.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Object, String> e = it.next();
                String pkg = e.getValue();
                if (pkg == null || !active.contains(pkg)) {
                    taskSecureApplied.remove(e.getKey());
                    it.remove();
                }
            }
        }
        windowHideCache.clear();
        processedWindows.clear();
        processedRelayoutWindows.clear();
        return toRevert.size();
    }

    void install(ClassLoader cl) throws Exception {
        if (hooksInstalled) return;
        synchronized (lock) {
            if (hooksInstalled) return;

            initReflection(cl);

            installCreateSurfaceHook();
            if (ReflectionUtils.methodExists(windowStateAnimatorClass, "performShowLocked")) {
                installShowFallbackHook();
            }
            if (windowStateScField != null
                    && ReflectionUtils.methodExists(windowStateClass,
                    "prepareWindowToDisplayDuringRelayout", boolean.class)) {
                installHighVersionHook();
            }
            installDestroySurfaceHook();

            hooksInstalled = true;
            xposed.log(Log.INFO, TAG, "System hooks installed, txnType=" + txnMethodType, null);
        }
    }

    @SuppressLint("PrivateApi")
    void initReflection(ClassLoader cl) throws Exception {
        windowStateClass = Class.forName("com.android.server.wm.WindowState", false, cl);
        windowStateAnimatorClass = Class.forName(
                "com.android.server.wm.WindowStateAnimator", false, cl);

        Class<?> windowSurfaceControllerClass;
        try {
            windowSurfaceControllerClass = Class.forName(
                    "com.android.server.wm.WindowSurfaceController", false, cl);
        } catch (ClassNotFoundException e) {
            xposed.log(Log.INFO, TAG,
                    "WindowSurfaceController not found (fallback to WindowState)", null);
            windowSurfaceControllerClass = null;
        }

        surfaceControlClass = Class.forName("android.view.SurfaceControl", false, cl);
        Class<?> transactionClass = Class.forName(
                "android.view.SurfaceControl$Transaction", false, cl);
        try {
            scIsValidMethod = surfaceControlClass.getDeclaredMethod("isValid");
            scIsValidMethod.setAccessible(true);
        } catch (Throwable ignored) {
            scIsValidMethod = null;
        }

        try {
            Class<?> taskClass = Class.forName("com.android.server.wm.Task", false, cl);
            getTaskMethod = ReflectionUtils.findMethodInHierarchy(windowStateClass, "getTask");
            getTaskMethod.setAccessible(true);
            taskGetSurfaceControlMethod = ReflectionUtils.findMethodInHierarchy(
                    taskClass, "getSurfaceControl");
            taskGetSurfaceControlMethod.setAccessible(true);
        } catch (Throwable t) {
            xposed.log(Log.WARN, TAG, "Task reflection failed: " + t.getMessage(), null);
            getTaskMethod = null;
            taskGetSurfaceControlMethod = null;
        }

        try {
            getOwningPackageMethod = ReflectionUtils.findMethodInHierarchy(
                    windowStateClass, "getOwningPackage");
            getOwningPackageMethod.setAccessible(true);
        } catch (Throwable ignored) {
            getOwningPackageMethod = null;
        }

        animatorWinField = ReflectionUtils.findFieldInHierarchy(windowStateAnimatorClass, "mWin");
        animatorWinField.setAccessible(true);

        try {
            animatorSurfaceControllerField = ReflectionUtils.findFieldInHierarchy(
                    windowStateAnimatorClass, "mSurfaceController");
            animatorSurfaceControllerField.setAccessible(true);
        } catch (NoSuchFieldException e) {
            xposed.log(Log.INFO, TAG,
                    "mSurfaceController not found in WindowStateAnimator (fallback to WindowState)",
                    null);
            animatorSurfaceControllerField = null;
        }

        if (windowSurfaceControllerClass != null) {
            try {
                surfaceControllerSurfaceField = ReflectionUtils.findFieldInHierarchy(
                        windowSurfaceControllerClass, "mSurfaceControl");
                surfaceControllerSurfaceField.setAccessible(true);
            } catch (NoSuchFieldException e) {
                xposed.log(Log.INFO, TAG,
                        "mSurfaceControl not found in WindowSurfaceController", null);
                surfaceControllerSurfaceField = null;
            }
        } else {
            surfaceControllerSurfaceField = null;
        }

        try {
            windowStateScField = ReflectionUtils.findFieldInHierarchy(
                    windowStateClass, "mSurfaceControl");
            windowStateScField.setAccessible(true);
        } catch (Throwable ignored) {
            windowStateScField = null;
        }

        try {
            windowStateAttrsField = ReflectionUtils.findFieldInHierarchy(windowStateClass, "mAttrs");
            windowStateAttrsField.setAccessible(true);
            layoutParamsPackageNameField = WindowManager.LayoutParams.class.getField("packageName");
        } catch (Throwable t) {
            xposed.log(Log.WARN, TAG,
                    "Direct field access for package name unavailable: " + t.getMessage(), null);
            windowStateAttrsField = null;
            layoutParamsPackageNameField = null;
        }

        txnConstructor = transactionClass.getDeclaredConstructor();
        txnConstructor.setAccessible(true);
        txnApply = transactionClass.getDeclaredMethod("apply");
        txnApply.setAccessible(true);
        txnClose = transactionClass.getDeclaredMethod("close");
        txnClose.setAccessible(true);

        try {
            txnSetSkipScreenshot = transactionClass.getDeclaredMethod(
                    "setSkipScreenshot", surfaceControlClass, boolean.class);
            txnSetSkipScreenshot.setAccessible(true);
            txnMethodType = 1;
        } catch (Throwable ignored) {
        }

        try {
            txnSetSecure = transactionClass.getDeclaredMethod(
                    "setSecure", surfaceControlClass, boolean.class);
            txnSetSecure.setAccessible(true);
            if (txnMethodType == 0) txnMethodType = 2;
        } catch (Throwable ignored) {
        }

        if (txnMethodType == 0) {
            xposed.log(Log.WARN, TAG, "Neither setSkipScreenshot nor setSecure found", null);
        }
    }

    private void installCreateSurfaceHook() throws Exception {
        Method m = ReflectionUtils.findMethodInHierarchy(
                windowStateAnimatorClass, "createSurfaceLocked");
        xposed.hook(m)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    applySkipScreenshotIfNeeded(chain.getThisObject());
                    return result;
                });
    }

    private void installShowFallbackHook() throws Exception {
        Method m = ReflectionUtils.findMethodInHierarchy(
                windowStateAnimatorClass, "performShowLocked");
        xposed.hook(m)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    applySkipScreenshotIfNeeded(chain.getThisObject());
                    return result;
                });
    }

    private void installHighVersionHook() {
        try {
            Method m = ReflectionUtils.findMethodInHierarchy(windowStateClass,
                    "prepareWindowToDisplayDuringRelayout", boolean.class);
            xposed.hook(m)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object winState = chain.getThisObject();
                        String pkg = getWindowPackageIfHidden(winState);
                        if (pkg == null) return result;

                        if (!processedRelayoutWindows.add(winState)) return result;
                        try {
                            Object sc = windowStateScField != null
                                    ? windowStateScField.get(winState) : null;
                            if (sc != null) applySkipScreenshot(sc, pkg);
                        } catch (Throwable ignored) {
                        }
                        applySkipScreenshotToTask(winState, pkg);
                        return result;
                    });
        } catch (NoSuchMethodException ignored) {
        }
    }

    private void installDestroySurfaceHook() {
        try {
            Method m = ReflectionUtils.findMethodInHierarchy(
                    windowStateAnimatorClass, "destroySurfaceLocked");
            xposed.hook(m)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object animator = chain.getThisObject();
                        Object sc = null;
                        Object winState = null;
                        try {
                            if (animatorSurfaceControllerField != null) {
                                Object ctrl = animatorSurfaceControllerField.get(animator);
                                if (ctrl != null && surfaceControllerSurfaceField != null) {
                                    sc = surfaceControllerSurfaceField.get(ctrl);
                                }
                            }
                            winState = animatorWinField.get(animator);
                        } catch (Throwable ignored) {
                        }

                        Object result = chain.proceed();

                        if (sc != null) {
                            systemSecureApplied.remove(sc);
                            appliedSurfacePackages.remove(sc);
                        }
                        if (winState != null) {
                            windowHideCache.remove(winState);
                            processedWindows.remove(winState);
                            processedRelayoutWindows.remove(winState);
                        }
                        return result;
                    });
        } catch (Throwable ignored) {
        }
    }

    private void applySkipScreenshotIfNeeded(Object animator) {
        if (!systemHideEnabled || animator == null) return;
        try {
            Object winState = animatorWinField.get(animator);
            if (winState == null || !processedWindows.add(winState)) return;
            String pkg = getWindowPackageIfHidden(winState);
            if (pkg == null) return;

            if (animatorSurfaceControllerField != null) {
                Object ctrl = animatorSurfaceControllerField.get(animator);
                if (ctrl != null) {
                    Object sc = surfaceControllerSurfaceField != null
                            ? surfaceControllerSurfaceField.get(ctrl) : null;
                    if (sc == null && windowStateScField != null) {
                        sc = windowStateScField.get(winState);
                    }
                    if (sc != null) applySkipScreenshot(sc, pkg);
                }
            } else if (windowStateScField != null) {
                Object sc = windowStateScField.get(winState);
                if (sc != null) applySkipScreenshot(sc, pkg);
            }

            applySkipScreenshotToTask(winState, pkg);
        } catch (Throwable ignored) {
        }
    }

    private void applySkipScreenshotToTask(Object winState, String pkg) {
        if (getTaskMethod == null || taskGetSurfaceControlMethod == null) return;
        try {
            Object task = getTaskMethod.invoke(winState);
            if (task == null || !taskSecureApplied.add(task)) return;
            Object taskSc = taskGetSurfaceControlMethod.invoke(task);
            if (taskSc != null) {
                appliedTaskPackages.put(task, pkg);
                applySkipScreenshot(taskSc, pkg);
            }
        } catch (Throwable ignored) {
        }
    }

    private void applySkipScreenshot(Object sc, @Nullable String pkg) {
        if (txnMethodType == 0 || !systemSecureApplied.add(sc)) return;
        if (applySkipScreenshotState(sc, true)) {
            if (pkg != null) {
                appliedSurfacePackages.put(sc, pkg);
            }
        } else {
            systemSecureApplied.remove(sc);
        }
    }

    private boolean isSurfaceValid(@Nullable Object sc) {
        if (sc == null || surfaceControlClass == null || !surfaceControlClass.isInstance(sc)) {
            return false;
        }
        if (scIsValidMethod == null) return true;
        try {
            return Boolean.TRUE.equals(scIsValidMethod.invoke(sc));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean applySkipScreenshotState(Object sc, boolean skip) {
        if (txnMethodType == 0 || !isSurfaceValid(sc)) return false;
        Object txn = null;
        try {
            txn = txnConstructor.newInstance();
            if (txnMethodType == 1 && txnSetSkipScreenshot != null) {
                txnSetSkipScreenshot.invoke(txn, sc, skip);
            } else if (txnSetSecure != null) {
                txnSetSecure.invoke(txn, sc, skip);
            } else {
                return false;
            }
            txnApply.invoke(txn);
            return true;
        } catch (Throwable t) {
            if (txnMethodType == 1 && txnSetSecure != null) {
                xposed.log(Log.WARN, TAG,
                        "setSkipScreenshot failed, falling back to setSecure", null);
                txnMethodType = 2;
                try {
                    if (txn != null) {
                        txnClose.invoke(txn);
                        txn = null;
                    }
                    txn = txnConstructor.newInstance();
                    txnSetSecure.invoke(txn, sc, skip);
                    txnApply.invoke(txn);
                    return true;
                } catch (Throwable t2) {
                    xposed.log(Log.ERROR, TAG, "setSecure also failed: " + t2.getMessage(), null);
                }
            } else {
                xposed.log(Log.ERROR, TAG,
                        "applySkipScreenshotState failed: " + t.getMessage(), null);
            }
            return false;
        } finally {
            if (txn != null) {
                try {
                    txnClose.invoke(txn);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Nullable
    private String getWindowPackageIfHidden(Object winState) {
        if (!systemHideEnabled || winState == null) return null;

        int currentVersion = cacheVersion.get();
        if (localCacheVersion != currentVersion) {
            windowHideCache.clear();
            processedWindows.clear();
            processedRelayoutWindows.clear();
            localCacheVersion = currentVersion;
        }

        Boolean cached = windowHideCache.get(winState);
        if (Boolean.FALSE.equals(cached)) return null;

        String lowerPkg = resolveWindowPackage(winState);
        if (Boolean.TRUE.equals(cached)) {
            return (lowerPkg != null && systemHiddenPackages.contains(lowerPkg)) ? lowerPkg : null;
        }

        boolean hide = lowerPkg != null && systemHiddenPackages.contains(lowerPkg);
        windowHideCache.put(winState, hide);
        return hide ? lowerPkg : null;
    }

    @Nullable
    private String resolveWindowPackage(Object winState) {
        try {
            String pkg = null;
            if (windowStateAttrsField != null && layoutParamsPackageNameField != null) {
                try {
                    Object attrs = windowStateAttrsField.get(winState);
                    if (attrs != null) {
                        pkg = (String) layoutParamsPackageNameField.get(attrs);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (pkg == null && getOwningPackageMethod != null) {
                pkg = (String) getOwningPackageMethod.invoke(winState);
            }
            return pkg != null ? pkg.toLowerCase(Locale.ROOT) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
