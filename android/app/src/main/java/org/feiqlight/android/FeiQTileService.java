package org.feiqlight.android;

import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;
import java.io.IOException;

public final class FeiQTileService extends TileService {
    private static FeiQTileService listening;
    private int clickGeneration;

    static void refreshListening() {
        if (listening != null) listening.refresh();
    }

    @Override public void onTileAdded() { refresh(); }

    @Override public void onStartListening() {
        listening = this;
        BackgroundRuntime.get(this).recover();
        refresh();
    }

    @Override public void onStopListening() {
        if (listening == this) listening = null;
    }

    @Override public void onDestroy() {
        clickGeneration++;
        if (listening == this) listening = null;
        super.onDestroy();
    }

    void refresh() {
        Tile tile = getQsTile();
        if (tile == null) return;
        I18n.load(this);
        BackgroundRuntime runtime = BackgroundRuntime.get(this);
        String status = I18n.dynamic(runtime.status());
        tile.setLabel(I18n.t("飞Q"));
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_notify));
        tile.setState(runtime.active() ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(status);
        if (Build.VERSION.SDK_INT >= 30) tile.setStateDescription(status);
        tile.setContentDescription(I18n.t("飞Q") + "，" + status);
        tile.updateTile();
    }

    @Override public void onClick() {
        int request = ++clickGeneration;
        Runnable action = () -> {
            if (request != clickGeneration) return;
            BackgroundRuntime runtime = BackgroundRuntime.get(this);
            if (runtime.busy() && !runtime.enabled()) return;
            if (!runtime.bound() && !runtime.enabled() && !runtime.canRecoverAssist()) {
                openSettings();
                return;
            }
            try {
                if (runtime.enabled() && runtime.sameBoot() && !runtime.canRetry()) runtime.setEnabled(false);
                else if (!runtime.bound() && !runtime.canRecoverAssist()) openSettings();
                else runtime.setEnabled(true);
            } catch (IOException failure) {
                Toast.makeText(this, failure.getMessage(), Toast.LENGTH_LONG).show();
                openSettings();
            }
            refresh();
        };
        if (isLocked()) unlockAndRun(action);
        else action.run();
    }

    private void openSettings() {
        Intent intent = new Intent(this, MainActivity.class).setAction(BackgroundRuntime.PAGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pending = PendingIntent.getActivity(this, 86, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pending);
        } else {
            openLegacySettings(intent);
        }
    }

    // API 26–33 没有 PendingIntent 重载；调用方已按运行系统版本分支。
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    private void openLegacySettings(Intent intent) { startActivityAndCollapse(intent); }
}
