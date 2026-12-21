package app.qingyi;

import android.accessibilityservice.AccessibilityService;
import android.content.*;
import android.content.res.Configuration;
import android.view.accessibility.AccessibilityEvent;
import app.qingyi.translation.Engine;
import static android.view.accessibility.AccessibilityEvent.*;

public final class OverlayService extends AccessibilityService {
    static OverlayService connected;
    ReadingSession session;
    private final BroadcastReceiver off = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { stopReading(); }
    };

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        if (connected != this) registerReceiver(off,new IntentFilter(Intent.ACTION_SCREEN_OFF),RECEIVER_NOT_EXPORTED);
        connected = this;
    }

    void startReading(String target, Engine engine) {
        stopReading();
        session = new ReadingSession(this,target,engine);
        session.refresh(false);
    }
    void stopReading() {
        if (session != null) session.close();
        session = null;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (session == null || e == null) return;
        int type = e.getEventType();
        boolean ours = session.target.equals(String.valueOf(e.getPackageName()));
        if (type == TYPE_WINDOWS_CHANGED) { session.refresh(false); return; }
        if (!ours) {
            if (type == TYPE_WINDOW_STATE_CHANGED || type == TYPE_VIEW_FOCUSED)
                session.pause("等待返回目标应用");
            return;
        }
        if (e.isPassword() || e.isAccessibilityDataSensitive()) {
            session.pause("已暂停保护敏感信息");
            return;
        }
        if (type == TYPE_WINDOW_STATE_CHANGED) session.pause("正在核对窗口");
        session.refresh(type == TYPE_VIEW_SCROLLED);
    }
    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (session != null) {
            session.pause("布局已变更");
            session.refresh(false);
        }
    }
    @Override public void onInterrupt() { stopReading(); }
    @Override public boolean onUnbind(Intent intent) {
        stopReading();
        return super.onUnbind(intent);
    }
    @Override public void onDestroy() {
        stopReading();
        if (connected == this) { connected = null; unregisterReceiver(off); }
        super.onDestroy();
    }
}
