package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class OriginalColumnTest {
    @Test public void screenshotLikeSingleColumnUsesTwoPeersNotAForcedNarrowWidth() {
        OriginalColumn lane = new OriginalColumn();
        lane.peer(68, 67, 848, 12);
        lane.peer(68, 69, 839, 12);
        assertEquals(839, lane.supportedRight(645, 880, 220));
        assertEquals(800, lane.supportedRight(645, 800, 220));
        assertEquals(755, lane.supportedRight(645, 880, 110));
    }

    @Test public void ignoresOtherColumnsAndRefusesOneUnconfirmedWideNeighbor() {
        OriginalColumn lane = new OriginalColumn();
        lane.peer(68, 67, 848, 12);
        lane.peer(68, 507, 880, 12);
        assertEquals(645, lane.supportedRight(645, 880, 220));
        lane.peer(68, 68, 650, 12);
        assertEquals(650, lane.supportedRight(645, 880, 220));
        assertEquals(900, lane.supportedRight(900, 950, 220));
    }

    @Test public void verifiedMultilineCanCloseMaskLeakButOcrAndShortLabelsCannot() {
        assertTrue(OriginalColumn.mayExtendMask(false, 203, 0, 470, 77));
        assertTrue(OriginalColumn.mayExtendMask(false, 40, 3, 142, 45));
        assertFalse(OriginalColumn.mayExtendMask(false, 16, 0, 58, 40));
        assertFalse(OriginalColumn.mayExtendMask(true, 203, 7, 470, 77));
    }

    @Test public void alignsVisibleGlyphTopAndBoundsAnUnrealisticInset() {
        int layoutOrigin = OriginalColumn.translationTop(678, 8, 76, 12);
        assertEquals(686, layoutOrigin + 12);
        // Do not stack the extra font inset on top of the native paragraph inset.
        assertEquals(678, OriginalColumn.translationTop(678, 0, 76, 12) + 12);
        assertEquals(724, OriginalColumn.translationTop(678, 120, 76, 9) + 9);
    }
}
