package app.qingyi.render;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.view.SurfaceControl;
import app.qingyi.tracking.Box;
import app.qingyi.tracking.Scene.*;
import java.util.*;

/** No View, input channel, screen-sized buffer or touch listener. Main thread only. */
public final class WindowLayers implements AutoCloseable {
    private record Layer(SurfaceControl control, Box ink, Box whole, Box visible) {}
    private final Map<Key,Layer> live = new HashMap<>();
    private final AccessibilityService owner;
    private SurfaceControl root;

    public WindowLayers(AccessibilityService owner) { this.owner = owner; }

    public boolean contains(Key key) { return live.containsKey(key); }

    public void commit(int window, List<Anchor> anchors, Map<Key,Typesetter.Patch> ready) {
        if (root == null && ready.isEmpty()) return;
        Set<Key> keep = new HashSet<>();
        List<SurfaceControl> detached = new ArrayList<>();
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
            if (root == null) {
                root = new SurfaceControl.Builder().setName("Qingyi").setHidden(true).build();
                owner.attachAccessibilityOverlayToWindow(window,root);
                tx.setLayer(root,Integer.MAX_VALUE).setVisibility(root,true);
            }
            for (Anchor a : anchors) {
                Key key = a.key();
                Box whole = a.whole(), visible = a.visible();
                Layer old = live.get(key);
                Typesetter.Patch patch = ready.get(key);
                if (patch == null && old == null) continue;
                if (patch == null && (old.whole().width() != whole.width()
                        || old.whole().height() != whole.height())) continue;
                keep.add(key);
                if (patch == null && old.whole().equals(whole) && old.visible().equals(visible)) continue;
                SurfaceControl child = old == null
                        ? new SurfaceControl.Builder().setName("Qingyi text").setParent(root).setHidden(true).build()
                        : old.control();
                Box ink = patch == null ? old.ink() : patch.box();
                live.put(key,new Layer(child,ink,whole,visible));
                if (patch != null) tx.setBuffer(child,patch.buffer());
                int x = whole.left()+ink.left(), y = whole.top()+ink.top();
                Box crop = new Box(visible.left()-x,visible.top()-y,visible.right()-x,visible.bottom()-y)
                        .inside(new Box(0,0,ink.width(),ink.height()));
                tx.setPosition(child,x,y).setVisibility(child,crop.valid());
                if (crop.valid()) tx.setCrop(child,new Rect(crop.left(),crop.top(),crop.right(),crop.bottom()));
            }
            for (Key k : new ArrayList<>(live.keySet())) {
                if (keep.contains(k)) continue;
                SurfaceControl child = live.remove(k).control();
                tx.setVisibility(child,false).reparent(child,null);
                detached.add(child);
            }
            tx.apply();
        } finally { detached.forEach(SurfaceControl::release); }
    }

    @Override public void close() {
        if (root == null) return;
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
            tx.setVisibility(root,false).reparent(root,null).apply();
        } finally {
            for (Layer layer : live.values()) layer.control().release();
            live.clear();
            root.release();
            root = null;
        }
    }
}
