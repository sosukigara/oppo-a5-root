package dev.ghostroot.boot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

public class HoldService extends Service {
    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("ghost", "ghost", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, "ghost");
        } else {
            b = new Notification.Builder(this);
        }
        startForeground(1, b.setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("ghostboot").setContentText("holding").build());
        final String dir = getFilesDir().getAbsolutePath();
        final android.content.Context c = getApplicationContext();
        new Thread(new Runnable() { public void run() { GhostBoot.start(c, dir); } }, "ghostboot").start();
    }
    @Override public int onStartCommand(Intent i, int f, int id) { return START_STICKY; }
    @Override public IBinder onBind(Intent i) { return null; }
}
