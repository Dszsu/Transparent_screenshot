package com.dszsu.tss;

import android.annotation.SuppressLint;

import androidx.annotation.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

final class ReflectionUtils {

    private ReflectionUtils() {
    }

    static Method findMethodInHierarchy(Class<?> cls, String name, Class<?>... paramTypes)
            throws NoSuchMethodException {
        if (cls == null) throw new NullPointerException("cls must not be null");
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, paramTypes);
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(cls.getName() + "#" + name);
    }

    static Field findFieldInHierarchy(Class<?> cls, String name) throws NoSuchFieldException {
        if (cls == null) throw new NullPointerException("cls must not be null");
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(cls.getName() + "#" + name);
    }

    static boolean methodExists(Class<?> cls, String name, Class<?>... params) {
        try {
            findMethodInHierarchy(cls, name, params);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
    @Nullable
    static String getProcessNameReflective() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object at = atClass.getDeclaredMethod("currentActivityThread").invoke(null);
            return (String) atClass.getDeclaredMethod("getProcessName").invoke(at);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    static ClassLoader extractTargetClassLoader(List<XposedInterface.HookHandle> handles,
                                                String... declaringPrefixes) {
        if (handles == null) return null;
        for (XposedInterface.HookHandle handle : handles) {
            try {
                Class<?> declaring = handle.getExecutable().getDeclaringClass();
                String name = declaring.getName();
                for (String prefix : declaringPrefixes) {
                    if (name.startsWith(prefix)) {
                        ClassLoader cl = declaring.getClassLoader();
                        if (cl != null) return cl;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    static boolean canLoadFlexibleMenuManager(ClassLoader cl) {
        try {
            Class.forName("com.oplus.flexibletask.menu.FlexibleMenuManager", false, cl);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static ClassLoader resolveRuntimeClassLoader() {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) cl = MainXposedModule.class.getClassLoader();
        return cl;
    }
}
