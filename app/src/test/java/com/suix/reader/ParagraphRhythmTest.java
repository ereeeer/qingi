package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class ParagraphRhythmTest {
    @Test public void screenshotExampleUsesOneBlankLineAfterEachTranslatedParagraph() {
        int firstBottom = 379, pitch = 72;
        int offsetA = ParagraphRhythm.oneLineOffset(firstBottom, pitch, 597, 1004, 253, 1650, 0);
        assertEquals(-146, offsetA);
        assertEquals(72, 597 + offsetA - firstBottom);
        int secondBottom = 1004 + offsetA;
        int offsetB = ParagraphRhythm.oneLineOffset(secondBottom, pitch, 1345, 1607, 253, 1650, 0);
        assertEquals(-415, offsetB);
        assertEquals(72, 1345 + offsetB - secondBottom);
    }

    @Test public void bottomAnchorsTheWholeCompactRunWithoutChangingItsGap() {
        // Approximate pixel positions from the supplied pair of screenshots.
        int topA = 371, endA = 629, topB = 703, endB = 1037;
        int shift = ParagraphRhythm.bottomOffset(1043, endB, 1445, 6, 1670, 74);
        assertEquals(402, shift);
        assertEquals(1439, endB + shift);
        assertEquals(74, (topB + shift) - (endA + shift));
        assertEquals(773, topA + shift);
    }

    @Test public void doesNotAnchorToViewportEdgeOrForceAlreadyFittedTextLower() {
        assertEquals(0, ParagraphRhythm.bottomOffset(1043, 1037, 1670, 6, 1670, 74));
        assertEquals(0, ParagraphRhythm.bottomOffset(1043, 1037, 1668, 6, 1670, 74));
        assertEquals(0, ParagraphRhythm.bottomOffset(1443, 1437, 1445, 6, 1670, 74));
        assertEquals(0, ParagraphRhythm.bottomOffset(1450, 1444, 1445, 6, 1670, 74));
    }

    @Test public void onlyAlignedLanesAndSafeViewportCanBeCombined() {
        assertTrue(ParagraphRhythm.sameLane(69, 854, 72, 847, 18));
        assertFalse(ParagraphRhythm.sameLane(69, 854, 493, 908, 18));
        assertFalse(ParagraphRhythm.sameLane(70, 65, 70, 102, 18));
        assertEquals(ParagraphRhythm.SEPARATE,
                ParagraphRhythm.oneLineOffset(140, 72, 500, 700, 253, 1650, 0));
        assertEquals(ParagraphRhythm.SEPARATE,
                ParagraphRhythm.oneLineOffset(1400, 72, 1450, 1650, 253, 1650, 27));
        assertEquals(20, ParagraphRhythm.oneLineOffset(480, 60, 520, 530, 253, 1650, 25));
    }

    @Test public void holdsRememberedSpacingOnlyWhileItsPredecessorIsActuallyOffscreen() {
        assertTrue(ParagraphRhythm.canRetain(-146, -170, 400, 405, 815, 410, 410, 253, 1650, 10));
        assertFalse(ParagraphRhythm.canRetain(-146, -170, 480, 485, 895, 410, 410, 253, 1650, 10));
        assertFalse(ParagraphRhythm.canRetain(-146, -170, 400, 405, 815, 411, 410, 253, 1650, 10));
        assertFalse(ParagraphRhythm.canRetain(-680, -170, 400, 405, 815, 410, 410, 253, 1650, 10));
    }

    @Test public void aBlockedParagraphJumpEasesBackInsteadOfSnapping() {
        assertEquals(8, ParagraphRhythm.easedShift(20, ParagraphRhythm.SEPARATE, 12));
        assertEquals(0, ParagraphRhythm.easedShift(8, 0, 12));
        assertEquals(6, ParagraphRhythm.easedShift(0, 6, 12));
        assertEquals(-4, ParagraphRhythm.easedShift(0, -30, 4));
        assertEquals(0, ParagraphRhythm.weldedOffset(true, 18, 12, 8));
        assertEquals(8, ParagraphRhythm.weldedOffset(false, 0, 8, 12));
        assertEquals(0, ParagraphRhythm.weldedOffset(false, 6, ParagraphRhythm.SEPARATE, 12));
    }

    @Test public void collapsesEmbeddedBlankLinesWithoutChangingSingleBreaks() {
        assertEquals("一行\n下一行\n\n下一段", ParagraphRhythm.normalizeBlankLines("一行\r\n下一行\n \n\n\t\n下一段"));
        assertEquals("一行", ParagraphRhythm.normalizeBlankLines("一行"));
        assertEquals("一段\n\n二段", ParagraphRhythm.normalizeBlankLines("一段\n\n二段"));
    }
}
