package com.qingyi.translator.render;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.text.StaticLayout;
import android.view.View;
import com.qingyi.translator.metrics.AcceptanceMetrics;
import com.qingyi.translator.model.ContainerTrack;
import com.qingyi.translator.model.DocumentBlock;
import com.qingyi.translator.model.MountedBlock;
import com.qingyi.translator.model.SceneState;
import com.qingyi.translator.model.VisualStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * VSYNC 驱动的单层不可触摸原位渲染视图（TYPE_ACCESSIBILITY_OVERLAY）：
 * 1. 仅消费不可变 SceneState 快照，静止态无状态更新时 0 FPS 彻底休眠；
 * 2. 遮罩防重叠由 MaskOverlapResolver（心宿）在【容器文档坐标】中求解：
 *    结果只取决于文档布局与挂装先后，与 scrollY 无关，因此滚动中不会产生任何额外位移或抖动；
 *    先挂装者先占位，新挂装块只能自己退让，绝不推动已在屏上的译文；
 * 3. 同一帧内原子完成「视口裁剪 + 顶底栏/上层窗口挖孔（clipOutRect）+ 背景遮罩 + 中文 StaticLayout」；
 * 4. 每帧向视觉里程计无锁发布已绘制遮罩矩形，并向 AcceptanceMetrics 上报帧间隔、可见期掉段与碰撞数。
 */
public final class OverlayView extends View {
    // 文档空间求解时容器边界取安全大区间（避免 32 位 int 溢出）：竖直方向只做块间退让，视口裁剪交给 Canvas
    private static final int DOC_MIN = -100_000_000;
    private static final int DOC_MAX = 100_000_000;

