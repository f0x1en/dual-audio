package io.github.f0x1en.dualaudio;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;

// Instagram can lower already silent media without generating any volume broadcast.
// Handle physical keys before the foreground app, including each hold repeat.
public final class VolumeKeys extends AccessibilityService {
    private static VolumeKeys connected;
    // the input filter sees no key repeats, so a held key repeats here, at the system's key repeat rate
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int direction;
    private final Runnable repeat = new Runnable() {
        @Override
        public void run() {
            adjust(direction);
            handler.postDelayed(this, ViewConfiguration.getKeyRepeatDelay());
        }
    };

    @Override
    protected void onServiceConnected() {
        connected = this;
        updateFiltering();
    }

    @Override
    public void onDestroy() {
        if (connected == this) {
            connected = null;
        }
        super.onDestroy();
    }

    static boolean enabled() {
        return connected != null;
    }

    static void updateFiltering() {
        if (connected == null) {
            return;
        }
        AccessibilityServiceInfo info = connected.getServiceInfo();
        if (info != null) {
            info.flags = HostService.running ? AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS : 0;
            connected.setServiceInfo(info);
        }
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        HostService host = HostService.instance;
        if (!HostService.running || host == null || host.session == null) {
            return false;
        }
        int key = event.getKeyCode();
        if (key != KeyEvent.KEYCODE_VOLUME_UP && key != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false;
        }
        handler.removeCallbacks(repeat);
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            direction = key == KeyEvent.KEYCODE_VOLUME_UP ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
            adjust(direction);
            handler.postDelayed(repeat, ViewConfiguration.getKeyRepeatTimeout());
        }
        return true;
    }

    private static void adjust(int direction) {
        HostService host = HostService.instance;
        if (HostService.running && host != null && host.session != null) {
            // through the session, not the provider, so the system shows the "Synced Audio" slider
            host.session.getController().adjustVolume(direction, AudioManager.FLAG_SHOW_UI);
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}
}
