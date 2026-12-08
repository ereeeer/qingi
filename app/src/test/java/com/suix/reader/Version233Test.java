package com.suix.reader;
import org.junit.Test;
import static org.junit.Assert.*;

public class Version233Test {
    @Test public void sharedReferenceUsesSamePixelCentersAsProjection() {
        assertEquals(512,FrameSampling.rasterSize(3168,1440));
        assertEquals(233,FrameSampling.rasterSize(1440,3168));
        assertEquals(1,FrameSampling.center(0,233,64));
        assertEquals(231,FrameSampling.center(63,233,64));
        assertEquals((byte)128,FrameSampling.shade(128,128,128));
        assertTrue(FrameSampling.sameAspect(720,1584,1440,3168));
        assertTrue(FrameSampling.sameAspect(233,512,1440,3168));
        assertFalse(FrameSampling.sameAspect(1440,3090,1440,3168));
        assertFalse(FrameSampling.sameAspect(3168,1440,1440,3168));
    }
    @Test public void lateOrSameAgeReadDoesNotReplaceExistingEvidence() {
        assertTrue(ScrollFollow.renewAt(440_000_000L, 500_000_000L));
        assertFalse(ScrollFollow.renewAt(550_000_000L, 500_000_000L));
        assertFalse(ScrollFollow.renewAt(500_000_000L, 500_000_000L));
        assertFalse(ScrollFollow.renewAt(Long.MAX_VALUE, 500_000_000L));
        assertFalse(ScrollFollow.current(440_000_000L, 540_000_000L, ScrollFollow.MAX_AGE_MS));
        assertTrue(ScrollFollow.current(500_000_000L, 540_000_000L, ScrollFollow.MAX_AGE_MS));
    }
}
