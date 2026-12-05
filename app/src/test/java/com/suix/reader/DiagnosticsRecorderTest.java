package com.suix.reader;

import org.junit.Test;

import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.suix.reader.DiagnosticsRecorder.*;
import static org.junit.Assert.*;

public class DiagnosticsRecorderTest {
    @Test public void anEmptyReportStillIdentifiesTheBuildAndPermissionState() throws IOException {
        DiagnosticsRecorder recorder = new DiagnosticsRecorder(1);
        StringWriter writer = new StringWriter();
        recorder.writeReport(writer, 36, 17, false, true, new Settings(Mode.OFFLINE, "en", "zh"));
        assertTrue(writer.toString().contains("androidSdk=36 versionCode=17"));
        assertTrue(writer.toString().contains("accessibilityEnabled=false translationRequested=true"));
        assertTrue(writer.toString().contains("translationMode=OFFLINE sourceLanguage=en targetLanguage=zh"));
        assertTrue(writer.toString().contains("events=0"));
    }

    @Test public void retainsOnlyLatest1200EventsButPreservesAggregates() throws IOException {
        DiagnosticsRecorder recorder = new DiagnosticsRecorder(1200);
        for (int count = 1; count <= 1203; count++) {
            recorder.overlay(count, 0, 0, 0, 0, 0);
        }
        String report = write(recorder);
        assertTrue(report.contains("events=1200 capacity=1200 overwritten=3 contentionDropped=0"));
        String[] events = report.lines().filter(line -> line.startsWith("O|")).toArray(String[]::new);
        assertEquals(1200, events.length);
        assertTrue(events[0].contains("|rawNodeCount=4|"));
        assertTrue(events[1199].contains("|rawNodeCount=1203|"));

        recorder.window(Window.SERVICE_CONNECTED, false, 34);
        for (int count = 0; count < 1200; count++) recorder.overlay(1, 0, 0, 0, 0, 0);
        report = write(recorder);
        assertTrue(report.contains("windowCounts SERVICE_CONNECTED=1"));
        assertFalse(report.contains("eventType=SERVICE_CONNECTED"));
    }

    @Test public void bucketsRespectRefreshBudgetAndStillCountUnsampledDraws() throws IOException {
        assertEquals(0, intervalBucket(8333));
        assertEquals(1, intervalBucket(8334));
        assertEquals(1, intervalBucket(16667));
        assertEquals(2, intervalBucket(16668));
        assertEquals(3, intervalBucket(33334));
        assertEquals(4, intervalBucket(UNKNOWN));
        assertFalse(missedInterval(120, 8333));
        assertFalse(missedInterval(60, 16667));
        assertTrue(missedInterval(120, 16667));
        assertTrue(missedInterval(60, 33333));

        DiagnosticsRecorder recorder = new DiagnosticsRecorder(3);
        recorder.frame(120, 8333, 1800, 4, 1, false, false, false);
        recorder.frame(120, 16667, 5500, 4, 1, true, false, true);
        String report = write(recorder);
        assertTrue(report.contains("draws=2 slowDraws=1 maxDrawUs=5500 estimatedMissedIntervals=1 backloggedDraws=1"));
        assertTrue(report.contains("|estimatedMiss=true|allocWarning=true|layoutBacklog=true|shortDrawBurst=false"));
        assertEquals(1, report.lines().filter(line -> line.startsWith("F|")).count());
    }

    @Test public void reportsAllCategoriesAndSeparatesProviderAttemptsFromCacheSubmissions() throws IOException {
        String report = write(sampleRecorder());
        for (String category : new String[]{"F", "P", "S", "O", "T", "W"}) {
            assertTrue(category, report.lines().anyMatch(line -> line.startsWith(category + "|")));
        }
        assertTrue(report.contains("cacheHits=3 submittedSegments=4 cacheHitPct=75.0 skippedSameLangCount=2"));
        assertTrue(report.contains("engine=GOOGLE samples=1 avgMs=8.3 maxMs=8.3 OK=0 FAILED=0 THROTTLED=1"));
        assertTrue(report.contains("engine=MYMEMORY samples=1 avgMs=21.0 maxMs=21.0 OK=1"));
        assertTrue(report.contains("scrollErrorSamples=1 avgScrollErrorPx=5.0 maxScrollErrorPx=5.0"));
        assertTrue(report.contains("droppedStaleTasks=1 staleGhostEvicted=2"));
        assertTrue(report.contains("actualAnchorOffsetPx=-|errorPx=-"));
        assertTrue(report.contains("eventType=PROTECTED_WINDOW_SKIPPED|isWebNodePresent=false|androidSdk=34"));
        for (String field : new String[]{"packageName=", "url=", "account=", "device=", "apiKey=", "screenText="}) {
            assertFalse(field, report.contains(field));
        }
    }

