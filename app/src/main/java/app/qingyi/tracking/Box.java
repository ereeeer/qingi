package app.qingyi.tracking;

/** Integer pixels in the target window. Right and bottom are exclusive. */
public record Box(int left, int top, int right, int bottom) {
    public int width() { return right - left; }
    public int height() { return bottom - top; }
    public boolean valid() { return width() > 0 && height() > 0; }
    public boolean intersects(Box b) {
        return right > b.left && left < b.right && bottom > b.top && top < b.bottom;
    }
    public Box inside(Box b) {
        return new Box(Math.max(left,b.left), Math.max(top,b.top),
                Math.min(right,b.right), Math.min(bottom,b.bottom));
    }
}