    private final TypesettingEngine typesetter;
    private final AtomicReference<SceneState> activeScene = new AtomicReference<>(SceneState.empty());
    private final AtomicReference<int[]> latestScreenMaskRects = new AtomicReference<>(new int[0]);

    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] windowOriginOnScreen = new int[2];
    private final Rect maskScreenRect = new Rect();
    private final Rect viewportClipLocal = new Rect();
    private final Rect tempClipOutLocal = new Rect();
    private final RectF drawRoundRectLocal = new RectF();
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

    /** 单块在文档空间中的遮罩求解结果：dy 为退让平移量（文字与遮罩同移）。 */
    private record DocPlacement(int docMaskLeft, int docMaskTop, int docMaskRight, int docMaskBottom,
                                int dy, boolean unresolved) {}

    /**
     * 在容器文档坐标中按挂装先后对遮罩做确定性防重叠退让。
     * priority = 挂装先后名次，保证已上屏译文永不被后来者推开。
     */
    private Map<String, DocPlacement> resolveInDocumentSpace(List<MountedBlock> blocks) {
        Map<Integer, List<MountedBlock>> byContainer = new LinkedHashMap<>();
        for (MountedBlock mb : blocks) {
            byContainer.computeIfAbsent(mb.block().containerId(), k -> new ArrayList<>()).add(mb);
        }

        Map<String, DocPlacement> out = new HashMap<>(blocks.size() * 2);
        for (List<MountedBlock> group : byContainer.values()) {
            List<MountedBlock> byMountOrder = new ArrayList<>(group);
            byMountOrder.sort(Comparator.comparingLong(MountedBlock::mountedAtNanos)
                    .thenComparing(mb -> mb.block().blockId()));
            Map<String, Integer> rank = new HashMap<>(byMountOrder.size() * 2);
            for (int i = 0; i < byMountOrder.size(); i++) {
                rank.put(byMountOrder.get(i).block().blockId(), i);
            }

            List<MaskOverlapResolver.MaskRect> masks = new ArrayList<>(group.size());
            for (MountedBlock mb : group) {
                DocumentBlock db = mb.block();
                int l = db.docLeft() - maskPadPx;
                int t = db.docTop() - maskPadPx;
                int r = Math.max(db.docRight(), db.docLeft() + mb.layoutWidthPx()) + maskPadPx;
                int b = Math.max(db.docBottom(), db.docTop() + mb.layoutHeightPx()) + maskPadPx;
                masks.add(new MaskOverlapResolver.MaskRect(db.blockId(), l, t, r, b, rank.get(db.blockId())));
            }

            List<MaskOverlapResolver.Placement> placements =
                    MaskOverlapResolver.resolve(masks, DOC_MIN, DOC_MIN, DOC_MAX, DOC_MAX, 0);
            for (int i = 0; i < masks.size(); i++) {
                MaskOverlapResolver.MaskRect in = masks.get(i);
                MaskOverlapResolver.Placement p = placements.get(i);
                out.put(in.id(), new DocPlacement(p.left(), p.top(), p.right(), p.bottom(),
                        p.top() - in.top(), p.unresolved()));
            }
        }
        return out;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        AcceptanceMetrics metrics = AcceptanceMetrics.INSTANCE;
        metrics.recordFrameTimestamp(SystemClock.elapsedRealtimeNanos());

        SceneState scene = activeScene.get();
        if (scene == null || scene.isEmpty()) {
            latestScreenMaskRects.set(new int[0]);
            return;
        }

        getLocationOnScreen(windowOriginOnScreen);
        int ox = windowOriginOnScreen[0];
        int oy = windowOriginOnScreen[1];

        List<MountedBlock> blocks = scene.mountedBlocks();
        Map<String, DocPlacement> placements = resolveInDocumentSpace(blocks);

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
            DocPlacement place = placements.get(db.blockId());
            if (track == null || place == null) {
                metrics.recordBlockVisibility(db.blockId(), false, false);
                continue;
            }

            // 刚体变换：y_screen = y_doc - scrollY_container（退让量 dy 已在文档空间确定，与滚动无关）
            int sx = Math.round(track.scrollX());
            int sy = Math.round(track.scrollY());
            maskScreenRect.set(place.docMaskLeft() - sx, place.docMaskTop() - sy,
                    place.docMaskRight() - sx, place.docMaskBottom() - sy);

            Rect viewportScreen = track.viewportBounds();
            boolean visible = Rect.intersects(maskScreenRect, viewportScreen);
            if (!visible) {
                metrics.recordBlockVisibility(db.blockId(), false, false);
                continue;
            }

            StaticLayout layout = typesetter.getCachedOrBuild(mb);
            if (layout == null || layout.getLineCount() == 0) {
                metrics.recordBlockVisibility(db.blockId(), true, false);
                continue;
            }

            viewportClipLocal.set(
                    viewportScreen.left - ox,
                    viewportScreen.top - oy,
                    viewportScreen.right - ox,
                    viewportScreen.bottom - oy
            );

            boolean drawn = false;
            int saveCount = canvas.save();
            try {
                if (canvas.clipRect(viewportClipLocal)) {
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

                    float textX = db.docLeft() - sx - ox;
                    float textY = db.docTop() - sy + place.dy() - oy;
                    if (db.uiControl() && mb.layoutHeightPx() < db.docHeight()) {
                        textY += (db.docHeight() - mb.layoutHeightPx()) * 0.5f;
                    }
                    canvas.translate(textX, textY);
                    layout.draw(canvas);
                    drawn = true;
                }
            } finally {
                canvas.restoreToCount(saveCount);
            }

            metrics.recordBlockVisibility(db.blockId(), true, drawn);
            if (!drawn) continue;

            Rect claimed = new Rect(maskScreenRect);
            if (claimed.intersect(viewportScreen)) {
                publishedMasks[publishedLen++] = claimed.left;
                publishedMasks[publishedLen++] = claimed.top;
                publishedMasks[publishedLen++] = claimed.right;
                publishedMasks[publishedLen++] = claimed.bottom;
            }
            renderedCount++;
            // 未消解碰撞保持原位绘制并如实计入遮挡裁切率；整行省略也计入，绝不藏掉译文
            if (place.unresolved() || mb.truncatedWithEllipsis()) {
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
            metrics.recordFrameRenderQuality(renderedCount, cutOrOverlapCount);
        }
    }
}
