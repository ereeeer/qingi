package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class VisualAnchorTest {
    private static int texture(int x, int y) {
        long n = ((long) (x / 4) + (long) (y / 2) * 811) * 0x9E3779B97F4A7C15L;
        return ((n ^ n >>> 17 ^ n >>> 31) & 1) != 0 ? 235 : 32;
    }

    @Test public void findsKnownParagraphAfterLayoutTraceScaleDisplacement() {
        VisualAnchor.Sample ref = VisualAnchor.sample(VisualAnchorTest::texture, 20, 900, 256, 106, 880, 1309);
        assertNotNull(ref);
        VisualAnchor.Match match = VisualAnchor.find(ref, (x,y) -> texture(x, y + 570), 880, 300, 1500);
        assertNotNull(match);
        assertEquals(310, match.top());
        assertEquals(0, match.cost());
        assertEquals(1309, ref.paragraphHeight());
    }

    @Test public void rejectsBlankAndAmbiguousRepeatedText() {
        VisualAnchor.Gray blank = (x,y) -> 220;
        assertNull(VisualAnchor.sample(blank, 20, 300, 256, 106, 280, 200));
        VisualAnchor.Gray repeated = (x,y) -> texture(x, y % 140);
        VisualAnchor.Sample ref = VisualAnchor.sample(repeated, 20, 300, 256, 106, 280, 200);
        assertNotNull(ref);
        assertNull(VisualAnchor.find(ref, repeated, 280, 0, 700));
    }

    @Test public void fastDisagreementNeedsPeerAndNewScrollReleasesOldLock() {
        assertFalse(VisualAnchor.movingMatch(570, false));
        assertTrue(VisualAnchor.movingMatch(-570, true));
        assertTrue(VisualAnchor.movingMatch(24, false));
        long at = 1_000_000_000L;
        assertTrue(VisualAnchor.blocks(at, 12, 12, at + 33_000_000L, 310, 880, false));
        assertFalse(VisualAnchor.blocks(at, 12, 13, at + 33_000_000L, 310, 880, false));
        assertFalse(VisualAnchor.blocks(at, 12, 12, at + 701_000_000L, 310, 880, false));
        assertFalse(VisualAnchor.blocks(at, 12, 12, at + 8_000_000L, 310, 313, false));
        assertFalse(VisualAnchor.blocks(at, 12, 12, at + 101_000_000L, 310, 880, true));
    }
}
