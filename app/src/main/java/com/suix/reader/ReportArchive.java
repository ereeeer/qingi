package com.suix.reader;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

final class ReportArchive {
    static final int MAX_ARCHIVED_REPORTS = 12;

    static void write(File dir, String name, String report) throws IOException {
        Files.createDirectories(dir.toPath());
        Path tmp = new File(dir, "writing.tmp").toPath();
        try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
            out.write(report.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(tmp, new File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        prune(dir, MAX_ARCHIVED_REPORTS);
    }

    static void prune(File dir, int maxKeep) {
        if (maxKeep < 1 || !dir.isDirectory()) return;
        File[] files = dir.listFiles((d, n) -> n.startsWith("reading-") && n.endsWith(".txt"));
        if (files == null || files.length <= maxKeep) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (int i = maxKeep; i < files.length; i++) {
            files[i].delete();
        }
    }

    static File[] list(File dir) throws IOException {
        if (!dir.exists()) return new File[0];
        File[] files = dir.listFiles((d, n) -> n.startsWith("reading-") && n.endsWith(".txt"));
        if (files == null) throw new IOException("Archive unavailable");
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        return files;
    }

    static String exportName(int count, long time) {
        String prefix = count > 1 ? "Qingi-runtime-diagnostics-merged-" : "Qingi-runtime-diagnostics-";
        return prefix + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT)
                .format(new Date(time)) + ".txt";
    }

    static Selection select(File dir, List<String> names) throws IOException {
        if (names.isEmpty()) throw new IOException("No report selected");
        File root = dir.getCanonicalFile();
        LinkedHashSet<String> unique = new LinkedHashSet<>(names);
        List<File> files = new ArrayList<>(unique.size());
        for (String name : unique) {
            if (name == null || !name.startsWith("reading-") || !name.endsWith(".txt")
                    || !name.equals(new File(name).getName()) || name.indexOf('\\') >= 0) {
                throw new IOException("Invalid report selection");
            }
            File file = new File(root, name).getCanonicalFile();
            if (!root.equals(file.getParentFile()) || !file.isFile() || !file.canRead()) {
                throw new IOException("Report unavailable");
            }
            files.add(file);
        }
        // Preserve the displayed newest-first selection, even if a checkpoint was refreshed
        // while the system save picker was open.
        return new Selection(Collections.unmodifiableList(files));
    }

    static final class Selection {
        private final List<File> files;
        private Selection(List<File> files) { this.files = files; }

        void exportTo(OutputStream out) throws IOException {
            boolean merged = files.size() > 1;
            if (merged) text(out, "QINGI_MERGED_RUNTIME_DIAGNOSTICS schema=1 reports=" + files.size()
                    + " scope=separate_process_snapshots stats=not_summed\n");
            byte[] buffer = new byte[8192];
            for (int i = 0; i < files.size(); i++) {
                File file = files.get(i);
                String number = (i + 1) + "/" + files.size();
                if (merged) text(out, "\n===== BEGIN REPORT " + number + " savedAt="
                        + java.time.Instant.ofEpochMilli(file.lastModified()) + " =====\n");
                try (InputStream in = new FileInputStream(file)) {
                    int length = in.read(buffer);
                    if (length < 0) throw new IOException("Empty report");
                    do {
                        out.write(buffer, 0, length);
                    } while ((length = in.read(buffer)) != -1);
                }
                if (merged) text(out, "\n===== END REPORT " + number + " =====\n");
            }
        }

        private static void text(OutputStream out, String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
