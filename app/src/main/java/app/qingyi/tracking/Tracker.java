package app.qingyi.tracking;

import java.util.*;
import static app.qingyi.tracking.Scene.*;

/** Reconstruct full blocks before cropping. Never integrate deltas or a velocity. */
public final class Tracker {
    private final Map<Key, Anchor> previous = new HashMap<>();

    public List<Anchor> measure(Scene scene) {
        List<Anchor> anchors = new ArrayList<>();
        Set<Key> seen = new HashSet<>();
        for (Reading r : scene.readings()) {
            Box b = r.bounds(), v = r.viewport();
            Box visible = b.inside(v);
            if (!visible.valid() || visible.width() != b.width() || !seen.add(r.key())) continue;
            Anchor last = previous.get(r.key());
            boolean top = b.top() <= v.top(), bottom = b.bottom() >= v.bottom();
            int height = b.height();
            if (top || bottom) {
                if (r.nativeHeight() > height) height = r.nativeHeight();
                else if (r.nativeHeight() <= 0 && last != null && last.whole().width() == b.width())
                    height = Math.max(height, last.whole().height());
            }
            // A fixed scroll view filling the viewport has no observable internal offset.
            if (top && bottom || height > v.height() || height <= 0) continue;
            int y = top ? b.bottom() - height : b.top();
            Box whole = new Box(b.left(), y, b.right(), y + height);
            if (!whole.inside(v).equals(visible)) continue;
            if (scene.obstacles().stream().anyMatch(visible::intersects)) continue;
            anchors.add(new Anchor(r.key(), whole, visible));
        }
        // Retain established nodes over a transient duplicate. Never stack two masks.
        anchors.sort(Comparator.comparing(a -> !previous.containsKey(a.key())));
        previous.clear();
        List<Anchor> result = new ArrayList<>();
        for (Anchor a : anchors) {
            if (result.stream().anyMatch(x -> x.visible().intersects(a.visible()))) continue;
            result.add(a);
            previous.put(a.key(), a);
        }
        return List.copyOf(result);
    }

    public void reset() { previous.clear(); }
}
