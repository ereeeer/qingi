package com.suix.reader;

/**
 * Gemini CROSS_PARAGRAPH_JUMP 容器校验与动态容差（reply 4）。
 * base = max(1.5*lineHeight, 48px);
 * fast = max(base, 2.0*|predDeltaY| + 60px);
 * 段落边距 = 1.5*paraHeight。
 */
final class JumpTolerance {
    static final float LINE_HEIGHT_FACTOR = 1.5f;
    static final int BASE_MIN_PX = 48;
    static final float FAST_PRED_FACTOR = 2.0f;
    static final int FAST_EXTRA_PX = 60;
    static final float PARA_MARGIN_FACTOR = 1.5f;

    enum Decision { ALLOW, SOFT_FOLLOW, HARD_BLOCK }

    static int baseTolerancePx(int lineHeight) {
        return Math.max(Math.round(LINE_HEIGHT_FACTOR * Math.max(0, lineHeight)), BASE_MIN_PX);
    }

    static int fastTolerancePx(int lineHeight, float predDeltaY) {
        int base = baseTolerancePx(lineHeight);
        int fast = Math.round(FAST_PRED_FACTOR * Math.abs(predDeltaY) + FAST_EXTRA_PX);
        return Math.max(base, fast);
    }

    static int paragraphMarginPx(int paraHeight) {
        return Math.round(PARA_MARGIN_FACTOR * Math.max(0, paraHeight));
    }

    /**
     * @param sameContainer 前后帧同一 container
     * @param hasValidAnchor 有有效布局/滚动锚点
     * @param displacement 拟采用的位移（相对原锚点）
     * @param lineHeight 行高 / pitch
     * @param paraHeight 段落高度
     * @param predDeltaY 当前预测位移（快滑放大容差）
     * @param inContainerOrViewport 新坐标仍在容器/视口合理范围
     * @param agreesWithScrollDirection 与当前滚动方向/速度一致
     */
    static Decision decide(boolean sameContainer, boolean hasValidAnchor, int displacement,
                           int lineHeight, int paraHeight, float predDeltaY,
                           boolean inContainerOrViewport, boolean agreesWithScrollDirection) {
        int abs = Math.abs(displacement);
        int tolerance = fastTolerancePx(lineHeight, predDeltaY);
        int margin = paragraphMarginPx(paraHeight);

        if (sameContainer && abs <= tolerance) return Decision.ALLOW;
        if (sameContainer && hasValidAnchor && abs <= Math.max(tolerance, margin)) {
            return Decision.SOFT_FOLLOW;
        }
        if (!sameContainer && inContainerOrViewport && hasValidAnchor && abs <= tolerance) {
            return Decision.ALLOW;
        }
        if (hasValidAnchor && inContainerOrViewport && abs <= tolerance) {
            return Decision.SOFT_FOLLOW;
        }
        // 硬拦截：飞出可视/容器、无锚点、且不符合滚动方向
        if (!inContainerOrViewport && !hasValidAnchor && !agreesWithScrollDirection) {
            return Decision.HARD_BLOCK;
        }
        if (abs > Math.max(tolerance, margin) && !hasValidAnchor) {
            return Decision.HARD_BLOCK;
        }
        if (abs > Math.max(tolerance, margin)) {
            return hasValidAnchor ? Decision.SOFT_FOLLOW : Decision.HARD_BLOCK;
        }
        return Decision.SOFT_FOLLOW;
    }

    /** Soft-follow 限幅：按最大步长向目标推进。 */
    static int softStep(int current, int target, int maxStep) {
        if (maxStep < 1) maxStep = 1;
        int delta = target - current;
        if (Math.abs(delta) <= maxStep) return target;
        return current + Integer.signum(delta) * maxStep;
    }
}
