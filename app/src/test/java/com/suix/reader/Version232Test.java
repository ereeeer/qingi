package com.suix.reader;

import org.junit.Test;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashSet;
import static org.junit.Assert.*;

public class Version232Test {
    @Test public void singleVisibleLeafOnlyPrefetchesImmediateSiblings() {
        var nodes = List.of(new AheadReading.OrderedText("unrelated", "Aa", 2, false),
                new AheadReading.OrderedText("previous", "Bb", 2, false),
                new AheadReading.OrderedText("on screen", "Bc", 2, true),
                new AheadReading.OrderedText("next", "Bd", 2, false),
                new AheadReading.OrderedText("far", "Be", 2, false),
                new AheadReading.OrderedText("other group", "Bd", 3, false));
        var candidates = AheadReading.fromOrder(nodes);
        assertEquals(List.of("next","previous"), AheadReading.rank(candidates,2,1));
        assertEquals(List.of("previous","next"), AheadReading.rank(candidates,2,-1));
    }

    @Test public void trimOnlyOffscreenPendingRequestsAndKeepPriorQueueOrder() {
        var q = new LinkedHashSet<>(List.of("still queued", "leaving", "other queued"));
        var visible = new LinkedHashSet<>(List.of("still queued","leaving","other queued"));
        TranslationQueue.reconcileVisibleQueue(q, visible, Set.of("other queued","new", "still queued"));
        assertEquals(List.of("still queued","other queued"), List.copyOf(q));
        assertEquals(Set.of("other queued","new","still queued"), visible);
    }

    @Test public void borrowingRequiresOneBlankLinePlusRoomForAllInk() {
        assertEquals(5, ReadingFrame.borrowForFullText(24,5,30));
        assertEquals(0, ReadingFrame.borrowForFullText(24,7,30));
        assertEquals(0, ReadingFrame.borrowForFullText(24,13,60));
    }

    @Test public void doNotSlowFullTreeUnlessIndependentTrackingIsFresh() {
        assertEquals(76,ScrollFollow.treeIntervalMs(false));
        assertEquals(110,ScrollFollow.treeIntervalMs(true));
        assertEquals(8,ScrollFollow.probeIntervalMs(true,120));
    }

    @Test public void sparseLettersOnFlatPaperAreNotComplexBackground() {
        assertFalse(ReadingFrame.complexPaper(false,100,117,0.04));
        assertTrue(ReadingFrame.complexPaper(false,69,117,0.013));
        assertFalse(ReadingFrame.complexPaper(true,69,117,0.013));
    }
    @Test public void maskNeedsAReadableAmountOfAtLeastOneInkBand() {
        assertFalse(ReadingFrame.readableBand(10,40,39,100));
        assertFalse(ReadingFrame.readableBand(35,35,10,40));
        assertTrue(ReadingFrame.readableBand(10,40,20,70));
        assertTrue(ReadingFrame.readableBand(10,40,5,60));
    }
}
