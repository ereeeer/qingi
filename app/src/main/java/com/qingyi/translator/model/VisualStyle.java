package com.qingyi.translator.model;

/**
 * 挂装遮罩前从无遮挡原画面提取的视觉风格快照。
 */
public record VisualStyle(
        int backgroundColor,
        int secondaryBgColor,
        boolean verticalGradient,
        int inkColor,
        float estimatedTextSizePx,
        float cornerRadiusPx,
        boolean pixelSampled
) {
    public static VisualStyle fallbackLight(float textSizePx, float density) {
        return new VisualStyle(0xFFFDFDFD, 0xFFFDFDFD, false, 0xFF1A1D24, textSizePx, 4f * density, false);
    }

    public static VisualStyle fallbackDark(float textSizePx, float density) {
        return new VisualStyle(0xFF1B1E26, 0xFF1B1E26, false, 0xFFEAECEF, textSizePx, 4f * density, false);
    }
}
