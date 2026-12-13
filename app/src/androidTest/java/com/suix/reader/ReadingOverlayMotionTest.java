package com.suix.reader;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.Choreographer;

import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Draw the real overlay on an Android bitmap, with deterministic text and node geometry. */
public class ReadingOverlayMotionTest {
    private final Instrumentation device = InstrumentationRegistry.getInstrumentation();
    private final Rect screen = new Rect(0, 0, 900, 1300);
    private final Bitmap pixels = Bitmap.createBitmap(900, 1300, Bitmap.Config.ARGB_8888);
    private final Canvas canvas = new Canvas(pixels);
    private final int[] scan = new int[700 * 340];
    private ReadingOverlay view;
    private long drawnAt;

    private <T> T nextFrame(Callable<T> work) throws Exception {
        FutureTask<T> task = new FutureTask<>(work);
        device.runOnMainSync(() -> Choreographer.getInstance().postFrameCallback(time -> task.run()));
        return task.get(10, TimeUnit.SECONDS);
    }

    private TextRegion row(int id, int offset) {
        int top = 330 + (id - 1) * 500 + offset;
        return new TextRegion(new Rect(60, top, 840, top + 170), "An English paragraph " + id,
                false, 56, ReadingOverlay.LEFT, Color.WHITE, Color.BLACK)
                .inGroup(42, screen, false).fromNode(id);
    }

    private boolean prepare() throws Exception {
        long at = SystemClock.elapsedRealtimeNanos();
        view.update(List.of(row(1, 0), row(2, 0)), screen, "zh", text -> "中文段落",
                100, false, List.of(), List.of(), List.of(), true, region -> at);
        java.lang.reflect.Field patches = ReadingOverlay.class.getDeclaredField("patches");
        patches.setAccessible(true);
        return ((List<?>) patches.get(view)).size() == 2;
    }

    private int[] draw(int offset, boolean move, boolean both) {
        if (move) {
            long at = SystemClock.elapsedRealtimeNanos();
            ArrayList<ReadingOverlay.Follow> rows = new ArrayList<>();
            rows.add(new ReadingOverlay.Follow(row(1, offset), at));
            if (both) rows.add(new ReadingOverlay.Follow(row(2, offset), at));
            assertTrue(view.movePrepared(rows, List.of(), List.of(), List.of()));
        }
        pixels.eraseColor(Color.TRANSPARENT);
        drawnAt = SystemClock.elapsedRealtimeNanos();
        view.draw(canvas);
        int[] result = {-1, -1, -1, -1};
        for (int i = 0; i < 2; i++) {
            int y = 140 + i * 500 + Math.max(0, offset);
            pixels.getPixels(scan, 0, 700, 100, y, 700, 340);
            for (int j = 0; j < scan.length; j++) {
                if (Color.alpha(scan[j]) == 0) continue;
                if (result[i * 2] < 0) result[i * 2] = y + j / 700;
                if (Color.red(scan[j]) < 100) {
                    result[i * 2 + 1] = y + j / 700;
                    break;
                }
            }
            assertTrue("missing mask", result[i * 2] >= 0);
            assertTrue("missing translated ink", result[i * 2 + 1] >= 0);
        }
        android.util.Log.i("QingiProbe", "sample=" + offset + " move=" + move + " both=" + both
                + " mask/ink=" + java.util.Arrays.toString(result) + " t=" + drawnAt / 1_000_000);
        return result;
    }

