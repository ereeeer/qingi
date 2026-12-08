package com.suix.reader;

import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.*;

public class AheadReadingTest {
    @Test public void prefetchesOnlyOffscreenParagraphsAndReordersOnReversal() {
        assertNull(AheadReading.candidate("visible", 7, 450, 560, 100, 500));
        AheadReading.Candidate later = AheadReading.candidate("later", 7, 515, 650, 100, 500);
        AheadReading.Candidate earlier = AheadReading.candidate("earlier", 7, 65, 98, 100, 500);
        AheadReading.Candidate unrelated = AheadReading.candidate("other", 9, 500, 600, 100, 500);
        assertEquals(Arrays.asList("later", "earlier", "other"), AheadReading.rank(Arrays.asList(earlier, unrelated, later), 7, 1));
        assertEquals(Arrays.asList("earlier", "later", "other"), AheadReading.rank(Arrays.asList(later, unrelated, earlier), 7, -1));
        assertEquals(Arrays.asList("later", "earlier", "other"), AheadReading.rank(Arrays.asList(earlier, unrelated, later), 7, 0));
    }

    @Test public void capsPendingCandidatesAndLeavesCapacityForVisibleOnline() {
        List<AheadReading.Candidate> rows = new ArrayList<>();
        for (int i = 0; i < 25; i++) rows.add(new AheadReading.Candidate("text" + i, 1, 1, i));
        rows.add(0, rows.get(0));
        assertEquals(10, AheadReading.rank(rows, 1, 1).size());
        assertTrue(AheadReading.canStart(true, true, false, true, 1, false));
        assertFalse(AheadReading.canStart(true, true, false, true, 2, false));
        assertFalse(AheadReading.canStart(true, false, false, false, 1, false));
        assertTrue(AheadReading.canStart(true, true, false, false, 3, false));
        assertFalse(AheadReading.canStart(true, true, true, false, 1, false));
        assertFalse(AheadReading.canStart(true, true, false, true, 0, true));
    }

    @Test public void coordinateMemoryNeedsMajorityAndUsesNewestActualSample() {
        ScrollMath.Shift old = new ScrollMath.Shift(0, -248),
                next = new ScrollMath.Shift(1, -252),
                outlier = new ScrollMath.Shift(0, -700);
        List<ScrollMath.Shift> rows = Arrays.asList(old, next, outlier);
        assertEquals(next, ScrollMath.latestAgreedShift(rows, Map.of(old, 7L, next, 9L, outlier, 12L), 0));
        assertNull(ScrollMath.latestAgreedShift(rows, Map.of(old, 7L, next, 9L, outlier, 12L), 8));
        assertNull(ScrollMath.latestAgreedShift(Arrays.asList(next, outlier), Map.of(next, 9L, outlier, 12L), 0));
    }

    @Test public void allowsAnEmptyHiddenWrapperButDoesNotInventARankForAnUnlocatedLeaf() {
        assertTrue(AheadReading.exploreHidden(true, false, false, false, 1, 2));
        assertTrue(AheadReading.exploreHidden(true, true, false, true, 2, 5));
        assertFalse(AheadReading.exploreHidden(true, true, false, false, 2, 8));
        assertFalse(AheadReading.exploreHidden(false, false, false, false, 1, 3));
        assertFalse(AheadReading.exploreHidden(true, false, true, true, AheadReading.MAX_DEPTH, 9));
        assertFalse(AheadReading.exploreHidden(true, false, true, true, 1, AheadReading.MAX_SPECULATIVE_NODES));
        assertNull(AheadReading.candidate("not proven offscreen", 7, 300, 390, 100, 500));
        assertEquals("child", AheadReading.candidate("child", 7, 530, 640, 100, 500).text());
    }
}
