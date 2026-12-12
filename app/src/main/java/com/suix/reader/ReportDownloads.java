package com.suix.reader;

import android.annotation.TargetApi;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.IOException;
import java.io.OutputStream;

/** Publish only a complete, user-requested TXT. No broad storage permission is needed. */
@TargetApi(29)
final class ReportDownloads {
    static Uri save(ContentResolver resolver, ReportArchive.Selection reports, String filename) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Qingi/");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Could not create a download");
        boolean published = false;
        try {
            try (OutputStream stream = resolver.openOutputStream(uri, "w")) {
                if (stream == null) throw new IOException("Could not open download");
                reports.exportTo(stream);
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("Could not publish download");
            published = true;
            return uri;
        } finally {
            if (!published) {
                try { resolver.delete(uri, null, null); }
                catch (RuntimeException ignored) { /* The provider can expire an unpublished item. */ }
            }
        }
    }
}
