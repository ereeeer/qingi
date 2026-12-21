package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class PrivacyGuardTest {
    @Test public void visiblePasswordOrSensitiveDescendantTriggersFullPageProtection() {
        assertTrue(PrivacyGuard.triggersSensitivePage(true, false, true));
        assertTrue(PrivacyGuard.triggersSensitivePage(false, true, true));
        assertFalse(PrivacyGuard.triggersSensitivePage(true, false, false));
        assertFalse(PrivacyGuard.triggersSensitivePage(false, true, false));
        assertFalse(PrivacyGuard.triggersSensitivePage(false, false, true));
    }

    @Test public void blocksSystemAndPasswordManagerPackages() {
        assertTrue(PrivacyGuard.isBlockedPackage("com.suix.reader", "com.suix.reader"));
        assertTrue(PrivacyGuard.isBlockedPackage("android", "com.suix.reader"));
        assertTrue(PrivacyGuard.isBlockedPackage("com.android.systemui", "com.suix.reader"));
        assertTrue(PrivacyGuard.isBlockedPackage("com.android.settings", "com.suix.reader"));
        assertTrue(PrivacyGuard.isBlockedPackage("com.x8bit.bitwarden", "com.suix.reader"));
        assertTrue(PrivacyGuard.isBlockedPackage("com.onepassword.android", "com.suix.reader"));
        assertTrue(PrivacyGuard.isBlockedPackage("com.google.android.apps.authenticator2", "com.suix.reader"));
        assertFalse(PrivacyGuard.isBlockedPackage("org.mozilla.firefox", "com.suix.reader"));
        assertFalse(PrivacyGuard.isBlockedPackage("com.twitter.android", "com.suix.reader"));
    }
}
