package org.feiqlight.android;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

public final class BackgroundAssistService extends AccessibilityService {
    private boolean connected;
    private BackgroundKeepAliveOverlay overlay;

    @Override protected void onServiceConnected() {
        if (overlay != null) overlay.close();
        connected = true;
        overlay = new BackgroundKeepAliveOverlay(this);
        BackgroundRuntime.get(this).assistConnected(this);
    }

    boolean connected() { return connected; }
    boolean overlayActive() { return overlay != null && overlay.active(); }
    String overlayStatus() { return overlay == null ? "等待后台辅助连接" : overlay.status(); }
    void updateOverlay() { if (overlay != null) overlay.update(); }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { }

    private void release() {
        connected = false;
        if (overlay != null) overlay.close();
        overlay = null;
        BackgroundRuntime.get(this).assistDisconnected(this);
    }

    @Override public boolean onUnbind(Intent intent) {
        release();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        release();
        super.onDestroy();
    }
}
