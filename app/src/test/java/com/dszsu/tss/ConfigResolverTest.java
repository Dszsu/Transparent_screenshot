package com.dszsu.tss;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class ConfigResolverTest {

    @Test
    public void normalizePackageName_handlesNullAndUppercase() {
        assertEquals("", ConfigResolver.normalizePackageName(null));
        assertEquals("com.example.app", ConfigResolver.normalizePackageName("Com.Example.APP"));
    }

    @Test
    public void resolveConfigPackage_stripsProcessSuffix() {
        assertEquals("com.example.app",
                ConfigResolver.resolveConfigPackage("com.example.app:remote", "fallback"));
        assertEquals("com.example.app",
                ConfigResolver.resolveConfigPackage("com.example.app", "fallback"));
        assertEquals("fallback",
                ConfigResolver.resolveConfigPackage(null, "fallback:sub"));
        assertEquals("",
                ConfigResolver.resolveConfigPackage(null, null));
    }

    @Test
    public void resolveWindowTitle_supportsGlobalCustomAndEmpty() {
        assertEquals("com.oplus.screenrecorder.FloatView",
                ConfigResolver.resolveWindowTitle("$global", "com.oplus.screenrecorder.FloatView"));
        assertNull(ConfigResolver.resolveWindowTitle("$global", ""));
        assertNull(ConfigResolver.resolveWindowTitle("$global", null));
        assertEquals("CustomTitle", ConfigResolver.resolveWindowTitle("CustomTitle", "GlobalTitle"));
        assertNull(ConfigResolver.resolveWindowTitle("", "GlobalTitle"));
        assertNull(ConfigResolver.resolveWindowTitle(null, "GlobalTitle"));
    }

    @Test
    public void resolveEnabledFeatures_enforcesDisableAndMutex() {
        assertTrue(ConfigResolver.resolveEnabledFeatures(Collections.emptySet()).isEmpty());

        Set<String> disabled = new HashSet<>();
        disabled.add(ConfigResolver.KEY_DISABLE_HOOK);
        disabled.add(ConfigResolver.KEY_ENABLE_SKIP_SCREENSHOT);
        disabled.add(ConfigResolver.KEY_HIDE_RECENT_CARD);
        assertTrue(ConfigResolver.resolveEnabledFeatures(disabled).isEmpty());

        Set<String> both = new HashSet<>();
        both.add(ConfigResolver.KEY_ENABLE_SKIP_SCREENSHOT);
        both.add(ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT);
        both.add(ConfigResolver.KEY_DIM_BEHIND_0);
        Set<String> resolved = ConfigResolver.resolveEnabledFeatures(both);
        assertTrue(resolved.contains(ConfigResolver.KEY_FORCE_ALLOW_SCREENSHOT));
        assertFalse(resolved.contains(ConfigResolver.KEY_ENABLE_SKIP_SCREENSHOT));
        assertTrue(resolved.contains(ConfigResolver.KEY_DIM_BEHIND_0));
    }
}
