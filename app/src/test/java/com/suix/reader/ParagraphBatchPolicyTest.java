package com.suix.reader;

import java.util.List;
import java.io.StringWriter;
import org.junit.Test;
import static org.junit.Assert.*;

public class ParagraphBatchPolicyTest {
    @Test public void missingLeaderRequiresAlignedNeighborsMovingTogether() {
        var old = new ScrollMath.Shift(0, 100);
        var a = new ScrollMath.Shift(0, 98);
        assertFalse(ParagraphQuery.corroborated(List.of(a), old));
        assertFalse(ParagraphQuery.corroborated(List.of(a, new ScrollMath.Shift(0, 102)), old));
        assertFalse(ParagraphQuery.corroborated(List.of(a, new ScrollMath.Shift(0, 50)), old));
        assertFalse(ParagraphQuery.corroborated(List.of(a, new ScrollMath.Shift(30, 98)), old));
        assertTrue(ParagraphQuery.corroborated(List.of(a, new ScrollMath.Shift(1, 96)), old));
        assertTrue(ParagraphQuery.corroborated(List.of(new ScrollMath.Shift(0, 165),
                new ScrollMath.Shift(0, 167)), old));
    }

    @Test public void favorSpecificSharedWordsButKeepCommonWordFallback() {
        var rows = List.of(ParagraphQuery.Signature.of(null, "The reading list"),
                ParagraphQuery.Signature.of(null, "The reading room"),
                ParagraphQuery.Signature.of(null, "The sky"));
        assertEquals(new ParagraphQuery("reading", false), ParagraphQuery.forFirst(rows));
        assertEquals(new ParagraphQuery("the", false), ParagraphQuery.forFirst(List.of(rows.get(0), rows.get(2))));
    }

    @Test public void failedIdQueriesTrySharedWordsThenBackOffUntilRecovery() {
        var rows = List.of(ParagraphQuery.Signature.of("id/body", "Shared one"),
                ParagraphQuery.Signature.of("id/body", "Shared two"));
        var policy = new ParagraphQuery.Retry();
        assertTrue(policy.select(rows, 0).byViewId());
        policy.record(false, 10);
        assertNull(policy.select(rows, 1009));
        assertEquals(new ParagraphQuery("shared", false), policy.select(rows, 1010));
        policy.record(false, 1010);
        assertNull(policy.select(rows, 3009));
        assertTrue(policy.select(rows, 3010).byViewId());
        for (int i = 0; i < 80; i++) policy.record(false, 4000);
        assertNull(policy.select(rows, 11999));
        assertNotNull(policy.select(rows, 12000));
        policy.record(true, 12000);
        assertTrue(policy.select(rows, 12001).byViewId());
    }

    @Test public void missingLeaderStillReportsVerifiedNeighbors() throws Exception {
        var recorder = new DiagnosticsRecorder(4);
        recorder.paragraphBatch(2, 13000, DiagnosticsRecorder.BatchResult.NO_LEADER);
        recorder.paragraphBatch(1, 96000, DiagnosticsRecorder.BatchResult.STALE);
        recorder.paragraphBatch(2, 9000, DiagnosticsRecorder.BatchResult.ACCEPTED);
        recorder.paragraphBatch(2, 11000, DiagnosticsRecorder.BatchResult.RECOVERED);
        var writer = new StringWriter();
        recorder.writeReport(writer, 36, 86, true, true,
                new DiagnosticsRecorder.Settings(DiagnosticsRecorder.Mode.ONLINE, "en", "zh"));
        String report = writer.toString();
        assertTrue(report.contains("paragraphBatchReads=4 usable=2 matchedNodes=4"));
        assertTrue(report.contains("batchVerifiedNodes=7"));
        assertTrue(report.contains("NO_LEADER=1"));
        assertTrue(report.contains("RECOVERED=1"));
        assertTrue(report.contains("STALE=1"));
    }
}
