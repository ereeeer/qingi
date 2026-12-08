package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;
import static com.suix.reader.ReadingColumn.*;

public class ReadingColumnTest {
    private static long ms(int n) { return n * 1_000_000L; }

    @Test public void widensIntoBlankButLeavesAdjacentColumnAndMarginsAlone() {
        Span original = new Span(94, 730);
        Span viewport = new Span(36, 1340);
        assertEquals(new Span(94, 980), wider(original, viewport, 0, 250));
        Span besideSecondColumn = constrainForNeighbor(original, viewport, 790, 1220, 12);
        assertEquals(new Span(94, 778), wider(original, besideSecondColumn, 0, 250));
        Span avoidBoth = constrainForNeighbor(new Span(200, 400), new Span(30, 660), 130, 190, 8);
        assertEquals(new Span(198, 400), wider(new Span(200, 400), avoidBoth, 2, 100));
    }

    @Test public void preservesSameLeftEdgeAndWidthUnderSmallScanJitter() {
        Memory memory = new Memory();
        Span lane = new Span(70, 900);
        Span initial = new Span(100, 800);
        assertEquals(initial, memory.choose(new Span(100, 700), initial, lane, true, ms(100)));
        assertEquals(initial, memory.choose(new Span(105, 704), new Span(105, 807), lane, true, ms(116)));
        assertEquals(initial, memory.choose(new Span(96, 697), new Span(96, 795), lane, true, ms(130)));
        assertTrue(memory.retained);
    }

    @Test public void realHorizontalMovesNeedConfirmationAndNeverPaintAnOldUnrelatedColumn() {
        Memory memory = new Memory();
        Span viewport = new Span(0, 1200);
        assertEquals(new Span(10, 280), memory.choose(new Span(10, 200), new Span(10, 280), viewport, false, ms(100)));
        Span jump = new Span(340, 640);
        Span source = new Span(340, 540);
        assertEquals(0, memory.choose(source, jump, viewport, true, ms(116)).width());
        assertEquals(0, memory.choose(source, jump, viewport, true, ms(148)).width());
        assertEquals(jump, memory.choose(source, jump, viewport, true, ms(180)));
        Span neighborMovesIn = new Span(320, 555);
        Span shortened = wider(source, neighborMovesIn, 0, 100);
        assertEquals(shortened, memory.choose(source, shortened, neighborMovesIn, true, ms(187)));
    }
}
