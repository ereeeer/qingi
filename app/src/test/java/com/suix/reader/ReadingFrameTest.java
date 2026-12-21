package com.suix.reader;

import android.graphics.Rect;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReadingFrameTest {
    @Test public void recheckOnlyWhenThisDrawCutsTextInsideParagraph() {
        for (int available : new int[]{250, 175, 250}) {
            int bottom = ReadingFrame.paintBottom(100, 220, available, 160, 190);
            assertEquals(available == 175, ReadingFrame.needsLineCheck(250, 300, bottom, 215, 220));
        }
        assertFalse(ReadingFrame.needsLineCheck(250, 160, 160, 215, 220));
    }

    @Test public void screenshotLikeVisibleEnglishTailIsNotErasedByShortChineseAboveViewport() {
        // Original ends near y410, but compact Chinese previously ended near y220 above the header clip.
        int fromTop = 48, height = 172, clipTop = 254;
        assertFalse(ReadingFrame.hasVisibleTranslation(fromTop, height, clipTop, 1540));
        int tail = ReadingFrame.translationOrigin(fromTop, height, 44, 410, clipTop, 1540, true);
        assertEquals(238, tail);
        assertTrue(ReadingFrame.hasVisibleTranslation(tail, height, clipTop, 1540));
        assertEquals(410, tail + height);
    }

    @Test public void doesNotInventATailWhenTheEndIsClippedOrTheOriginalIsOcr() {
        assertEquals(48, ReadingFrame.translationOrigin(48, 172, 44, 1540, 254, 1540, true));
        assertEquals(48, ReadingFrame.translationOrigin(48, 172, 44, 1600, 254, 1540, true));
        assertEquals(48, ReadingFrame.translationOrigin(48, 172, 44, 410, 254, 1540, false));
        assertFalse(ReadingFrame.hasVisibleTranslation(48, 172, 254, 1540));
    }

    @Test public void aParagraphAwayIsNotPaintedOnTheWrongEnglish() {
        assertFalse(ReadingFrame.closeEnoughToPaint(200, 400, 48));
        assertTrue(ReadingFrame.closeEnoughToPaint(380, 400, 48));
        assertTrue(ReadingFrame.closeEnoughToPaint(400, 430, 0));
    }

    @Test public void aShortNodeCanCoverDownToTheNextParagraph() {
        assertEquals(400, ReadingFrame.extendedBottom(400, 360, 900, 180));
        assertEquals(640, ReadingFrame.extendedBottom(400, 640, 900, 180));
        assertEquals(700, ReadingFrame.extendedBottom(400, 880, 700, 180));
        assertEquals(400, ReadingFrame.extendedBottom(400, 880, 400, 180));
        assertEquals(520, ReadingFrame.extendedBottom(400, 480, 520, 180));
    }

    @Test public void aCutLineIsDroppedInsteadOfPaintingHalfAGlyph() {
        assertEquals(180, ReadingFrame.fullLineBottom(100, 40, 199));
        assertEquals(180, ReadingFrame.fullLineBottom(100, 40, 200));
        assertEquals(220, ReadingFrame.fullLineBottom(100, 40, 220));
        assertEquals(100, ReadingFrame.fullLineBottom(100, 40, 100));
    }

    @Test public void theMaskCoversTheWholeLineBoxNotOnlyTheGlyphInk() {
        Rect mask = new Rect();
        mask.left = 110;
        mask.top = 48;
        mask.right = 390;
        mask.bottom = 180;
        CoverGeometry.padToBounds(mask, 100, 40, 400, 200, 2);
        assertEquals(98, mask.left);
        assertEquals(38, mask.top);
        assertEquals(402, mask.right);
        assertEquals(202, mask.bottom);
    }

    @Test public void anAlreadyVisibleTranslationKeepsItsParagraphStart() {
        assertEquals(201, ReadingFrame.translationOrigin(201, 110, 195, 420, 254, 1540, true));
        assertEquals(484, ReadingFrame.translationOrigin(484, 200, 484, 850, 254, 1540, true));
        assertFalse(ReadingFrame.hasVisibleTranslation(200, 54, 254, 1540));
    }

    @Test public void bringsDenseChineseCloserToMeasuredOriginalPitchWithinNaturalLimits() {
        assertEquals(22, ReadingFrame.extraLineSpacing(77, 54, 144, 4));
        assertEquals(3, ReadingFrame.extraLineSpacing(77, 54, 10, 4));
        assertEquals(0, ReadingFrame.extraLineSpacing(40, 54, 144, 4));
        assertEquals(0, ReadingFrame.extraLineSpacing(77, 54, 144, 1));
        assertEquals(0, ReadingFrame.extraLineSpacing(77, 54, 0, 4));
    }
}
