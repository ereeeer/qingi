package app.qingyi.capture;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.graphics.Rect;
import android.os.PowerManager;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.text.style.ImageSpan;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import app.qingyi.tracking.Box;
import app.qingyi.tracking.Scene;
import java.util.*;

import static android.view.accessibility.AccessibilityNodeInfo.*;

/** Worker only. No node or raw event crosses into the render or network queues. */
public final class WindowReader {
    private static final int PREFETCH = FLAG_PREFETCH_DESCENDANTS_HYBRID | FLAG_PREFETCH_UNINTERRUPTIBLE;
    private final AccessibilityService service;
    private final String target;
    private record Visit(AccessibilityNodeInfo node, Box viewport) {}

    public WindowReader(AccessibilityService service, String target) {
        this.service = service;
        this.target = target;
    }

    public Scene read() {
        // A recycled list can detach a child halfway through a traversal. Discard
        // the incomplete snapshot, recheck privacy and resample once, without
        // publishing an intermediate empty frame or selecting a stale node.
        return capture(true);
    }

    private Scene capture(boolean retry) {
        if (Privacy.excluded(target) || service.getSystemService(KeyguardManager.class).isKeyguardLocked()
                || !service.getSystemService(PowerManager.class).isInteractive()) return null;
        service.clearCache();
        AccessibilityWindowInfo active = null;
        for (AccessibilityWindowInfo w : service.getWindows()) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return null;
            if (w.isActive() && w.isFocused() && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION
                    && w.getDisplayId() == Display.DEFAULT_DISPLAY) active = w;
        }
        if (active == null || Privacy.protectedPage(active.getTitle())) return null;
        AccessibilityNodeInfo root = service.getRootInActiveWindow(0);
        if (root == null || root.getWindowId() != active.getId()
                || !target.equals(string(root.getPackageName()))) return null;
        Rect screen = new Rect();
        active.getBoundsInScreen(screen);
        Box window = new Box(0, 0, screen.width(), screen.height());
        if (!window.valid()) return null;
        List<Scene.Reading> readings = new ArrayList<>();
        List<Box> obstacles = new ArrayList<>();
        Deque<Visit> todo = new ArrayDeque<>();
        todo.add(new Visit(root, window));
        int count = 0;
        while (!todo.isEmpty()) {
            if (++count > 400 || Thread.currentThread().isInterrupted()) return null;
            Visit visit = todo.removeFirst();
            AccessibilityNodeInfo n = visit.node();
            if (n.getWindowId() != active.getId() || n.isPassword() || n.isAccessibilityDataSensitive()
                    || (n.isEditable() && n.isFocused())) return null;
            if (!n.isVisibleToUser() && n != root) continue;
            Box b = bounds(n,screen);
            Box viewport = visit.viewport();
            if (n.isScrollable() && b.valid()) viewport = viewport.inside(b);
            String type = string(n.getClassName());
            if (n.isEditable() || type.endsWith("EditText") || type.endsWith("ImageView")
                    || type.endsWith("ImageButton") || type.endsWith("VideoView")
                    || type.endsWith("TextureView") || type.endsWith("SurfaceView")) {
                if (b.valid()) obstacles.add(b);
                continue;
            }
            if (Privacy.protectedPage(n.getContentDescription()) || Privacy.protectedPage(n.getHintText())
                    || Privacy.protectedPage(n.getText())) return null;
            if (n.getChildCount() > 400 - count - todo.size()) return null;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo child = n.getChild(i, PREFETCH);
                if (child == null) return retry ? capture(false) : null;
                todo.addLast(new Visit(child, viewport));
            }
            if (n.getChildCount() != 0 || !b.intersects(viewport) || !b.valid()) continue;
            CharSequence raw = n.getText();
            if (n.isScrollable() || n.isShowingHintText() || n.isCheckable() || raw == null ||
                    !target.equals(string(n.getPackageName())) || embeddedContent(raw)
                    || !(type.endsWith("TextView") || type.endsWith("Button") || type.equals("android.view.View"))) {
                if (n.isClickable() || n.isCheckable()) obstacles.add(b);
                continue;
            }
            String text = raw.toString().strip();
            if (!Privacy.candidate(text)) {
                obstacles.add(b);
                continue;
            }
            String id = n.getUniqueId();
            if (id == null) id = n.getViewIdResourceName() + "/" + n.hashCode();
            // Parent bounds are used only as a full size hint for native text views.
            Rect size = new Rect();
            n.getBoundsInParent(size);
            if (size.width() > b.width() + 1 && type.endsWith("TextView")) continue;
            int h = size.width() == b.width() ? size.height() : 0;
            readings.add(new Scene.Reading(new Scene.Key(id,text), b, viewport, h));
        }
        return new Scene(active.getId(),window.width(),window.height(),
                List.copyOf(readings),List.copyOf(obstacles));
    }

    private static boolean embeddedContent(CharSequence text) {
        return text instanceof Spanned s && (s.getSpans(0,s.length(),ClickableSpan.class).length > 0
                || s.getSpans(0,s.length(),ImageSpan.class).length > 0);
    }
    private static String string(CharSequence s) { return s == null ? "" : s.toString(); }

    private static Box bounds(AccessibilityNodeInfo n, Rect window) {
        Rect r = new Rect();
        n.getBoundsInWindow(r);
        if (r.isEmpty()) {
            n.getBoundsInScreen(r);
            r.offset(-window.left, -window.top);
        }
        return new Box(r.left,r.top,r.right,r.bottom);
    }
}
