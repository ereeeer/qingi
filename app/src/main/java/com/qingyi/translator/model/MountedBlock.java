package com.qingyi.translator.model;

/**
 * 已完成翻译、配色采样与防裁切排版核验的原子可绘制译文块。
 * 构造器强制校验译文非空且排版有效，从类型系统层面保证 0% 空白遮罩率。
 */
public record MountedBlock(
        DocumentBlock block,
        String translatedText,
        VisualStyle style,
        float chosenTextSizePx,
        int layoutWidthPx,
        int layoutHeightPx,
        int lineCount,
        boolean truncatedWithEllipsis,
        long mountedAtNanos
) {
    public MountedBlock {
        if (block == null) {
            throw new IllegalArgumentException("DocumentBlock cannot be null");
        }
        if (translatedText == null || translatedText.trim().isEmpty()) {
            throw new IllegalArgumentException("Blank mask forbidden: translatedText must be non-empty");
        }
        if (layoutWidthPx <= 0 || layoutHeightPx <= 0 || lineCount <= 0) {
            throw new IllegalArgumentException("Blank mask forbidden: invalid measured glyph layout");
        }
    }
}
