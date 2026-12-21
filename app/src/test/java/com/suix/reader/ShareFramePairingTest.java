package com.suix.reader;
import org.junit.Test;
import static org.junit.Assert.*;
public class ShareFramePairingTest {
    private static final long MS = 1_000_000L;
    @Test public void convertsCaptureNotCallbackToElapsedTime() {
        assertEquals(2_410*MS, ShareBootstrap.screenshotTime(910, 1000, 2500*MS));
        assertEquals(0, ShareBootstrap.screenshotTime(640, 1000, 2500*MS));
        assertEquals(0, ShareBootstrap.screenshotTime(1001, 1000, 2500*MS));
    }
    @Test public void findsMatchingEarlierFrameWhenLatestDoesNotMatch() {
        var h = new ShareBootstrap.FrameHistory();
        byte[] right = {1};
        h.add(1000*MS, 4, right);
        h.add(1040*MS, 4, new byte[]{2});
        assertSame(right, h.nearestMatch(1003*MS, 1060*MS, 4, b -> b[0] == 1));
        assertNull(h.nearestMatch(1003*MS, 1060*MS, 4, b -> false));
    }
    @Test public void rejectsOldWindowAndExpiredFrames() {
        var h = new ShareBootstrap.FrameHistory();
        h.add(1000*MS, 4, new byte[]{1});
        assertNull(h.nearestMatch(1000*MS, 1060*MS, 5, b -> true));
        assertNull(h.nearestMatch(1000*MS, 1351*MS, 4, b -> true));
        h.clear();
        assertNull(h.nearestMatch(1000*MS, 1060*MS, 4, b -> true));
    }
    @Test public void triesClosestFirstAndAtMostThree() {
        var h = new ShareBootstrap.FrameHistory();
        for (int i = 0; i < 6; i++) h.add((1000+20*i)*MS, 4, new byte[]{(byte)i});
        assertArrayEquals(new byte[]{2}, h.nearestMatch(1042*MS, 1120*MS, 4, b -> true));
        int[] searched = {0};
        assertNull(h.nearestMatch(1042*MS, 1120*MS, 4, b -> { searched[0]++; return false; }));
        assertEquals(3, searched[0]);
    }
}
