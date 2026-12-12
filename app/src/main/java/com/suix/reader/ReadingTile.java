package com.suix.reader;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

public final class ReadingTile extends TileService {
    @Override public void onStartListening() {
        super.onStartListening();
        refreshTile();
    }

    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    @Override public void onClick() {
        super.onClick();
        if (SettingsStore.granted(this)
                && (!SettingsStore.firstActivation(this) || !SettingsStore.online(this))) {
            SettingsStore.setActive(this, !SettingsStore.active(this));
            refreshTile();
            return;
        }
        Intent intent = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE));
        } else {
            startActivityAndCollapse(intent);
        }
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean active = SettingsStore.active(this);
        tile.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(active ? "翻译中" : "已暂停");
        tile.updateTile();
    }
}
