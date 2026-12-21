package com.suix.reader;

import java.io.File;
import java.nio.file.Files;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ReportArchiveTest {
    @Rule public TemporaryFolder storage = new TemporaryFolder();

    @Test public void reopeningArchiveKeepsPriorProcessesAndLastCompleteCheckpoint() throws Exception {
        File dir = new File(storage.getRoot(), "reports");
        assertEquals(0, ReportArchive.list(dir).length);
        ReportArchive.write(dir, "reading-one.txt", "first");
        ReportArchive.write(dir, "reading-one.txt", "latest");
        Files.write(new File(dir, "writing.tmp").toPath(), new byte[]{1});
        assertEquals(1, ReportArchive.list(new File(dir.getPath())).length);
        ReportArchive.write(dir, "reading-two.txt", "second");
        assertEquals(2, ReportArchive.list(dir).length);
        assertEquals("latest", new String(Files.readAllBytes(new File(dir, "reading-one.txt").toPath()), "UTF-8"));
    }

    @Test public void oneSelectionExportsOriginalUtf8WithoutHeaders() throws Exception {
        File dir = storage.newFolder("single");
        String original = "第一份\nT|23|saved";
        ReportArchive.write(dir, "reading-one.txt", original);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        ReportArchive.select(dir, java.util.Collections.singletonList("reading-one.txt")).exportTo(out);
        assertArrayEquals(original.getBytes(java.nio.charset.StandardCharsets.UTF_8), out.toByteArray());
    }

    @Test public void firstAndRepeatedExportsGetDistinctTxtNames() {
        String first = ReportArchive.exportName(1, 1234567890000L);
        assertTrue(first.startsWith("Qingi-runtime-diagnostics-"));
        assertTrue(first.endsWith(".txt"));
        assertFalse(first.contains("merged"));
        assertNotEquals(first, ReportArchive.exportName(1, 1234567890001L));
        assertTrue(ReportArchive.exportName(2, 1234567890000L).contains("merged"));
    }

    @Test public void emptyArchiveEntryCannotReportACompletedExport() throws Exception {
        File dir = storage.newFolder("empty");
        ReportArchive.write(dir, "reading-first.txt", "");
        var selection = ReportArchive.select(dir, java.util.Collections.singletonList("reading-first.txt"));
        assertThrows(java.io.IOException.class, () -> selection.exportTo(new java.io.ByteArrayOutputStream()));
    }

    @Test public void mergesOnlySelectedRecordsInOrderAndLeavesOriginalsIntact() throws Exception {
        File dir = storage.newFolder("merged");
        ReportArchive.write(dir, "reading-old.txt", "scrollErrorSamples=3\nold");
        ReportArchive.write(dir, "reading-new.txt", "scrollErrorSamples=7\nnew 中文\n");
        ReportArchive.write(dir, "reading-other.txt", "not selected");
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        ReportArchive.select(dir, java.util.Arrays.asList("reading-new.txt", "reading-old.txt", "reading-new.txt")).exportTo(out);
        String merged = out.toString("UTF-8");
        assertTrue(merged.startsWith("QINGI_MERGED_RUNTIME_DIAGNOSTICS schema=1 reports=2"));
        assertTrue(merged.contains("stats=not_summed"));
        assertTrue(merged.matches("(?s).*BEGIN REPORT 1/2.*scrollErrorSamples=7.*new 中文.*END REPORT 1/2"
                + ".*BEGIN REPORT 2/2.*scrollErrorSamples=3.*old.*END REPORT 2/2.*"));
        assertFalse(merged.contains("not selected"));
        assertEquals("scrollErrorSamples=7\nnew 中文\n", new String(Files.readAllBytes(new File(dir, "reading-new.txt").toPath()), "UTF-8"));
        assertEquals("scrollErrorSamples=3\nold", new String(Files.readAllBytes(new File(dir, "reading-old.txt").toPath()), "UTF-8"));
    }

    @Test public void rejectsInvalidAndMissingSelectionBeforeExport() throws Exception {
        File dir = storage.newFolder("invalid");
        assertThrows(java.io.IOException.class, () -> ReportArchive.select(dir, java.util.Collections.emptyList()));
        assertThrows(java.io.IOException.class, () -> ReportArchive.select(dir, java.util.Collections.singletonList("reading-../outside.txt")));
        assertThrows(java.io.IOException.class, () -> ReportArchive.select(dir, java.util.Collections.singletonList("reading-missing.txt")));
    }

    @Test public void prunesOldestReportsBeyondRetentionCap() throws Exception {
        File dir = storage.newFolder("prune");
        long baseTime = 1_700_000_000_000L;
        for (int i = 0; i < ReportArchive.MAX_ARCHIVED_REPORTS + 4; i++) {
            String name = String.format(java.util.Locale.ROOT, "reading-%02d.txt", i);
            ReportArchive.write(dir, name, "report-" + i);
            new File(dir, name).setLastModified(baseTime + i * 1000L);
        }
        ReportArchive.prune(dir, ReportArchive.MAX_ARCHIVED_REPORTS);
        File[] remaining = ReportArchive.list(dir);
        assertEquals(ReportArchive.MAX_ARCHIVED_REPORTS, remaining.length);
        assertEquals(String.format(java.util.Locale.ROOT, "reading-%02d.txt", ReportArchive.MAX_ARCHIVED_REPORTS + 3),
                remaining[0].getName());
    }
}
