package app.qingyi.render;

import android.graphics.*;
import android.hardware.HardwareBuffer;
import android.text.*;
import app.qingyi.tracking.Box;

/** One immutable buffer contains both cover and glyphs. No partial layouts. */
public final class Typesetter {
    public record Patch(Box box, HardwareBuffer buffer) implements AutoCloseable {
        @Override public void close() { buffer.close(); }
    }

    public static Patch compose(String text, Style style, float density) {
        if (text == null || text.isBlank()) return null;
        Box box = style.ink();
        int width = box.width(), height = box.height();
        int min = Math.max(10,Math.round(density * 9));
        int hi = Math.min(Math.round(style.textPx()*1.15f), height);
        StaticLayout best = null;
        while (min <= hi) {
            int size = (min + hi) / 2;
            TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
            paint.setTextSize(size);
            paint.setColor(style.color());
            StaticLayout layout = StaticLayout.Builder.obtain(text,0,text.length(),paint,width)
                    .setIncludePad(false).setUseLineSpacingFromFallbacks(true)
                    .setAlignment(style.centered() ? Layout.Alignment.ALIGN_CENTER : Layout.Alignment.ALIGN_NORMAL)
                    .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                    .build();
            boolean fits = layout.getHeight() <= height &&
                    layout.getLineEnd(layout.getLineCount()-1) == text.length();
            for (int i = 0; fits && i < layout.getLineCount(); i++)
                fits = layout.getLineWidth(i) <= width && layout.getEllipsisCount(i) == 0;
            if (fits) { best = layout; min = size + 1; }
            else hi = size - 1;
        }
        if (best == null) return null;
        Bitmap bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(style.paper());
            canvas.translate(0,(height-best.getHeight())/2f);
            best.draw(canvas);
            Bitmap gpu = bitmap.copy(Bitmap.Config.HARDWARE,false);
            if (gpu == null) return null;
            try { return new Patch(box,gpu.getHardwareBuffer()); }
            finally { gpu.recycle(); }
        } finally { bitmap.recycle(); }
    }
    private Typesetter() {}
}
