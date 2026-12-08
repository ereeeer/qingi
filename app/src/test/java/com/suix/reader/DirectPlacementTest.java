package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class DirectPlacementTest {
    private static final long MS = 1_000_000;
    private static DirectPlacement.Source source(int top, int bottom, long at) {
        return DirectPlacement.Source.validated(102, top, 1346, bottom,
                0, 0, 1440, 2574, 102, 1346, 952, at, at + 10 * MS);
    }

    @Test public void replayOfBlock10KeepsTheSameTranslationOnVerifiedSource() {
        // 2.27 recording diagnostics: the drawn block stalled at 707; independently
        // refreshed frames place the same original at 512 and then 304.
        long at = 84_544 * MS;
        DirectPlacement.Source first = source(512, 1464, at);
        assertNotNull(first);
        assertEquals(-195, first.correction(102, 707, 1346, 1659, at - 8 * MS, at + 11 * MS));
        DirectPlacement.Source later = source(304, 1256, at + 24 * MS);
        assertNotNull(later);
        assertTrue(later.conflicts(707, 1659, at + 40 * MS));
        assertEquals(-208, later.correction(102, 512, 1346, 1464, at, at + 40 * MS));
        assertFalse(later.conflicts(318, 1270, at + 40 * MS));
    }

    @Test public void newerCoherentGeometryAndOldSamplesStillWin() {
        long at = 1_000 * MS;
        DirectPlacement.Source measured = source(512, 1464, at);
        // A slightly newer container position that is a whole paragraph away is not
        // pulled back on this frame; the next anchor places it. Moderate overshoot is.
        assertEquals(DirectPlacement.NO_SHIFT,
                measured.correction(102, 707, 1346, 1659, at + 8 * MS, at + 15 * MS));
        assertEquals(DirectPlacement.NO_SHIFT,
                measured.correction(102, 707, 1346, 1659, at + 13 * MS, at + 16 * MS));
        // 28px ahead of a node only 8ms older is the scroll overshoot: draw on the text.
        assertEquals(-28, measured.correction(102, 540, 1346, 1492, at + 8 * MS, at + 16 * MS));
        // A one-line gap is normal motion, and a large gap must not drag the page back.
        assertEquals(DirectPlacement.NO_SHIFT,
                measured.correction(102, 522, 1346, 1474, at + 8 * MS, at + 16 * MS));
        assertEquals(DirectPlacement.NO_SHIFT,
                measured.correction(102, 707, 1346, 1659, at + 8 * MS, at + 16 * MS));
        assertEquals(DirectPlacement.NO_SHIFT,
                measured.correction(102, 707, 1346, 1659, at, at + 37 * MS));
    }

    @Test public void clippedEdgeIsUsableButNotTheViewportOrReusedRow() {
        long at = 2_000 * MS;
        DirectPlacement.Source bottom = source(0, 420, at);
        assertNotNull(bottom);
        assertEquals(-260, bottom.correction(102, -272, 1346, 680, at, at + 11 * MS));
        assertNull(source(0, 2574, at));
        assertNull(source(300, 335, at));
        assertNull(source(2600, 3552, at));
    }

    @Test public void onlyOneShortUnknownReadMayKeepAlreadySafeParagraph() {
        long at = 2_000 * MS;
        assertTrue(DirectPlacement.allowTemporaryMiss(true, 0, at, at + 16 * MS, true));
        assertFalse(DirectPlacement.allowTemporaryMiss(false, 0, at, at + 16 * MS, true));
        assertFalse(DirectPlacement.allowTemporaryMiss(true, 1, at, at + 16 * MS, true));
        assertFalse(DirectPlacement.allowTemporaryMiss(true, 0, at, at + 33 * MS, true));
        assertFalse(DirectPlacement.allowTemporaryMiss(true, 0, at, at + 16 * MS, false));
    }
}
