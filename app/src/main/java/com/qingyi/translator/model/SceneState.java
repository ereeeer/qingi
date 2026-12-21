package com.qingyi.translator.model;

import android.graphics.Rect;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 单一权威不可变场景快照（Single Source of Truth）。
 * 渲染层每帧仅读取当前原子快照，绝不反向修改跟踪状态，彻底消灭多线程状态竞争。
 */
public record SceneState(
        int sceneEpoch,
        int windowId,
        String packageName,
        boolean darkThemeHint,
        Map<Integer, ContainerTrack> containers,
        List<MountedBlock> mountedBlocks,
        List<Rect> upperWindowMasks,
        int eligibleVisibleBlockCount,
        long committedAtNanos
) {
    public SceneState {
        containers = containers == null ? Collections.emptyMap() : Map.copyOf(containers);
        mountedBlocks = mountedBlocks == null ? Collections.emptyList() : List.copyOf(mountedBlocks);
        upperWindowMasks = upperWindowMasks == null ? Collections.emptyList() : List.copyOf(upperWindowMasks);
    }

    public static SceneState empty() {
        return new SceneState(0, -1, "", false, Collections.emptyMap(),
                Collections.emptyList(), Collections.emptyList(), 0, 0L);
    }

    public boolean isEmpty() {
        return mountedBlocks.isEmpty();
    }
}
