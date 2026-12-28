package dev.ghostroot.boot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        Log.i("GhostBoot", "receive " + i.getAction());
        c.startForegroundService(new Intent(c, HoldService.class));
    }
}
