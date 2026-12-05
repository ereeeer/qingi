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
}
