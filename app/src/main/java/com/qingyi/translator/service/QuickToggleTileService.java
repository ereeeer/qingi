package com.qingyi.translator.service;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import com.qingyi.translator.translation.SettingsRepository;

/**
 * 系统下拉控制中心快捷磁贴：零界面打扰一键启停原位翻译。
 */
public final class QuickToggleTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        syncTileState();
    }

    @Override
    public void onClick() {
        super.onClick();
        SettingsRepository repo = new SettingsRepository(this);
        repo.setTranslationEnabled(!repo.isTranslationEnabled());
        syncTileState();
    }

    private void syncTileState() {
        Tile tile = getQsTile();
        if (tile == null) return;
        SettingsRepository repo = new SettingsRepository(this);
        if (!QingyiAccessibilityService.isConnected()) {
            tile.setState(Tile.STATE_UNAVAILABLE);
        } else {
            tile.setState(repo.isTranslationEnabled() ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        }
        tile.updateTile();
    }
}
