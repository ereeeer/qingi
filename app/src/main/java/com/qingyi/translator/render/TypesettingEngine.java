package com.qingyi.translator.render;

import android.graphics.Typeface;
import android.os.Build;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;
import com.qingyi.translator.model.DocumentBlock;
import com.qingyi.translator.model.MountedBlock;
import com.qingyi.translator.model.VisualStyle;

/**
 * 原位中文防裁切排版引擎：
 * 1. 仅在译文首次挂装时按未截断文档尺寸排版一次，并缓存不可变 StaticLayout，滚动期间绝不重排；
 * 2. 优先利用同栏右侧安全空白自然折行，高度超限时阶梯微调字号至可读下限（11sp）；
 * 3. 严禁在段落内部横向切破任何一行汉字（宁可整行省略号兜底，也不产生半截残字）。
 */
public final class TypesettingEngine {

    public record BakedLayout(StaticLayout staticLayout, MountedBlock mountedBlock) {}

    private record CacheKey(String blockId, String translatedText, int widthPx, int maxHeightPx, int inkColor) {}

    private final LruCache<CacheKey, StaticLayout> layoutCache = new LruCache<>(256);

    public BakedLayout typeset(
            DocumentBlock block,
            String translatedText,
            VisualStyle style,
            float density,
            float scaledDensity,
            long nowNanos
    ) {
        if (block == null || translatedText == null) return null;
        String cleanText = translatedText.trim();
        if (cleanText.isEmpty()) return null;

        int targetWidth = block.uiControl()
                ? Math.max(24, block.docWidth())
                : Math.max(32, Math.max(block.docWidth(), block.safeColumnWidthPx()));
        int maxAllowedHeight = Math.max(18, block.safeMaxHeightPx());

        float minSizePx = Math.max(11f * scaledDensity, 18f);
        float maxSizePx = Math.min(25f * scaledDensity, Math.max(minSizePx, block.docHeight() * 0.82f));
        float initialSizePx = style.estimatedTextSizePx() > 0
                ? clamp(style.estimatedTextSizePx(), minSizePx, maxSizePx)
                : clamp((block.docHeight() / (float) Math.max(1, block.estimatedLineCount())) * 0.68f, minSizePx, maxSizePx);

        CacheKey cacheKey = new CacheKey(block.blockId(), cleanText, targetWidth, maxAllowedHeight, style.inkColor());
        StaticLayout cached = layoutCache.get(cacheKey);
        if (cached != null && cached.getLineCount() > 0) {
            MountedBlock mb = new MountedBlock(
                    block, cleanText, style, cached.getPaint().getTextSize(),
                    measureActualMaxLineWidth(cached, targetWidth),
                    cached.getHeight(), cached.getLineCount(),
                    isEllipsized(cached), nowNanos
            );
            return new BakedLayout(cached, mb);
        }

        StaticLayout bestLayout = null;
        float chosenSize = initialSizePx;
        float stepPx = Math.max(1.5f, 1.0f * scaledDensity);

        // 阶梯收敛字号，确保完整显示全部译文且不侵入下方控件
        for (float size = initialSizePx; size >= minSizePx - 0.1f; size -= stepPx) {
            float testSize = Math.max(minSizePx, size);
            StaticLayout candidate = buildStaticLayout(cleanText, targetWidth, testSize,
                    style.inkColor(), block.uiControl(), Integer.MAX_VALUE);
            if (candidate.getHeight() <= maxAllowedHeight) {
                bestLayout = candidate;
                chosenSize = testSize;
                break;
            }
            bestLayout = candidate;
            chosenSize = testSize;
            if (testSize <= minSizePx) break;
        }

        // 若降到最小可读字号仍超出下方刚性障碍边界：按完整行计算最大可容纳行数并用整行省略号收尾，绝不横切半行字！
        if (bestLayout != null && bestLayout.getHeight() > maxAllowedHeight) {
            int fullFittingLines = countFullFittingLines(bestLayout, maxAllowedHeight);
            if (fullFittingLines >= 1) {
                bestLayout = buildStaticLayout(cleanText, targetWidth, chosenSize,
                        style.inkColor(), block.uiControl(), fullFittingLines);
            } else {
                // 极端窄高控件且连 1 行最小可读汉字都放不下时：宁可保留原文也不画空白或半截残字！
                return null;
            }
        }

        if (bestLayout == null || bestLayout.getLineCount() == 0) {
            return null;
        }

        layoutCache.put(cacheKey, bestLayout);
        int actualW = measureActualMaxLineWidth(bestLayout, targetWidth);
        MountedBlock mounted = new MountedBlock(
                block, cleanText, style, chosenSize,
                Math.max(block.docWidth(), actualW),
                bestLayout.getHeight(),
                bestLayout.getLineCount(),
                isEllipsized(bestLayout),
                nowNanos
        );
        return new BakedLayout(bestLayout, mounted);
    }

