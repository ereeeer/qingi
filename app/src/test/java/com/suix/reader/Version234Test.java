package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class Version234Test {
    @Test public void recordedFrame4214RejectsStaleNeighborWhenDirectWitnessIsFresh() {
        // Geometry from 2.32 real-device frame 4214; the renderer reason timestamps
        // weren't logged in that build, so exercise explicit alternative ages.
        assertTrue(ScrollCollision.withhold(102,1242,1346,2574, 102,662,1346,1614,
                1_000_000_000L,1_022_000_000L,1_030_000_000L));
        assertFalse(ScrollCollision.withhold(102,1242,1346,2574, 102,662,1346,1614,
                1_020_000_000L,1_022_000_000L,1_030_000_000L));
        assertFalse(ScrollCollision.withhold(102,1242,1346,2574, 102,662,1346,1614,
                1_000_000_000L,1_022_000_000L,1_070_000_000L));
    }

    @Test public void ordinaryLineOverlapAndAdjacentColumnRemainAllowed() {
        assertFalse(ScrollCollision.withhold(100,60,850,105,100,103,850,149,
                1_000_000_000L,1_022_000_000L,1_030_000_000L));
        assertFalse(ScrollCollision.withhold(100,60,500,156,498,63,850,160,
                1_000_000_000L,1_022_000_000L,1_030_000_000L));
    }

    @Test public void unreadRowsGetOnePromptTurnWithoutHoldingObsoleteRequests() {
        AnchorUrgency<String> q=new AnchorUrgency<>();
        q.offer("earlier",1000);
        q.offer("second",1001);
        q.offer("earlier",1005);
        assertEquals("earlier",q.take(1016));
        q.offer("earlier",1017);
        assertEquals("second",q.take(1024));
        assertNull(q.take(1140));
        q.offer("old page",1140);
        q.clear();
        assertNull(q.take(1141));
    }
}
