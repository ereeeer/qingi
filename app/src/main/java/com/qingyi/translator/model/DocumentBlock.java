package com.qingyi.translator.model;

import android.graphics.Rect;

/**
 * 容器刚体文档坐标系中的原文块描述。
 * docLeft / docTop / docRight / docBottom 固定在所属滚动容器的文档空间内，
 * 滚动进入或滑出屏幕边缘时绝不因 getBoundsInScreen() 视口截断而缩小或重排！
 */
public record DocumentBlock(
        String blockId,
        int windowId,
        int containerId,
        int nodeHash,
        String sourceText,
        String normalizedKey,
        int docLeft,
        int docTop,
        int docRight,
        int docBottom,
        int safeColumnWidthPx,
        int safeMaxHeightPx,
        int estimatedLineCount,
        boolean uiControl,
        boolean fromOcr,
        long discoveredAtNanos
) {
    public int docWidth() {
        return Math.max(1, docRight - docLeft);
    }

    public int docHeight() {
        return Math.max(1, docBottom - docTop);
    }

    /**
     * 通过唯一容器相位 scrollY 做刚体映射得到当前帧屏幕坐标：
     * y_screen = y_doc - scrollY_container
     */
    public void mapToScreen(float containerScrollX, float containerScrollY, Rect outRect) {
        int sx = Math.round(containerScrollX);
        int sy = Math.round(containerScrollY);
        outRect.set(docLeft - sx, docTop - sy, docRight - sx, docBottom - sy);
    }
}
