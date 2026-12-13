package com.suix.reader;

/** Physical pixels. The overlay and focused window can have different origins. */
final class ScreenCoordinates {
    private int x, y, width, height, left, top, right, bottom;

    boolean update(int x, int y, int width, int height, int l, int t, int r, int b) {
        l = Math.max(x, l);
        t = Math.max(y, t);
        r = Math.min(x + width, r);
        b = Math.min(y + height, b);
        if (this.x == x && this.y == y && this.width == width && this.height == height
                && left == l && top == t && right == r && bottom == b) return false;
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        left = l;
        top = t;
        right = r;
        bottom = b;
        return true;
    }

    long overlayRect() { return DiagnosticsRecorder.packedRect(x, y, x + width, y + height); }
    long viewportRect() { return DiagnosticsRecorder.packedRect(left, top, right, bottom); }
    int localX(int screenX) { return screenX - x; }
    int localY(int screenY) { return screenY - y; }
    int left() { return left; }
    int top() { return top; }
    int right() { return right; }
    int bottom() { return bottom; }

    // Each scroll container owns an independent content origin. Keep offscreen
    // coordinates intact so that clipping cannot pin a paragraph to an edge.
    static final class Axis {
        private long origin;
        Axis(int top) { origin = top; }
        long originY() { return origin; }
        void move(int dy) { origin += dy; }
        long contentY(int screenY) { return screenY - origin; }
        int screenY(long contentY) { return (int)(origin + contentY); }
    }
}
