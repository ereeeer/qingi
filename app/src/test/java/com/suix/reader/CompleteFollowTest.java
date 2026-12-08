package com.suix.reader;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class CompleteFollowTest {
    @Test public void onlyNearbySameGroupTextWithVisibleWitnessesIsPrefetched() {
        var entries = List.of(
                new AheadReading.OrderedText("far", "a", 3, false),
                new AheadReading.OrderedText("above", "b", 3, true),
                new AheadReading.OrderedText("middle", "c", 3, false),
                new AheadReading.OrderedText("bottom", "d", 3, true),
                new AheadReading.OrderedText("next", "e", 3, false),
                new AheadReading.OrderedText("other", "e", 8, false),
                new AheadReading.OrderedText("other-visible", "d", 8, true));
        var candidates = AheadReading.fromOrder(entries);
        assertEquals(List.of("next", "far"), AheadReading.rank(candidates,3,1));
        assertEquals(List.of("far", "next"), AheadReading.rank(candidates,3,-1));
        assertTrue(AheadReading.fromOrder(entries.subList(5,7)).isEmpty());
    }

    @Test public void overlayAndNodeWitnessMustAgreeInSameCapturedFrame() {
        long t = 1_000_000_000L, later = t + 30*VisualTrail.MS;
        VisualTrail v = new VisualTrail();
        v.add(t,later,-62);
        FinalPlacement.Evidence e = new FinalPlacement.Evidence();
        e.observe(FinalPlacement.TOP,12,320,t);
        assertTrue(e.agreesInFrame(12,258,330,later,v));
        assertFalse(e.agreesInFrame(12,370,450,later,v));
        assertFalse(e.agreesInFrame(52,258,330,later,v));
        assertFalse(e.agreesInFrame(12,258,330,later+60*VisualTrail.MS,v));
        assertEquals(FinalPlacement.FAR,e.check(12,470,550,later));
        assertFalse(e.agreesInFrame(12,258,330,later,v));
    }

    @Test public void fontPaddingAloneMustNotShrinkFullTranslation() {
        assertEquals(18,ReadingFrame.inkHeight(25,4,22));
        assertEquals(0,ReadingFrame.layoutVariant(19,18,15,13,12));
        assertEquals(2,ReadingFrame.layoutVariant(14,18,15,13,12));
        assertEquals(25,ReadingFrame.inkHeight(25,4,4));
    }

    @Test public void opticalFlowNeedsTwoColumnsAndMultipleBands() {
        double[] y = {4,3.9,4.1,4.2,4,4.2,4.2,3.9,3.9,4.2,4.3,8};
        int[] bands = {5,5,6,6,9,9,10,10,17,18,18,18};
        assertEquals(Integer.valueOf(4),FlowConsensus.vertical(y,bands,12));
        assertNull(FlowConsensus.vertical(y,bands,8));
        java.util.Arrays.fill(bands,5);
        assertNull(FlowConsensus.vertical(y,bands,12));
    }
}
