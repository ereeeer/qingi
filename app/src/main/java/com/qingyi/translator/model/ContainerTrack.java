package com.qingyi.translator.model;

import android.graphics.Rect;
import java.util.Collections;
import java.util.List;

/**
 * 单个滚动容器（或静态根容器 containerId=0）在时刻 updatedAtNanos 的刚体相位与视口镂空裁剪区。
 */
public record ContainerTrack(
        int containerId,
        Rect viewportBounds,
        List<Rect> clipOutRects,
        float scrollX,
        float scrollY,
        int activeDirectionY,
        boolean settled,
        long updatedAtNanos
) {
    public ContainerTrack {
        viewportBounds = new Rect(viewportBounds);
        clipOutRects = clipOutRects == null ? Collections.emptyList() : List.copyOf(clipOutRects);
    }

    public static ContainerTrack staticRoot(Rect screenBounds, List<Rect> clipOuts, long nowNanos) {
        return new ContainerTrack(0, screenBounds, clipOuts, 0f, 0f, 0, true, nowNanos);
    }
}
