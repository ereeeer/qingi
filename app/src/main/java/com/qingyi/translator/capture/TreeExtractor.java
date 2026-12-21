package com.qingyi.translator.capture;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import com.qingyi.translator.model.DocumentBlock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 无障碍窗口与语义树分层抓取器：
 * 1. 分离目标窗口与上层遮挡窗口（弹窗/键盘/通知栏 -> upperWindowMasks）；
 * 2. 将页面划分为滚动容器（ScrollContainer）与静态顶底栏/悬浮控件（clipOutRects）；
 * 3. 在容器文档坐标系下生成 DocumentBlock，并为每个活跃容器提取最多 2 个未截断哨兵节点供 <3ms 极速锚定。
 */
public final class TreeExtractor {

    public record SentinelProbe(
            int containerId,
            AccessibilityNodeInfo node,
            String normalizedKey,
            int docTop,
            int unclippedHeight
    ) {}

    public record ExtractionResult(
            boolean sensitiveScreenBlocked,
            int windowId,
            String packageName,
            Rect windowBounds,
            List<Rect> upperWindowMasks,
            Map<Integer, Rect> containerViewports,
            List<Rect> staticChromeClipOuts,
            List<DocumentBlock> discoveredBlocks,
            List<SentinelProbe> sentinels
    ) {}

    private record RawCandidate(
            int containerId,
            int nodeHash,
            AccessibilityNodeInfo nodeRef,
            String sourceText,
            String normalizedKey,
            Rect screenBounds,
            Rect containerClip,
            boolean uiControl,
            boolean unclippedVertically
    ) {}