    @Test public void blockingWriterDoesNotHoldRecordingLock() throws Exception {
        DiagnosticsRecorder recorder = new DiagnosticsRecorder(4);
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> export = executor.submit(() -> {
                recorder.writeReport(new Writer() {
                    @Override public void write(char[] buf, int start, int count) throws IOException {
                        writing.countDown();
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("Export test timed out");
                        } catch (InterruptedException failure) {
                            Thread.currentThread().interrupt();
                            throw new IOException(failure);
                        }
                    }
                    @Override public void flush() { }
                    @Override public void close() { }
                }, 34);
                return null;
            });
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            recorder.window(Window.PAUSED, false, 34);
            release.countDown();
            export.get(5, TimeUnit.SECONDS);
            assertTrue(write(recorder).contains("eventType=PAUSED"));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test public void recordsWindowLookupAndSanitizedProviderFailureDetails() throws IOException {
        DiagnosticsRecorder recorder = new DiagnosticsRecorder(3);
        recorder.scan(Pipeline.SCAN_UPDATE, 30000, 10300, 18000, 0);
        recorder.provider(Mode.ONLINE, Engine.MYMEMORY, 1, 1000, Outcome.THROTTLED, ProviderFailure.HTTP, 429);
        recorder.provider(Mode.ONLINE, Engine.GOOGLE, 1, 1000, Outcome.FAILED, ProviderFailure.DNS, 0);
        String report = write(recorder);
        assertTrue(report.contains("scanMs=18.0"));
        assertTrue(report.contains("foregroundMs=10.3"));
        assertTrue(report.contains("failureKind=HTTP|httpStatus=429"));
        assertTrue(report.contains("failureKind=DNS|httpStatus=-"));
    }

    @Test public void reportsPendingMasksAndFallbackDeadlineSeparatelyFromOnlineCompletion() throws IOException {
        DiagnosticsRecorder recorder = new DiagnosticsRecorder(4);
        recorder.providerDeadline(Mode.ONLINE, Engine.MYMEMORY, 1, 300);
        recorder.provider(Mode.ONLINE, Engine.MYMEMORY, 1, 1500000, Outcome.OK, ProviderFailure.NONE, 0);
        recorder.overlay(20, 2, 3, 0, 0, 0, 2, 1);
        recorder.window(Window.COMPENSATION_CHANGED, false, 36, -50);
        String report = write(recorder);
        assertTrue(report.contains("engine=MYMEMORY samples=1 avgMs=1500.0"));
        assertTrue(report.contains("FALLBACK_STARTED=1"));
        assertTrue(report.contains("engineLatencyMs=300.0|rateLimitedOrFailed=false|outcome=FALLBACK_STARTED"));
        assertTrue(report.contains("pendingCoverCount=2|unfitLayoutCount=1"));
        assertTrue(report.contains("androidSdk=36|compensationMs=-50"));
    }

