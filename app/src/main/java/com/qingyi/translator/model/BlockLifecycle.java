package com.qingyi.translator.model;

/**
 * 严格单向原子显隐状态机：
 * DISCOVERED -> MEASURED -> MOUNTED -> UNMOUNTED
 * 一旦进入 MOUNTED，滚动与短暂节点失联期间严禁退回 DISCOVERED，从架构上消灭中英文高频交替与空白遮罩。
 */
public enum BlockLifecycle {
    DISCOVERED,
    MEASURED,
    MOUNTED,
    UNMOUNTED;

    public boolean canTransitionTo(BlockLifecycle next) {
        if (next == null) return false;
        return switch (this) {
            case DISCOVERED -> next == MEASURED || next == UNMOUNTED;
            case MEASURED -> next == MOUNTED || next == UNMOUNTED;
            case MOUNTED -> next == UNMOUNTED;
            case UNMOUNTED -> false;
        };
    }
}
