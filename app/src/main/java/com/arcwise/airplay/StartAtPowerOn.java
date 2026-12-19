package com.arcwise.airplay;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityEvent;

/**
 * Starts AirPlay at power-on. TCL firmware withholds the boot broadcasts from apps it did not ship, but Android
 * binds enabled accessibility services itself while it starts. This one asks for no events and cannot read the
 * screen (canRetrieveWindowContent is false, and the event mask is cleared on connect).
 * Enable: TV Settings > Device Preferences > Accessibility > AirPlay.
 */
public class StartAtPowerOn extends AccessibilityService {
    @Override protected void onServiceConnected() {
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) { info.eventTypes = 0; setServiceInfo(info); }
        if (!AirPlayService.running) {
            try { AirPlayService.start(this); android.util.Log.i("AirPlayBoot", "started AirPlay at power-on"); }
            catch (Exception e) { android.util.Log.e("AirPlayBoot", "could not start AirPlay", e); }
        }
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) { }
    @Override public void onInterrupt() { }
}
