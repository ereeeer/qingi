package com.suix.reader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import com.googlecode.tesseract.android.TessBaseAPI;
import com.googlecode.tesseract.android.ResultIterator;
import java.io.*;
import java.util.*;
import static com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE;

/** Called only on the image worker, never on the accessibility thread. */
final class EnglishOcr {
    static List<TextRegion> read(Context context, Bitmap bitmap, Rect frame, List<Rect> excluded,
                                  String from, String to) {
        List<TextRegion> rows = new ArrayList<>();
        try {
            File root = new File(context.getNoBackupFilesDir(), "ocr");
            File dir = new File(root,"tessdata");
            if (!dir.isDirectory() && !dir.mkdirs()) return rows;
            File data = new File(dir,"eng.traineddata");
            if (data.length() != 4113088) {
                File staging = new File(dir,"model.tmp");
                try (InputStream in = context.getAssets().open("eng.traineddata");
                     OutputStream out = new FileOutputStream(staging)) {
                    byte[] buffer = new byte[32768];
                    for (int n; (n = in.read(buffer)) != -1;) out.write(buffer,0,n);
                }
                if (staging.length() != 4113088 || !staging.renameTo(data)) return rows;
            }
            TessBaseAPI api = new TessBaseAPI();
            try {
                if (!api.init(root.getAbsolutePath(), "eng")) return rows;
                api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO);
                api.setImage(bitmap);
                if (api.getUTF8Text() == null) return rows;
                ResultIterator lines = api.getResultIterator();
                if (lines == null) return rows;
                try {
                    lines.begin();
                    do {
                        String text = lines.getUTF8Text(RIL_TEXTLINE);
                        if (text == null || lines.confidence(RIL_TEXTLINE) < 65
                                || !TextRegion.canTranslate(text.trim(), from, to)) continue;
                        Rect area = ImageReading.screenBounds(lines.getBoundingRect(RIL_TEXTLINE),
                                frame, bitmap.getWidth(), bitmap.getHeight());
                        if (area != null && !ImageReading.overlaps(area, excluded))
                            rows.add(new TextRegion(area, text.trim(), true, area.height(),
                                    ReadingOverlay.LEFT, Color.WHITE, Color.BLACK));
                    } while (lines.next(RIL_TEXTLINE));
                } finally { lines.delete(); }
            } finally { api.recycle(); }
        } catch (IOException | RuntimeException | LinkageError | OutOfMemoryError failed) {
            rows.clear(); // let ML Kit try the same frame if it is still current
        }
        return rows;
    }
}
