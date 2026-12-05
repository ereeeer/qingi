package com.suix.reader;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

final class ReportArchive {
    static void write(File dir, String name, String report) throws IOException {
        Files.createDirectories(dir.toPath());
        Path tmp = new File(dir, "writing.tmp").toPath();
        try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
            out.write(report.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(tmp, new File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    static File[] list(File dir) throws IOException {
        if (!dir.exists()) return new File[0];
        File[] files = dir.listFiles((d, n) -> n.startsWith("reading-") && n.endsWith(".txt"));
        if (files == null) throw new IOException("Archive unavailable");
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        return files;
    }
}
