package app.qingyi.capture;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.hardware.HardwareBuffer;
import app.qingyi.render.Style;
import app.qingyi.tracking.Box;
import app.qingyi.tracking.Scene.Anchor;
import java.util.*;

/** A window sample is consumed here and never sent to the translator or renderer. */
public final class Swatches {
    public static Map<Anchor, Style> read(AccessibilityService.ScreenshotResult shot,
                                          int w, int h, List<Anchor> lookingFor) {
        Map<Anchor, Style> result = new HashMap<>();
        try (HardwareBuffer buffer = shot.getHardwareBuffer()) {
            if (buffer.getWidth() != w || buffer.getHeight() != h || (long)w*h > 9_000_000) return result;
            Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer,shot.getColorSpace());
            if (hardware == null) return result;
            Bitmap pixels;
            try { pixels = hardware.copy(Bitmap.Config.ARGB_8888,false); }
            finally { hardware.recycle(); }
            if (pixels == null) return result;
            try {
                for (Anchor a : lookingFor) {
                    Style style = sample(pixels,a.whole());
                    if (style != null) result.put(a,style);
                }
            } finally { pixels.recycle(); }
        }
        return result;
    }

    private static Style sample(Bitmap image, Box b) {
        int w = b.width(), h = b.height();
        if (w < 12 || h < 10 || (long)w*h > 3_000_000) return null;
        int[] row = new int[w];
        // Median of spatially distributed samples. A textured background is ineligible.
        int[] red = new int[81], green = new int[81], blue = new int[81];
        for (int i = 0; i < 81; i++) {
            int c = image.getPixel(b.left() + (2*(i%9)+1)*w/18, b.top() + (2*(i/9)+1)*h/18);
            red[i]=Color.red(c); green[i]=Color.green(c); blue[i]=Color.blue(c);
        }
        Arrays.sort(red); Arrays.sort(green); Arrays.sort(blue);
        int paper = Color.rgb(red[40],green[40],blue[40]);
        int left = w, top = h, right = 0, bottom = 0, bg = 0, peak = 0, ink = 0;
        int lines = 0, gap = 3, marks = 0;
        for (int y = 0; y < h; y++) {
            image.getPixels(row,0,w,b.left(),b.top()+y,w,1);
            int first = w, last = -1;
            for (int x = 0; x < w; x++) {
                int c = row[x];
                int contrast = Math.abs(Color.red(c)-red[40]) + Math.abs(Color.green(c)-green[40])
                        + Math.abs(Color.blue(c)-blue[40]);
                if (contrast <= 24) bg++;
                if (contrast < 105) continue;
                if (contrast > peak) { ink = c; peak = contrast; }
                first = Math.min(first,x); last = x;
                marks++;
            }
            if (last < first) { gap++; continue; }
            if (gap >= 3) lines++;
            gap = 0;
            left = Math.min(left,first); right = Math.max(right,last+1);
            top = Math.min(top,y); bottom = y+1;
        }
        if (bg < w*h*0.65 || marks < 12 || lines == 0 || peak < 170 || bottom-top < 6) return null;
        boolean centered = Math.abs(left - (w-right)) < w*0.06 && lines == 1 && left > w/12;
        int pad = Math.min(4, Math.max(1,h/20));
        Box inkBox = new Box(Math.max(0,left-pad),Math.max(0,top-pad),
                Math.min(w,right+pad),Math.min(h,bottom+pad));
        float size = (bottom-top) / (lines == 1 ? 0.82f : lines*1.1f);
        return new Style(inkBox,paper,ink,size,centered);
    }
    private Swatches() {}
}
