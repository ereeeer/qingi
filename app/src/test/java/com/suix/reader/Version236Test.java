package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class Version236Test {
    @Test public void onlySlowDownAnchorsWhenMotionIsIndependentlyTracked() {
        assertEquals(34, ScanTuning.anchorInterval(8,true,false));
        assertEquals(8, ScanTuning.anchorInterval(8,true,true));
        assertEquals(8, ScanTuning.anchorInterval(8,false,false));
    }

    @Test public void expensiveWorkQuitsOnStructuralChangeAndMidScrollSupersession() {
        assertTrue(ScanTuning.scanObsolete(true,false,true,1_000L));
        assertTrue(ScanTuning.scanObsolete(false,true,false,1_000L));
        assertFalse(ScanTuning.scanObsolete(false,true,true,15_000_000L));
        assertTrue(ScanTuning.scanObsolete(false,true,true,30_000_000L));
        assertFalse(ScanTuning.scanObsolete(false,false,true,40_000_000L));
        assertEquals(190,ScanTuning.safetyScanMs(true,false));
    }

    @Test public void shortDeadlineAndCoolingMustNeverRemoveTheOnlyOnlineRoute() {
        // When an alternate route exists, cap failover; when MyMemory is the only online route, preserve lastResort.
        assertEquals(MemoryCircuit.ALTERNATE_TIMEOUT_MS, MemoryCircuit.deadline(true, 5_800));
        assertEquals(5_800, MemoryCircuit.deadline(false, 5_800));
        assertEquals(8_000, MemoryCircuit.deadline(false, OnlineTranslation.myMemoryWaitMillis(2)));
        assertEquals(5_800, MemoryCircuit.MYMEMORY_TIMEOUT_MS);
        var circuit = new MemoryCircuit();
        assertFalse(circuit.failed(1000,false));
        assertFalse(circuit.failed(1100,true));
        assertTrue(circuit.failed(1200,true));
        assertFalse(circuit.allow(1300,true));
        assertTrue(circuit.allow(1300,false));
        assertTrue(circuit.allow(17000,true));
    }

    @Test public void rendersP95AndTracksApplySeparatelyFromWorker() throws Exception {
        var diag = new DiagnosticsRecorder(16);
        diag.pipeline(DiagnosticsRecorder.Pipeline.ANCHOR_APPLY,2_000,-1,-1,-1,-1,0);
        diag.scan(DiagnosticsRecorder.Pipeline.ANCHOR_UPDATE,25_000,-1,25_000,0);
        java.io.StringWriter writer = new java.io.StringWriter();
        diag.writeReport(writer,34);
        String out = writer.toString();
        assertTrue(out.contains("pipeline=ANCHOR_APPLY"));
        assertTrue(out.contains("p95Ms="));
    }
}
