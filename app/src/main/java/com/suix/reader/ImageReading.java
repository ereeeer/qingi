package com.suix.reader;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;

import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntConsumer;

final class ImageReading {
    static TextRecognizer recognizer(String source) {
        return switch (source) {
            case "zh" -> TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
            case "ja" -> TextRecognition.getClient(new JapaneseTextRecognizerOptions.Builder().build());
            case "ko" -> TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());
            default -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        };
    }

    static List<TextRegion> regions(Text result, Rect viewport, int width, int height,
                                    List<Rect> accessibleTextAreas, String from, String to, IntConsumer reportSkips) {
        List<TextRegion> regions = new ArrayList<>();
        int skipped = 0;
        for (Text.TextBlock block : result.getTextBlocks()) {
            Rect blockArea = screenBounds(block.getBoundingBox(), viewport, width, height);
            if (blockArea == null) continue;
            List<Text.Line> lines = block.getLines();
            String text = block.getText().trim();
            if (!overlaps(blockArea, accessibleTextAreas) && TextRegion.canTranslate(text, from, to)
                    && !lines.isEmpty() && lines.size() <= 10) {
                float lineHeight = Math.max(1f, (float) blockArea.height() / lines.size());
                regions.add(new TextRegion(blockArea, text.replace('\n', ' '), true,
                        lineHeight, ReadingOverlay.LEFT, Color.WHITE, Color.BLACK)
                        .withLines(new TextRegion.Lines(lines.size(), 0, 0)));
                continue;
            }
            for (Text.Line line : lines) {
                Rect area = screenBounds(line.getBoundingBox(), viewport, width, height);
                if (area == null || overlaps(area, accessibleTextAreas)) continue;
                String lineText = line.getText().trim();
                TextRegion.Eligibility eligibility = TextRegion.eligibility(lineText, from, to);
                if (eligibility == TextRegion.Eligibility.SHORT || eligibility == TextRegion.Eligibility.TARGET_SCRIPT) skipped++;
                if (eligibility != TextRegion.Eligibility.TRANSLATE) continue;
                regions.add(new TextRegion(area, lineText, true, area.height(),
                        ReadingOverlay.LEFT, Color.WHITE, Color.BLACK));
            }
        }
        reportSkips.accept(skipped);
        return regions;
    }

    static boolean needsRetry(Text result) {
        if (result == null || result.getTextBlocks().isEmpty()) return true;
        int seen = 0, difficult = 0;
        for (Text.TextBlock block : result.getTextBlocks()) for (Text.Line line : block.getLines()) {
            Rect box = line.getBoundingBox();
            if (box == null || line.getText().trim().length() < 2) continue;
            seen++;
            float confidence = line.getConfidence();
            if (box.height() < 18 || confidence > 0 && confidence < 0.67f) difficult++;
        }
        return seen == 0 || difficult > 0 && difficult * 3 >= seen;
    }

    static Bitmap enhance(Bitmap input) {
        long pixels = (long) input.getWidth() * input.getHeight();
        double scale = Math.min(1.45, Math.sqrt(4_000_000.0 / pixels));
        int width = Math.max(1, (int) (input.getWidth() * scale));
        int height = Math.max(1, (int) (input.getHeight() * scale));
        Bitmap result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            android.graphics.ColorMatrix gray = new android.graphics.ColorMatrix();
            gray.setSaturation(0);
            android.graphics.ColorMatrix contrast = new android.graphics.ColorMatrix(
                    new float[]{1.32f,0,0,0,-41, 0,1.32f,0,0,-41, 0,0,1.32f,0,-41, 0,0,0,1,0});
            gray.postConcat(contrast);
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
            paint.setColorFilter(new android.graphics.ColorMatrixColorFilter(gray));
            new android.graphics.Canvas(result).drawBitmap(input, null, new Rect(0, 0, width, height), paint);
            return result;
        } catch (RuntimeException failed) {
            result.recycle();
            throw failed;
        }
    }

    // Keep original recognition in overlapping regions; retry only adds genuinely new geometry.
    static int addMissing(List<TextRegion> primary, List<TextRegion> retry) {
        int added = 0;
        for (TextRegion option : retry) {
            boolean duplicate = false;
            for (TextRegion seen : primary) {
                if (!Rect.intersects(seen.bounds, option.bounds)) continue;
                int w = Math.min(seen.bounds.right, option.bounds.right) - Math.max(seen.bounds.left, option.bounds.left);
                int h = Math.min(seen.bounds.bottom, option.bounds.bottom) - Math.max(seen.bounds.top, option.bounds.top);
                long smaller = Math.min((long) seen.bounds.width() * seen.bounds.height(),
                        (long) option.bounds.width() * option.bounds.height());
                if ((long) w * h * 3 >= smaller) { duplicate = true; break; }
            }
            if (!duplicate) {
                primary.add(option);
                added++;
            }
        }
        return added;
    }

    private static Rect screenBounds(Rect area, Rect viewport, int width, int height) {
        if (area == null || area.isEmpty()) return null;
        float sx = (float) viewport.width() / width;
        float sy = (float) viewport.height() / height;
        Rect position = new Rect(viewport.left + Math.round(area.left * sx),
                viewport.top + Math.round(area.top * sy),
                viewport.left + Math.round(area.right * sx),
                viewport.top + Math.round(area.bottom * sy));
        return position.intersect(viewport) ? position : null;
    }

    static boolean overlaps(Rect area, List<Rect> accessibleTextAreas) {
        long pixels = (long) area.width() * area.height();
        for (Rect textArea : accessibleTextAreas) {
            int width = Math.min(area.right, textArea.right) - Math.max(area.left, textArea.left);
            int height = Math.min(area.bottom, textArea.bottom) - Math.max(area.top, textArea.top);
            if (width <= 0 || height <= 0) continue;
            long smaller = Math.min(pixels, (long) textArea.width() * textArea.height());
            if ((long) width * height * 3 >= smaller) return true;
        }
        return false;
    }

    static TextRegion sample(TextRegion region, Bitmap bitmap, Rect viewport) {
        float sx = (float) bitmap.getWidth() / viewport.width();
        float sy = (float) bitmap.getHeight() / viewport.height();
        Rect bounds = region.bounds;
        int left = Math.round((bounds.left - viewport.left) * sx);
        int top = Math.round((bounds.top - viewport.top) * sy);
        int right = Math.round((bounds.right - viewport.left) * sx);
        int bottom = Math.round((bounds.bottom - viewport.top) * sy);
        int[] frequency = new int[64];
        int[] red = new int[64];
        int[] green = new int[64];
        int[] blue = new int[64];
        int mostFrequent = 0;
        int edgeCount = 0;
        double edgeSum = 0, edgeSquares = 0;
        for (int i = 0; i <= 12; i++) {
            int x = left + (right - left) * i / 12;
            for (int j = 0; j <= 8; j++) {
                int y = top + (bottom - top) * j / 8;
                int pixel = bitmap.getPixel(Math.max(0, Math.min(bitmap.getWidth() - 1, x)),
                        Math.max(0, Math.min(bitmap.getHeight() - 1, y)));
                int bucket = (Color.red(pixel) >> 6) * 16 + (Color.green(pixel) >> 6) * 4
                        + (Color.blue(pixel) >> 6);
                frequency[bucket]++;
                red[bucket] += Color.red(pixel);
                green[bucket] += Color.green(pixel);
                blue[bucket] += Color.blue(pixel);
                if (frequency[bucket] > frequency[mostFrequent]) mostFrequent = bucket;
                if (i == 0 || i == 12 || j == 0 || j == 8) {
                    double lum = Color.luminance(pixel);
                    edgeSum += lum;
                    edgeSquares += lum * lum;
                    edgeCount++;
                }
            }
        }
        double mean = edgeSum / edgeCount;
        double edgeVariance = Math.max(0, edgeSquares / edgeCount - mean * mean);
        int count = frequency[mostFrequent];
        int paper = Color.rgb(red[mostFrequent] / count, green[mostFrequent] / count,
                blue[mostFrequent] / count);
        int[] edges = {
                edge(bitmap, left, top, right, top),
                edge(bitmap, left, bottom - 1, right, bottom - 1),
                edge(bitmap, left, top, left, bottom),
                edge(bitmap, right - 1, top, right - 1, bottom)
        };
        int axis = ColorMatch.distance(edges[0], edges[1]) >= ColorMatch.distance(edges[2], edges[3]) ? 0 : 2;
        int first = edges[axis];
        int last = edges[axis + 1];
        int drift = ColorMatch.distance(first, last);
        boolean gradient = drift >= 9 && drift < 66
                && ColorMatch.distance(first, paper) < 62 && ColorMatch.distance(last, paper) < 62;
        int ink = TextRegion.readableInk(paper);
        int strongest = 0;
        for (int bucket = 0; bucket < frequency.length; bucket++) {
            int hits = frequency[bucket];
            if (hits < 3 || hits <= strongest) continue;
            int color = Color.rgb(red[bucket] / hits, green[bucket] / hits, blue[bucket] / hits);
            double luminance = Color.luminance(color) + 0.05;
            double backdrop = Color.luminance(paper) + 0.05;
            if (Math.max(luminance, backdrop) / Math.min(luminance, backdrop) >= 4.5) {
                strongest = hits;
                ink = color;
            }
        }
        PixelInk.Shape shape = PixelInk.analyze((x, y) -> bitmap.getPixel(
                Math.max(0, Math.min(bitmap.getWidth() - 1, left + x)),
                Math.max(0, Math.min(bitmap.getHeight() - 1, top + y))),
                right - left, bottom - top, paper);
        if (shape.present() && (Color.luminance(shape.ink()) + 0.05f)
                / (Color.luminance(paper) + 0.05f) >= 3f
                || shape.present() && (Color.luminance(paper) + 0.05f)
                / (Color.luminance(shape.ink()) + 0.05f) >= 3f) ink = shape.ink();
        float pitch = shape.pitch() / sy;
        float line = shape.present() && pitch > region.lineHeight * 0.55f
                && pitch < region.lineHeight * 1.55f ? pitch : region.lineHeight;
        int style = region.fontStyle;
        if (shape.present() && shape.glyphHeight() / sy >= 24 * Math.max(1, sx)
                && region.source.length() < 80) style |= android.graphics.Typeface.BOLD;
        int alignment = shape.present() ? shape.alignment() : region.alignment;
        boolean complexBackground = ReadingFrame.complexPaper(gradient, count, 117, edgeVariance);
        return region.withColors(gradient ? first : paper, gradient ? last : paper, axis == 2, ink,
                        complexBackground)
                .withAppearance(line, alignment, style, shape.present());
    }

    static long fingerprint(TextRegion region, Bitmap bitmap, Rect viewport) {
        Rect box = region.bounds;
        float sx = (float) bitmap.getWidth() / viewport.width();
        float sy = (float) bitmap.getHeight() / viewport.height();
        long bits = 0;
        for (int row = 0; row < 8; row++) {
            for (int col = 0; col < 8; col++) {
                int x = Math.round((box.left - viewport.left + box.width() * (col + 0.5f) / 8) * sx);
                int y = Math.round((box.top - viewport.top + box.height() * (row + 0.5f) / 8) * sy);
                int pixel = bitmap.getPixel(Math.max(0, Math.min(bitmap.getWidth() - 1, x)),
                        Math.max(0, Math.min(bitmap.getHeight() - 1, y)));
                float ratio = (region.horizontalGradient ? col : row) / 7f;
                int first = region.background;
                int last = region.backgroundEnd;
                int expected = Color.rgb(Math.round(Color.red(first) + (Color.red(last) - Color.red(first)) * ratio),
                        Math.round(Color.green(first) + (Color.green(last) - Color.green(first)) * ratio),
                        Math.round(Color.blue(first) + (Color.blue(last) - Color.blue(first)) * ratio));
                if (ColorMatch.distance(pixel, expected) >= 35) bits |= 1L << (row * 8 + col);
            }
        }
        return bits;
    }

    private static int edge(Bitmap bitmap, int left, int top, int right, int bottom) {
        int[] red = new int[9], green = new int[9], blue = new int[9];
        for (int i = 0; i < red.length; i++) {
            int x = left + (right - left) * (i + 1) / 10;
            int y = top + (bottom - top) * (i + 1) / 10;
            int color = bitmap.getPixel(Math.max(0, Math.min(bitmap.getWidth() - 1, x)),
                    Math.max(0, Math.min(bitmap.getHeight() - 1, y)));
            red[i] = Color.red(color);
            green[i] = Color.green(color);
            blue[i] = Color.blue(color);
        }
        Arrays.sort(red);
        Arrays.sort(green);
        Arrays.sort(blue);
        return Color.rgb(red[4], green[4], blue[4]);
    }

    private ImageReading() {}
}
