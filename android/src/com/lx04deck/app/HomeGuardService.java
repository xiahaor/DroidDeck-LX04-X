package com.lx04deck.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * Keeps the process alive while DroidDeck is the device Home app.
 * MicoLauncher's gesture handler finishes our activity and the system then reaps the
 * now-empty process; a foreground service pins the process so the activity can be
 * re-fronted. Started/stopped from MainActivity when the Home role is active.
 */
public class HomeGuardService extends Service {

    private static final String CHANNEL_ID = "home_guard";
    private static final int NOTIF_ID = 47;

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && android.os.Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "桌面守护", NotificationManager.IMPORTANCE_MIN);
            ch.setDescription("保持 DroidDeck 作为系统桌面常驻");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification n;
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            n = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("DroidDeck 桌面运行中")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setOngoing(true)
                    .build();
        } else {
            n = new Notification.Builder(this)
                    .setContentTitle("DroidDeck 桌面运行中")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setOngoing(true)
                    .build();
        }
        startForeground(NOTIF_ID, n);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
