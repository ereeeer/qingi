package com.suix.reader;

import java.util.List;
import java.io.StringWriter;
import org.junit.Test;
import static org.junit.Assert.*;

public class ParagraphBatchPolicyTest {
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
        var writer = new StringWriter();
        recorder.writeReport(writer, 36, 86, true, true,
                new DiagnosticsRecorder.Settings(DiagnosticsRecorder.Mode.ONLINE, "en", "zh"));
        String report = writer.toString();
        assertTrue(report.contains("paragraphBatchReads=3 usable=1 matchedNodes=2"));
        assertTrue(report.contains("batchVerifiedNodes=5"));
        assertTrue(report.contains("NO_LEADER=1"));
        assertTrue(report.contains("STALE=1"));
    }
}
