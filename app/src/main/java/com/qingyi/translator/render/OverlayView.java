package com.qingyi.translator.render;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.text.StaticLayout;
import android.view.View;
import com.qingyi.translator.metrics.AcceptanceMetrics;
import com.qingyi.translator.model.ContainerTrack;
import com.qingyi.translator.model.DocumentBlock;
import com.qingyi.translator.model.MountedBlock;
import com.qingyi.translator.model.SceneState;
import com.qingyi.translator.model.VisualStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * VSYNC 驱动的单层不可触摸原位渲染视图（TYPE_ACCESSIBILITY_OVERLAY）：
 * 1. 仅消费不可变 SceneState 快照，静止态无状态更新时 0 FPS 彻底休眠；
 * 2. 同一帧内原子完成「视口裁剪 + 顶底栏/上层窗口挖孔（clipOutRect）+ 背景遮罩 + 中文 StaticLayout」；
 * 3. 每帧向视觉里程计无锁发布当前已绘制的屏幕遮罩矩形，彻底阻断全屏录屏模式下的自身遮罩污染。
 */
public final class OverlayView extends View {
    private final TypesettingEngine typesetter;
    private final AtomicReference<SceneState> activeScene = new AtomicReference<>(SceneState.empty());
    private final AtomicReference<int[]> latestScreenMaskRects = new AtomicReference<>(new int[0]);

    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] windowOriginOnScreen = new int[2];
    private final Rect blockScreenRect = new Rect();
    private final Rect maskScreenRect = new Rect();
    private final Rect viewportClipLocal = new Rect();
    private final Rect tempClipOutLocal = new Rect();
    private final RectF drawRoundRectLocal = new RectF();
    private final List<Rect> frameClaimedMasks = new ArrayList<>(32);
    private final int maskPadPx;

    public OverlayView(Context context, TypesettingEngine typesetter) {
        super(context);
        this.typesetter = typesetter;
        this.maskPadPx = Math.max(2, Math.round(2f * context.getResources().getDisplayMetrics().density));
        setWillNotDraw(false);
    }

    public void submitScene(SceneState next) {
        if (next == null) next = SceneState.empty();
        SceneState prev = activeScene.getAndSet(next);
        if (prev != next) {
            postInvalidateOnAnimation();
        }
    }

    public int[] latestDrawnScreenMaskRects() {
        return latestScreenMaskRects.get();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        SceneState scene = activeScene.get();
        if (scene == null || scene.isEmpty()) {
            latestScreenMaskRects.set(new int[0]);
            return;
        }

        getLocationOnScreen(windowOriginOnScreen);
        int ox = windowOriginOnScreen[0];
        int oy = windowOriginOnScreen[1];

        frameClaimedMasks.clear();
        List<MountedBlock> blocks = scene.mountedBlocks();
        int[] publishedMasks = new int[blocks.size() * 4];
        int publishedLen = 0;
        int renderedCount = 0;
        int cutOrOverlapCount = 0;

        for (int i = 0; i < blocks.size(); i++) {
            MountedBlock mb = blocks.get(i);
            DocumentBlock db = mb.block();
            ContainerTrack track = scene.containers().get(db.containerId());
            if (track == null) {
                track = scene.containers().get(0);
            }
            if (track == null) continue;

            // 刚体变换：y_screen = y_doc - scrollY_container
            db.mapToScreen(track.scrollX(), track.scrollY(), blockScreenRect);

            int coverRight = Math.max(blockScreenRect.right, blockScreenRect.left + mb.layoutWidthPx());
            int coverBottom = Math.max(blockScreenRect.bottom, blockScreenRect.top + mb.layoutHeightPx());
            maskScreenRect.set(
                    blockScreenRect.left - maskPadPx,
                    blockScreenRect.top - maskPadPx,
                    coverRight + maskPadPx,
                    coverBottom + maskPadPx
            );

            Rect viewportScreen = track.viewportBounds();
            if (!Rect.intersects(maskScreenRect, viewportScreen)) {
                continue;
            }

            // 相邻译文遮罩碰撞保护：绝不重叠压住前一块已绘译文
            boolean hadOverlap = false;
            for (int j = 0; j < frameClaimedMasks.size(); j++) {
                Rect prior = frameClaimedMasks.get(j);
                if (Rect.intersects(maskScreenRect, prior)) {
                    if (prior.bottom <= blockScreenRect.top + maskPadPx * 2) {
                        maskScreenRect.top = Math.max(maskScreenRect.top, prior.bottom);
                    } else {
                        hadOverlap = true;
                    }
                }
            }
            if (maskScreenRect.height() < 10 || maskScreenRect.width() < 10) {
                continue;
            }

            StaticLayout layout = typesetter.getCachedOrBuild(mb);
            if (layout == null || layout.getLineCount() == 0) continue;

            viewportClipLocal.set(
                    viewportScreen.left - ox,
                    viewportScreen.top - oy,
                    viewportScreen.right - ox,
                    viewportScreen.bottom - oy
            );

            int saveCount = canvas.save();
            try {
                if (!canvas.clipRect(viewportClipLocal)) {
                    continue;
                }
                // 挖除静态吸顶栏、底栏、密码/输入框、悬浮按钮
                for (Rect out : track.clipOutRects()) {
                    tempClipOutLocal.set(out.left - ox, out.top - oy, out.right - ox, out.bottom - oy);
                    canvas.clipOutRect(tempClipOutLocal);
                }
                // 挖除所有上层窗口（输入法、系统弹窗、菜单）
                for (Rect upper : scene.upperWindowMasks()) {
                    tempClipOutLocal.set(upper.left - ox, upper.top - oy, upper.right - ox, upper.bottom - oy);
                    canvas.clipOutRect(tempClipOutLocal);
                }

                drawRoundRectLocal.set(
                        maskScreenRect.left - ox,
                        maskScreenRect.top - oy,
                        maskScreenRect.right - ox,
                        maskScreenRect.bottom - oy
                );

                VisualStyle style = mb.style();
                if (style.verticalGradient()) {
                    maskPaint.setShader(new LinearGradient(
                            drawRoundRectLocal.left, drawRoundRectLocal.top,
                            drawRoundRectLocal.left, drawRoundRectLocal.bottom,
                            style.backgroundColor(), style.secondaryBgColor(),
                            Shader.TileMode.CLAMP
                    ));
                } else {
                    maskPaint.setShader(null);
                    maskPaint.setColor(style.backgroundColor());
                }

                float radius = style.cornerRadiusPx();
                canvas.drawRoundRect(drawRoundRectLocal, radius, radius, maskPaint);

                float textX = blockScreenRect.left - ox;
                float textY = blockScreenRect.top - oy;
                if (db.uiControl() && mb.layoutHeightPx() < blockScreenRect.height()) {
                    textY += (blockScreenRect.height() - mb.layoutHeightPx()) * 0.5f;
                }
                canvas.translate(textX, textY);
                layout.draw(canvas);
            } finally {
                canvas.restoreToCount(saveCount);
            }

            Rect claimed = new Rect(maskScreenRect);
            if (claimed.intersect(viewportScreen)) {
                frameClaimedMasks.add(claimed);
                publishedMasks[publishedLen++] = claimed.left;
                publishedMasks[publishedLen++] = claimed.top;
                publishedMasks[publishedLen++] = claimed.right;
                publishedMasks[publishedLen++] = claimed.bottom;
            }
            renderedCount++;
            if (hadOverlap || mb.truncatedWithEllipsis()) {
                cutOrOverlapCount++;
            }
        }

        if (publishedLen == publishedMasks.length) {
            latestScreenMaskRects.set(publishedMasks);
        } else {
            int[] trimmed = new int[publishedLen];
            System.arraycopy(publishedMasks, 0, trimmed, 0, publishedLen);
            latestScreenMaskRects.set(trimmed);
        }

        if (renderedCount > 0) {
            AcceptanceMetrics.INSTANCE.recordFrameRenderQuality(renderedCount, cutOrOverlapCount);
        }
    }
}