    public ExtractionResult extract(
            List<AccessibilityWindowInfo> windows,
            AccessibilityNodeInfo fallbackRoot,
            Map<Integer, Float> currentContainerScrollY,
            Set<String> excludedPackages,
            int screenWidth,
            int screenHeight,
            long nowNanos
    ) {
        AccessibilityWindowInfo targetWin = null;
        List<Rect> upperMasks = new ArrayList<>();
        Rect winBounds = new Rect(0, 0, screenWidth, screenHeight);

        if (windows != null && !windows.isEmpty()) {
            for (AccessibilityWindowInfo w : windows) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                String pkg = r != null && r.getPackageName() != null ? r.getPackageName().toString() : "";
                if (PrivacyGuard.isOwnUntranslatableWindow(pkg, w.getTitle())) continue;
                if (targetWin == null || w.isActive() || w.getLayer() > targetWin.getLayer()) {
                    targetWin = w;
                }
            }
            if (targetWin != null) {
                targetWin.getBoundsInScreen(winBounds);
                int targetLayer = targetWin.getLayer();
                for (AccessibilityWindowInfo w : windows) {
                    if (w.getId() == targetWin.getId()) continue;
                    if (w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue;
                    if (w.getLayer() > targetLayer) {
                        Rect b = new Rect();
                        w.getBoundsInScreen(b);
                        if (!b.isEmpty()) upperMasks.add(b);
                    }
                }
            }
        }

        AccessibilityNodeInfo root = targetWin != null ? targetWin.getRoot() : fallbackRoot;
        if (root == null) {
            return emptyResult(false, -1, "", winBounds, upperMasks);
        }
        int windowId = targetWin != null ? targetWin.getId() : root.getWindowId();
        String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
        if (PrivacyGuard.isOwnUntranslatableWindow(pkg, targetWin != null ? targetWin.getTitle() : null)) {
            return emptyResult(false, windowId, pkg, winBounds, upperMasks);
        }
        if (PrivacyGuard.isSensitivePackage(pkg, excludedPackages)) {
            return emptyResult(true, windowId, pkg, winBounds, upperMasks);
        }

        Map<Integer, Rect> containerViewports = new HashMap<>();
        containerViewports.put(0, new Rect(winBounds));
        List<Rect> staticChromeClipOuts = new ArrayList<>();
        List<Rect> allSiblingObstacleRects = new ArrayList<>();
        List<RawCandidate> rawCandidates = new ArrayList<>();
        int[] passwordCount = {0};
        int[] numberedWordCount = {0};
        StringBuilder sampleConcat = new StringBuilder(256);

        traverse(root, 0, winBounds, containerViewports, staticChromeClipOuts,
                allSiblingObstacleRects, rawCandidates, passwordCount, numberedWordCount, sampleConcat, 0);

        if (passwordCount[0] > 0 || PrivacyGuard.looksLikeRecoverySeedScreen(numberedWordCount[0], sampleConcat.toString())) {
            return emptyResult(true, windowId, pkg, winBounds, upperMasks);
        }

        rawCandidates.sort(Comparator.<RawCandidate>comparingInt(c -> c.screenBounds.top)
                .thenComparingInt(c -> c.screenBounds.left));

        List<DocumentBlock> blocks = new ArrayList<>(rawCandidates.size());
        Map<Integer, List<SentinelProbe>> sentinelBuckets = new HashMap<>();

        for (int i = 0; i < rawCandidates.size(); i++) {
            RawCandidate c = rawCandidates.get(i);
            float scrollY = currentContainerScrollY != null
                    ? currentContainerScrollY.getOrDefault(c.containerId, 0f) : 0f;
            int sy = Math.round(scrollY);
            int docTop = c.screenBounds.top + sy;
            int docBottom = c.screenBounds.bottom + sy;

            // 计算右侧安全借用栏宽与下方安全最大高度，绝不侵入相邻按钮/控件
            int maxRight = c.containerClip.right - 12;
            int maxBottom = c.containerClip.bottom;
            for (Rect obs : allSiblingObstacleRects) {
                if (obs.equals(c.screenBounds)) continue;
                boolean verticalOverlap = obs.bottom > c.screenBounds.top + 4 && obs.top < c.screenBounds.bottom - 4;
                if (verticalOverlap && obs.left >= c.screenBounds.right - 2) {
                    maxRight = Math.min(maxRight, obs.left - 8);
                }
                boolean horizontalOverlap = obs.right > c.screenBounds.left + 4 && obs.left < Math.max(c.screenBounds.right, maxRight);
                if (horizontalOverlap && obs.top >= c.screenBounds.bottom - 2) {
                    maxBottom = Math.min(maxBottom, obs.top - 4);
                }
            }

            int origW = Math.max(1, c.screenBounds.width());
            int origH = Math.max(1, c.screenBounds.height());
            int safeW = c.uiControl ? origW : Math.max(origW, Math.min(maxRight - c.screenBounds.left, (int) (origW * 1.45f)));
            int safeH = c.uiControl ? origH + 6 : Math.max(origH, Math.min(maxBottom - c.screenBounds.top, origH + 44));
            int estLines = Math.max(1, Math.round(origH / 42f));

            int slot = Math.round(docTop / 24f);
            String blockId = windowId + ":" + c.containerId + ":" + c.normalizedKey.hashCode() + ":" + slot;
            blocks.add(new DocumentBlock(
                    blockId, windowId, c.containerId, c.nodeHash,
                    c.sourceText, c.normalizedKey,
                    c.screenBounds.left, docTop, c.screenBounds.right, docBottom,
                    safeW, safeH, estLines, c.uiControl, false, nowNanos
            ));

            if (c.containerId != 0 && c.unclippedVertically && c.nodeRef != null) {
                List<SentinelProbe> bucket = sentinelBuckets.computeIfAbsent(c.containerId, k -> new ArrayList<>());
                if (bucket.size() < 2) {
                    bucket.add(new SentinelProbe(c.containerId, AccessibilityNodeInfo.obtain(c.nodeRef),
                            c.normalizedKey, docTop, origH));
                }
            }
        }

        List<SentinelProbe> flatSentinels = new ArrayList<>();
        for (List<SentinelProbe> list : sentinelBuckets.values()) {
            flatSentinels.addAll(list);
        }

        return new ExtractionResult(false, windowId, pkg, winBounds, upperMasks,
                containerViewports, staticChromeClipOuts, blocks, flatSentinels);
    }

    private void traverse(
            AccessibilityNodeInfo node,
            int currentContainerId,
            Rect currentClip,
            Map<Integer, Rect> containerViewports,
            List<Rect> staticChromeClipOuts,
            List<Rect> allObstacles,
            List<RawCandidate> outCandidates,
            int[] passwordCount,
            int[] numberedWordCount,
            StringBuilder sampleConcat,
            int depth
    ) {
        if (node == null || depth > 42 || !node.isVisibleToUser()) return;

        if (PrivacyGuard.shouldEvadeNode(node.isPassword(), node.isEditable(), node.getInputType())) {
            if (node.isPassword() || PrivacyGuard.isPasswordInputType(node.getInputType())) {
                passwordCount[0]++;
            }
            Rect eb = new Rect();
            node.getBoundsInScreen(eb);
            if (!eb.isEmpty()) {
                staticChromeClipOuts.add(eb);
                allObstacles.add(eb);
            }
            return;
        }

        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.width() <= 2 || bounds.height() <= 2) return;