    @Test public void maskAndInkStayTogetherAcrossMissedSamplesStopsAndReversals() throws Exception {
        device.runOnMainSync(() -> {
            view = new ReadingOverlay(device.getTargetContext(), () -> {}, () -> {}, ignored -> {});
            view.layout(0, 0, screen.right, screen.bottom);
        });
        try {
            long deadline = SystemClock.uptimeMillis() + 5000;
            while (!nextFrame(this::prepare)) {
                assertTrue("waiting for layout", SystemClock.uptimeMillis() < deadline);
            }
            int[] baseline = nextFrame(() -> draw(0, true, true));
            int previous = 0;
            for (int offset : new int[]{-12, -24, -36, -48, -60, -72, -84, -96, -96, -96, -60, -24, 0, 0}) {
                boolean both = offset == previous;
                int[] current = nextFrame(() -> draw(offset, true, both));
                int actual = current[0] - baseline[0];
                assertTrue("overshoot", actual >= Math.min(offset, previous) && actual <= Math.max(offset, previous));
                assertTrue("anchor", Math.abs(actual - offset) <= ScrollMotion.MAX_REMAINDER);
                for (int i = 1; i < current.length; i++)
                    assertEquals("moving component " + i, actual, current[i] - baseline[i]);
                long started = drawnAt;
                int[] repeated;
                do {
                    repeated = nextFrame(() -> draw(offset, false, false));
                    int distance = repeated[0] - baseline[0];
                    assertTrue("within step", distance >= Math.min(actual, offset) && distance <= Math.max(actual, offset));
                    for (int i = 1; i < repeated.length; i++)
                        assertEquals("intermediate component " + i, distance, repeated[i] - baseline[i]);
                } while (drawnAt - started < 16_000_000L);
                for (int i = 0; i < repeated.length; i++)
                    assertEquals("settled component " + i, offset, repeated[i] - baseline[i]);
                previous = offset;
            }
            // Hold both layouts still, then supply only independent original
            // bounds. Both masks and both runs of ink must move exactly once.
            int[] recovered = nextFrame(() -> {
                long now = SystemClock.elapsedRealtimeNanos();
                TextRegion original = row(1, 0);
                view.observeOriginal(original, row(1, -14).bounds, screen,
                        now - 18_000_000L, now - 17_000_000L);
                view.observeOriginal(original, row(1, -44).bounds, screen,
                        now - 2_000_000L, now - 1_000_000L);
                return draw(-44, false, false);
            });
            for (int i = 0; i < recovered.length; i++)
                assertEquals("original-only recovery " + i, -44, recovered[i] - baseline[i]);
            int[] held = nextFrame(() -> draw(-44, false, false));
            assertArrayEquals(recovered, held);

            // Let the previous recovery expire. Two small steps from one
            // node should move both rows even without a new layout.
            SystemClock.sleep(60);
            int[] slow = nextFrame(() -> {
                long now = SystemClock.elapsedRealtimeNanos();
                TextRegion original = row(1, 0);
                for (int i = 0; i < 3; i++) {
                    long start = now - (34 - i * 16) * 1_000_000L;
                    view.trackOriginal(original, row(1, -44 - 2 * i).bounds, screen,
                            start, start + 1_000_000L);
                }
                return draw(-48, false, false);
            });
            for (int i = 0; i < slow.length; i++)
                assertEquals("slow drag " + i, -48, slow[i] - baseline[i]);

            SystemClock.sleep(60);
            int[] fast = nextFrame(() -> {
                long now = SystemClock.elapsedRealtimeNanos();
                view.trackOriginal(row(1, 0), row(1, 128).bounds, screen,
                        now - 24_000_000L, now - 22_000_000L);
                view.trackOriginal(row(2, 0), row(2, 170).bounds, screen,
                        now - 3_000_000L, now - 1_000_000L);
                return draw(170, false, false);
            });
            for (int i = 0; i < fast.length; i++)
                assertEquals("fast pair " + i, 170, fast[i] - baseline[i]);
            assertArrayEquals(fast, nextFrame(() -> draw(170, false, false)));

            // The layout is older than the two captured frames. A node
            // halfway through the interval should receive only half the shift.
            nextFrame(() -> draw(170, true, true));
            SystemClock.sleep(65);
            int[] optical = nextFrame(() -> {
                long now = SystemClock.elapsedRealtimeNanos();
                List<TextRegion> rows = List.of(row(1, 170), row(2, 170));
                for (TextRegion r : rows) view.observeOriginal(r, r.bounds, screen,
                        now - 17_000_000L, now - 16_000_000L);
                view.flowFrame(42, rows, now - 32_000_000L, now - 2_000_000L, -60f);
                return draw(140, false, false);
            });
            for (int i = 0; i < optical.length; i++)
                assertEquals("optical witness " + i, 140, optical[i] - baseline[i]);
            assertArrayEquals(optical, nextFrame(() -> draw(140, false, false)));
            java.io.StringWriter report = new java.io.StringWriter();
            DiagnosticsRecorder.INSTANCE.writeReport(report, android.os.Build.VERSION.SDK_INT);
            assertTrue(report.toString().contains("|overlayRect=0,0,900,1300|viewportRect=0,0,900,1300|container=42"));
            assertTrue(report.toString().contains("|targetYPx=470|drawMinusTargetPx=0"));
            assertTrue(report.toString().contains("|targetYPx=970|drawMinusTargetPx=0"));
        } finally {
            device.runOnMainSync(() -> view.release());
            pixels.recycle();
        }
    }
}
