package app.qingyi.tracking;

import java.util.List;

public record Scene(int window, int width, int height, List<Reading> readings, List<Box> obstacles) {
    // Text is part of identity. RecyclerView can reuse a node for unrelated content.
    public record Key(String node, String text) {}
    public record Reading(Key key, Box bounds, Box viewport, int nativeHeight) {}
    public record Anchor(Key key, Box whole, Box visible) {}
}
