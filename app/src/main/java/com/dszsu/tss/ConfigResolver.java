package com.dszsu.tss;

import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class ConfigResolver {

    static final String KEY_DISABLE_HOOK = "disable_hook";
    static final String KEY_ENABLE_SKIP_SCREENSHOT = "enable_skip_screenshot";
    static final String KEY_FORCE_ALLOW_SCREENSHOT = "force_allow_screenshot";
    static final String KEY_DIM_BEHIND_0 = "FLAG_DIM_BEHIND_0";
    static final String KEY_SHOW_WALLPAPER = "show_wallpaper";
    static final String KEY_MAGIC_FLAGS = "magic_flags";
    static final String KEY_NOFOCUS_ONLY = "nofocus_only";
    static final String KEY_HIDE_RECENT_CARD = "hide_recent_card";
    static final String KEY_WINDOW_TITLE = "window_title";
    static final String KEY_GLOBAL_TITLE = "title";
    static final String GLOBAL_TITLE_MARKER = "$global";

    private ConfigResolver() {
    }

    static String normalizePackageName(@Nullable String packageName) {
        return packageName == null ? "" : packageName.toLowerCase(Locale.ROOT);
    }

    static String resolveConfigPackage(@Nullable String processName, @Nullable String fallbackPkg) {
        String key = (processName != null && !processName.isEmpty()) ? processName : fallbackPkg;
        if (key == null) return "";
        int idx = key.indexOf(':');
        return idx > 0 ? key.substring(0, idx) : key;
    }

    @Nullable
    static String resolveWindowTitle(@Nullable String appTitleValue, @Nullable String globalTitle) {
        if (GLOBAL_TITLE_MARKER.equals(appTitleValue)) {
            return (globalTitle != null && !globalTitle.isEmpty()) ? globalTitle : null;
        }
        if (appTitleValue != null && !appTitleValue.isEmpty()) {
            return appTitleValue;
        }
        return null;
    }

    static Set<String> resolveEnabledFeatures(Set<String> presentKeys) {
        if (presentKeys == null || presentKeys.isEmpty() || presentKeys.contains(KEY_DISABLE_HOOK)) {
            return Collections.emptySet();
        }
        Set<String> features = new HashSet<>();
        if (presentKeys.contains(KEY_ENABLE_SKIP_SCREENSHOT)) {
            features.add(KEY_ENABLE_SKIP_SCREENSHOT);
        }
        if (presentKeys.contains(KEY_FORCE_ALLOW_SCREENSHOT)) {
            features.add(KEY_FORCE_ALLOW_SCREENSHOT);
            features.remove(KEY_ENABLE_SKIP_SCREENSHOT);
        }
        if (presentKeys.contains(KEY_DIM_BEHIND_0)) features.add(KEY_DIM_BEHIND_0);
        if (presentKeys.contains(KEY_SHOW_WALLPAPER)) features.add(KEY_SHOW_WALLPAPER);
        if (presentKeys.contains(KEY_MAGIC_FLAGS)) features.add(KEY_MAGIC_FLAGS);
        if (presentKeys.contains(KEY_NOFOCUS_ONLY)) features.add(KEY_NOFOCUS_ONLY);
        if (presentKeys.contains(KEY_HIDE_RECENT_CARD)) features.add(KEY_HIDE_RECENT_CARD);
        return Collections.unmodifiableSet(features);
    }
}