    @Test public void summarizesMotionScansAndOnlineFallbackAfterRowsAreOverwritten() throws IOException {
        DiagnosticsRecorder recorder = new DiagnosticsRecorder(1);
        recorder.scan(Pipeline.MOTION_SCAN_UPDATE, 65000, 1000, 63000, 0);
        recorder.scrollGeometry(1, 2, -2, 0, 150, 0, 0);
        recorder.modelDownload(ModelEvent.STARTED, Engine.MLKIT_OFFLINE, ModelStage.NONE, 0, 0);
        recorder.modelDownload(ModelEvent.TIMEOUT, Engine.MLKIT_OFFLINE, ModelStage.NONE, 4, 120_000);
        recorder.provider(Mode.ONLINE, Engine.MYMEMORY, 1, 10000, Outcome.CANCELLED, ProviderFailure.NONE, 0);
        recorder.provider(Mode.ONLINE, Engine.MYMEMORY, 1, 10000, Outcome.FAILED, ProviderFailure.HTTP, 503);
        recorder.translation(Mode.ONLINE, 1, 0, 0, Engine.MLKIT_OFFLINE, 80000, Outcome.OK, false);
        recorder.translation(Mode.OFFLINE, 1, 0, 0, Engine.MLKIT_OFFLINE, 90000, Outcome.OK, false);
        String report = write(recorder);
        assertTrue(report.contains("pipeline=MOTION_SCAN_UPDATE samples=1"));
        assertTrue(report.contains("scrollSnapshotFallbacks=1"));
        assertTrue(report.contains("offlineModelDownloads STARTED=1 READY=0 FAILED=0 TIMEOUT=1"));
        assertTrue(report.contains("engineMode=ONLINE engine=MLKIT_OFFLINE OK=1"));
        assertTrue(report.contains("engineMode=OFFLINE engine=MLKIT_OFFLINE OK=1"));
        assertTrue(report.contains("providerFailure=MYMEMORY kind=HTTP status=503 count=1"));
    }

    @Test public void retainsModelEngineAndBootstrapStage() throws IOException {
        DiagnosticsRecorder recorder = new DiagnosticsRecorder(1);
        recorder.modelDownload(ModelEvent.FAILED, Engine.BUNDLED_OFFLINE, ModelStage.WORKER, 0, 2000);
        assertTrue(write(recorder).contains("outcome=FAILED|errorCode=0|durationMs=2000|engine=BUNDLED_OFFLINE|stage=WORKER"));
    }

    @Test public void retainsVerticalDirectionOfBothMeasuredAndEventPositions() throws IOException {
        var recorder = new DiagnosticsRecorder(2);
        recorder.scroll(Phase.FLING, 120, 15, 0, -500, true, 0, -525, 0, true);
        recorder.scroll(Phase.FLING, 120, 15, 0, 20, false, 0, 0, 0, true);
        String report = write(recorder);
        assertTrue(report.contains("drawnYPx=-500.0|anchorYPx=-525.0"));
        assertTrue(report.contains("drawnYPx=20.0|anchorYPx=-"));
    }

    static DiagnosticsRecorder sampleRecorder() {
        DiagnosticsRecorder recorder = new DiagnosticsRecorder(1200);
        recorder.window(Window.SERVICE_CONNECTED, false, 34);
        recorder.pipeline(Pipeline.SCAN_UPDATE, 12000, 5000, UNKNOWN, UNKNOWN, UNKNOWN, 0);
        recorder.pipeline(Pipeline.SNAPSHOT_OCR, 27000, UNKNOWN, 15000, 10000, UNKNOWN, 0);
        recorder.dropped(Pipeline.STALE_LAYOUT);
        recorder.overlay(90, 15, 7, 2, 1, 1);
        recorder.translation(Mode.ONLINE, 4, 3, 0, Engine.CACHE, 400, Outcome.OK, true);
        recorder.translation(Mode.ONLINE, 0, 0, 2, Engine.NONE, UNKNOWN, Outcome.OK, false);
        recorder.translation(Mode.ONLINE, 1, 0, 0, Engine.GOOGLE, 8300, Outcome.THROTTLED, false);
        recorder.translation(Mode.ONLINE, 1, 0, 0, Engine.MYMEMORY, 21000, Outcome.OK, false);
        recorder.scroll(Phase.DRAG, 120, 15, 7, 24, true, 4, 20, 2, true);
        recorder.scroll(Phase.IDLE, 120, 15, 0, 0, false, 0, 0, 0, true);
        recorder.frame(120, 8333, 1800, 4, 1, false, false, true);
        recorder.frame(120, 16667, 5500, 4, 1, true, false, true);
        recorder.window(Window.PROTECTED_WINDOW_SKIPPED, false, 34);
        return recorder;
    }

    private static String write(DiagnosticsRecorder recorder) throws IOException {
        StringWriter writer = new StringWriter();
        recorder.writeReport(writer, 34);
        return writer.toString();
    }
}
