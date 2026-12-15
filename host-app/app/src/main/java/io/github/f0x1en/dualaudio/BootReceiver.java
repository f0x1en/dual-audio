package io.github.f0x1en.dualaudio;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

// The phone restarted while syncing: give back the media volume.
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            HostService.restoreVolume(ctx);
        }
    }
}