        int nextContainerId = currentContainerId;
        Rect nextClip = currentClip;
        CharSequence clsName = node.getClassName();
        String cls = clsName != null ? clsName.toString() : "";

        boolean scrollable = node.isScrollable()
                || cls.contains("RecyclerView") || cls.contains("ScrollView")
                || cls.contains("ListView") || cls.contains("WebView");

        if (scrollable && bounds.height() >= 120 && bounds.width() >= 120) {
            Rect clippedViewport = new Rect(bounds);
            if (clippedViewport.intersect(currentClip)) {
                nextContainerId = computeStableContainerId(node, cls, clippedViewport);
                nextClip = clippedViewport;
                containerViewports.putIfAbsent(nextContainerId, new Rect(clippedViewport));
            }
        }

        CharSequence rawText = node.getText();
        if ((rawText == null || rawText.length() == 0) && cls.contains("View") && node.getChildCount() == 0) {
            // 仅对无子节点的独立标签允许读取 contentDescription，避免容器级聚合描述重复遮盖整个卡片
            if (!node.isClickable() && node.getContentDescription() != null && node.getContentDescription().length() <= 120) {
                rawText = node.getContentDescription();
            }
        }

        if (rawText != null && rawText.length() > 0) {
            String norm = LanguageFilter.normalizeKey(rawText);
            if (!norm.isEmpty()) {
                if (sampleConcat.length() < 220) sampleConcat.append(norm).append(' ');
                if (norm.matches("^\\d{1,2}[.\\s]+[a-z]{3,10}$")) numberedWordCount[0]++;
                allObstacles.add(new Rect(bounds));

                // 位于主滚动容器外的顶栏/底栏/悬浮按钮记录为静态遮挡区，防止滚动译文侵入顶底栏
                if (nextContainerId == 0 && (bounds.height() <= 180) && (node.isClickable() || bounds.top < 260 || bounds.bottom > currentClip.bottom - 260)) {
                    // 顶底栏本身的独立外文按钮仍可作为 containerId=0 静态块翻译，但不允许滚动容器内的译文穿透上来
                }

                if (LanguageFilter.shouldTranslate(norm) && bounds.height() <= currentClip.height() * 0.85f) {
                    Rect visibleBox = new Rect(bounds);
                    if (visibleBox.intersect(nextClip) && visibleBox.width() >= 16 && visibleBox.height() >= 14) {
                        boolean unclippedV = bounds.top > nextClip.top + 3 && bounds.bottom < nextClip.bottom - 3;
                        // 仅接纳尚未被视口严重削去头部的文本块作为新发现锚点，避免把截断残框误记为完整文档高度
                        if (unclippedV || visibleBox.height() >= 36) {
                            boolean uiCtrl = node.isClickable() || node.isCheckable() || cls.contains("Button");
                            int nodeHash = (node.getViewIdResourceName() != null ? node.getViewIdResourceName().hashCode() : 0) * 31 + norm.hashCode();
                            outCandidates.add(new RawCandidate(
                                    nextContainerId, nodeHash, node, rawText.toString(), norm,
                                    unclippedV ? bounds : visibleBox, nextClip, uiCtrl, unclippedV
                            ));
                        }
                    }
                }
            }
        } else if (nextContainerId == 0 && node.isClickable() && bounds.width() <= 220 && bounds.height() <= 220) {
            // 悬浮操作按钮（FAB / 图标按钮）加入镂空保护区
            staticChromeClipOuts.add(new Rect(bounds));
            allObstacles.add(new Rect(bounds));
        }

        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                traverse(child, nextContainerId, nextClip, containerViewports, staticChromeClipOuts,
                        allObstacles, outCandidates, passwordCount, numberedWordCount, sampleConcat, depth + 1);
            }
        }
    }

    private static int computeStableContainerId(AccessibilityNodeInfo node, String cls, Rect viewport) {
        String viewId = node.getViewIdResourceName();
        int h = viewId != null ? viewId.hashCode() : cls.hashCode();
        h = 31 * h + (viewport.left / 32);
        h = 31 * h + (viewport.width() / 32);
        return h == 0 ? 1 : Math.abs(h);
    }

    private static ExtractionResult emptyResult(boolean blocked, int winId, String pkg, Rect winBounds, List<Rect> upper) {
        return new ExtractionResult(blocked, winId, pkg, winBounds, upper,
                Map.of(0, new Rect(winBounds)), List.of(), List.of(), List.of());
    }
}
