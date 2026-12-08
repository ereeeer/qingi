package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class Version235Test {
    @Test public void startImmediatelyThenCoalesceRepeatedEmptyFrameRequests() {
        assertTrue(ShareBootstrap.due(0, 100));
        int requests = 0;
        long last = 0;
        // The reported 152 received frames had no reference. Simulate their
        // requests without requiring a single translation or OCR callback.
        for (int i=0; i<152; i++) {
            long now=100+i*30L;
            if (ShareBootstrap.due(last,now)) { requests++; last=now; }
        }
        assertEquals(11, requests);
    }
    @Test public void capturesNeverMigrateBetweenWindowsOrShareSessions() {
        assertTrue(ShareBootstrap.sameTarget(2,2,9,9,12,12));
        assertFalse(ShareBootstrap.sameTarget(2,3,9,9,12,12));
        assertFalse(ShareBootstrap.sameTarget(2,2,9,10,12,12));
        assertFalse(ShareBootstrap.sameTarget(2,2,9,9,12,13));
    }
    @Test public void referenceMayArriveJustAfterTheLastRealPictureButNotReuseAnOldPicture() {
        long ms=1_000_000L;
        assertTrue(ShareBootstrap.bufferCompatible(1080*ms,1010*ms,1100*ms));
        assertFalse(ShareBootstrap.bufferCompatible(1080*ms,800*ms,1100*ms));
        assertFalse(ShareBootstrap.bufferCompatible(1080*ms,1010*ms,1500*ms));
        assertFalse(ShareBootstrap.bufferCompatible(1080*ms,0,1100*ms));
    }
}
