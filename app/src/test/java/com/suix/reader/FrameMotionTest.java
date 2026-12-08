package com.suix.reader;

import java.util.Random;
import org.junit.Test;
import static org.junit.Assert.*;

public class FrameMotionTest {
    private static byte[] texture(int seed) {
        byte[] frame = new byte[FrameMotion.WIDTH * FrameMotion.HEIGHT];
        new Random(seed).nextBytes(frame);
        return frame;
    }

    private static byte[] move(byte[] before, int rows, int columns) {
        byte[] after = before.clone();
        for (int y = 0; y < FrameMotion.HEIGHT; y++) {
            int from = y - rows;
            if (from >= 0 && from < FrameMotion.HEIGHT) {
                System.arraycopy(before, from * FrameMotion.WIDTH, after, y * FrameMotion.WIDTH, columns);
            }
        }
        return after;
    }

    @Test public void detectsScrollingAndImmediateReversal() {
        byte[] before = texture(4);
        byte[] after = move(before, 5, FrameMotion.WIDTH);
        assertTrue(FrameMotion.scrolls(before, after));
        assertTrue(FrameMotion.scrolls(after, before));
    }

    @Test public void requiresMovementAcrossAtLeastTwoBands() {
        byte[] before = texture(8);
        assertTrue(FrameMotion.scrolls(before, move(before, -6, 30)));
        assertFalse(FrameMotion.scrolls(before, move(before, -6, 15)));
    }

    @Test public void ignoresStillFramesAndUnrelatedContent() {
        byte[] frame = texture(42);
        assertFalse(FrameMotion.scrolls(frame, frame));
        assertFalse(FrameMotion.scrolls(frame, texture(23)));
    }

    @Test public void rejectsAmbiguousRepetitions() {
        byte[] before = new byte[FrameMotion.WIDTH * FrameMotion.HEIGHT];
        for (int y = 0; y < FrameMotion.HEIGHT; y++) {
            java.util.Arrays.fill(before, y * FrameMotion.WIDTH, (y + 1) * FrameMotion.WIDTH, (byte)((y % 4) * 60));
        }
        assertFalse(FrameMotion.scrolls(before, move(before, 1, FrameMotion.WIDTH)));
    }
}