    public StaticLayout getCachedOrBuild(MountedBlock mb) {
        int targetWidth = mb.block().uiControl()
                ? Math.max(24, mb.block().docWidth())
                : Math.max(32, Math.max(mb.block().docWidth(), mb.block().safeColumnWidthPx()));
        CacheKey key = new CacheKey(mb.block().blockId(), mb.translatedText(),
                targetWidth, Math.max(18, mb.block().safeMaxHeightPx()), mb.style().inkColor());
        StaticLayout layout = layoutCache.get(key);
        if (layout != null) return layout;
        layout = buildStaticLayout(mb.translatedText(), targetWidth, mb.chosenTextSizePx(),
                mb.style().inkColor(), mb.block().uiControl(), mb.lineCount());
        layoutCache.put(key, layout);
        return layout;
    }

    private static StaticLayout buildStaticLayout(
            String text,
            int widthPx,
            float textSizePx,
            int inkColor,
            boolean centerForButton,
            int maxLines
    ) {
        TextPaint paint = new TextPaint(TextPaint.ANTI_ALIAS_FLAG | TextPaint.SUBPIXEL_TEXT_FLAG);
        paint.setColor(inkColor);
        paint.setTextSize(textSizePx);
        paint.setTypeface(Typeface.SANS_SERIF);

        Layout.Alignment align = centerForButton && maxLines == 1
                ? Layout.Alignment.ALIGN_CENTER
                : Layout.Alignment.ALIGN_NORMAL;

        StaticLayout.Builder builder = StaticLayout.Builder
                .obtain(text, 0, text.length(), paint, Math.max(16, widthPx))
                .setAlignment(align)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.16f)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);

        if (maxLines < Integer.MAX_VALUE) {
            builder.setMaxLines(maxLines)
                    .setEllipsize(TextUtils.TruncateAt.END);
        }
        if (Build.VERSION.SDK_INT >= 28) {
            builder.setUseLineSpacingFromFallbacks(true);
        }
        return builder.build();
    }

    private static int countFullFittingLines(StaticLayout layout, int maxHeightPx) {
        int count = layout.getLineCount();
        int fit = 0;
        for (int i = 0; i < count; i++) {
            if (layout.getLineBottom(i) <= maxHeightPx + 2) {
                fit = i + 1;
            } else {
                break;
            }
        }
        return fit;
    }

    private static int measureActualMaxLineWidth(StaticLayout layout, int boundWidth) {
        float maxW = 0f;
        int n = layout.getLineCount();
        for (int i = 0; i < n; i++) {
            maxW = Math.max(maxW, layout.getLineWidth(i));
        }
        return Math.min(boundWidth, Math.max(1, (int) Math.ceil(maxW)));
    }

    private static boolean isEllipsized(StaticLayout layout) {
        int n = layout.getLineCount();
        return n > 0 && layout.getEllipsisCount(n - 1) > 0;
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
