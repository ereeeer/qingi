package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class StablePresentationTest {
    @Test public void rejectsRecordedJumpEvenThoughOriginalMaskDidNotMove() {
        // Frames 2152 and 2153 in the supplied Android log: the mask is
        // unchanged at y=2032; clipped translation starts at 1187 then 2036.
        int anchoredTextTop = 2036;
        assertFalse(ParagraphRhythm.nearOriginal(1187 - anchoredTextTop, 100));
        assertTrue(ParagraphRhythm.nearOriginal(-30, 100));
        assertTrue(ParagraphRhythm.nearOriginal(30, 100));
        assertFalse(ParagraphRhythm.nearOriginal(34, 100));
    }

    @Test public void fitsAgainstSourceHeightAndShortClipDoesNotUnlockLayout() {
        int variant = ReadingFrame.layoutVariant(300, 360, 290, 270, 70);
        assertEquals(1, variant);
        assertTrue(ReadingFrame.samePresentation(1_000_000_000L, 1_008_000_000L));
        assertTrue(ReadingFrame.samePresentation(1_000_000_000L, 1_080_000_000L));
        assertFalse(ReadingFrame.samePresentation(1_000_000_000L, 1_505_000_000L));
        assertFalse(ReadingFrame.samePresentation(0, 1L));
        assertEquals(0, ReadingFrame.layoutVariant(360, 360, 290, 270, 70));
        assertEquals(2, ReadingFrame.layoutVariant(270, 360, 290, 270, 70));
        assertEquals(3, ReadingFrame.layoutVariant(80, 360, 290, 270, 70));
        assertEquals(0, ReadingFrame.layoutVariant(200, 360, 0, 0, 0));
    }
}
