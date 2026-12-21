package app.qingyi;

import android.os.*;
import android.view.Choreographer;
import app.qingyi.capture.WindowReader;
import app.qingyi.tracking.Scene;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Coalesce bursts into one in-flight read and one request for a fresh observation. */
final class ObservationLoop implements AutoCloseable {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Choreographer clock = Choreographer.getInstance();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final WindowReader reader;
    private final Consumer<Scene> accept;
    private final Choreographer.FrameCallback tick = this::tick;
    private boolean queued, busy, requested, running;
    private int epoch;
    private long movingUntil;

    ObservationLoop(WindowReader reader, Consumer<Scene> accept) {
        this.reader = reader;
        this.accept = accept;
    }

    void request(boolean scrolling) {
        if (scrolling) movingUntil = SystemClock.uptimeMillis()+260;
        running = true;
        requested = true;
        if (busy) return;
        if (queued) clock.removeFrameCallback(tick);
        queued = true;
        clock.postFrameCallback(tick);
    }

    private void tick(long time) {
        queued = false;
        if (!running || busy) return;
        busy = true;
        requested = false;
        int ticket = epoch;
        worker.execute(() -> {
            Scene observed;
            try { observed = reader.read(); }
            catch (RuntimeException changed) { observed = null; }
            Scene result = observed;
            main.post(() -> {
                busy = false;
                if (running && ticket == epoch) accept.accept(result);
                if (!running || queued || busy) return;
                queued = true;
                long delay = requested || SystemClock.uptimeMillis() < movingUntil ? 0 : 850;
                clock.postFrameCallbackDelayed(tick,delay);
            });
        });
    }

    void pause() {
        epoch++;
        running = requested = queued = false;
        clock.removeFrameCallback(tick);
    }
    @Override public void close() { pause(); worker.shutdownNow(); }
}
