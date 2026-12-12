package com.suix.reader;

import android.content.SharedPreferences;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.Map;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DefaultTranslationModeTest {
    @Test public void freshInstallUsesOnlineWithoutProviderCredentials() {
        assertTrue(SettingsStore.online(prefs(Map.of())));
    }

    @Test public void existingOfflineUsersAreNotSwitchedToOnline() {
        assertFalse(SettingsStore.online(prefs(Map.of(SettingsStore.ACTIVE, true))));
        assertFalse(SettingsStore.online(prefs(Map.of(SettingsStore.ACTIVE, false))));
        assertFalse(SettingsStore.online(prefs(Map.of(SettingsStore.ONLINE, false))));
    }

    @Test public void existingOnlineChoiceIsPreserved() {
        assertTrue(SettingsStore.online(prefs(Map.of(SettingsStore.ONLINE, true, SettingsStore.ACTIVE, false))));
    }

    private static SharedPreferences prefs(Map<String, Boolean> values) {
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "contains" -> values.containsKey(args[0]);
                    case "getBoolean" -> values.getOrDefault(args[0], (Boolean) args[1]);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
