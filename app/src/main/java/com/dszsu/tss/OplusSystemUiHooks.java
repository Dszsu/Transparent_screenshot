package com.dszsu.tss;

import android.annotation.SuppressLint;
import android.util.Log;
import android.view.WindowManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

final class OplusSystemUiHooks {

    private static final String TAG = "TransScreenshot";
    private static final String MENU_MANAGER_CLASS =
            "com.oplus.flexibletask.menu.FlexibleMenuManager";
    private static final String MENU_WINDOW_TITLE = "FlexibleTaskMenu";

    private final XposedInterface xposed;
    private final AppHooks appHooks;
    private final Object lock = new Object();
    private final Set<Object> flexibleTaskVri =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final ThreadLocal<Boolean> menuShowing = new ThreadLocal<>();

    private volatile boolean hooksInstalled = false;
    private volatile boolean enhancementEnabled = false;

    OplusSystemUiHooks(XposedInterface xposed, AppHooks appHooks) {
        this.xposed = xposed;
        this.appHooks = appHooks;
    }

    boolean isEnabled() {
        return enhancementEnabled;
    }

    void setEnabled(boolean enabled, boolean syncExisting) {
        this.enhancementEnabled = enabled;
        if (syncExisting) {
            List<Object> snapshot;
            synchronized (flexibleTaskVri) {
                snapshot = new ArrayList<>(flexibleTaskVri);
            }
            for (Object vri : snapshot) {
                appHooks.applySurfaceFlag(vri, enabled, false);
            }
        }
    }

    void installIfNeeded(ClassLoader cl) {
        if (!enhancementEnabled || hooksInstalled) return;
        synchronized (lock) {
            if (hooksInstalled) return;
            try {
                appHooks.initReflection(cl);
                installHooks(cl);
                hooksInstalled = true;
                xposed.log(Log.INFO, TAG, "Oplus SystemUI enhancement hook installed", null);
            } catch (Throwable t) {
                xposed.log(Log.ERROR, TAG, "SystemUI hook failed", t);
            }
        }
    }

    @SuppressLint("PrivateApi")
    private void installHooks(ClassLoader cl) throws Exception {
        Class<?> menuManagerClass = Class.forName(MENU_MANAGER_CLASS, false, cl);

        int getWindowParamsHooks = 0;
        for (Method m : menuManagerClass.getDeclaredMethods()) {
            if ("getWindowParams".equals(m.getName())) {
                m.setAccessible(true);
                xposed.hook(m)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            menuShowing.set(Boolean.TRUE);
                            return result;
                        });
                getWindowParamsHooks++;
            }
        }
        if (getWindowParamsHooks == 0) {
            xposed.log(Log.WARN, TAG,
                    "FlexibleMenuManager.getWindowParams not found; relying on window title",
                    null);
        }

        try {
            Method dismissMethod = menuManagerClass.getDeclaredMethod("realExeDismiss");
            dismissMethod.setAccessible(true);
            xposed.hook(dismissMethod)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            return chain.proceed();
                        } finally {
                            menuShowing.remove();
                        }
                    });
        } catch (NoSuchMethodException e) {
            xposed.log(Log.WARN, TAG, "FlexibleMenuManager.realExeDismiss not found", null);
        }

        Class<?> vriClass = cl.loadClass("android.view.ViewRootImpl");
        for (Method m : vriClass.getDeclaredMethods()) {
            final String name = m.getName();
            if (!"setView".equals(name) && !"relayoutWindow".equals(name)) continue;

            xposed.hook(m)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!enhancementEnabled) {
                            return chain.proceed();
                        }
                        Object vri = chain.getThisObject();
                        if ("setView".equals(name)) {
                            boolean isMenuWindow = Boolean.TRUE.equals(menuShowing.get())
                                    || hasMenuTitle(chain.getArgs());
                            chain.proceed();
                            if (isMenuWindow) {
                                flexibleTaskVri.add(vri);
                                appHooks.applySurfaceFlag(vri, true, true);
                                xposed.log(Log.DEBUG, TAG,
                                        "FlexibleTaskMenu skip-screenshot applied", null);
                            }
                            return null;
                        } else {
                            Object result = chain.proceed();
                            if (flexibleTaskVri.contains(vri)) {
                                appHooks.applySurfaceFlag(vri, true, true);
                            }
                            return result;
                        }
                    });
        }
    }

    private static boolean hasMenuTitle(List<Object> args) {
        for (Object arg : args) {
            if (arg instanceof WindowManager.LayoutParams) {
                CharSequence title = ((WindowManager.LayoutParams) arg).getTitle();
                return title != null && MENU_WINDOW_TITLE.contentEquals(title);
            }
        }
        return false;
    }
}
