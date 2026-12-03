package de.krichel.espressostoppuhr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;

// Wird vom Wecker des Systems gerufen, wenn der Timer abläuft. Ist die App im Vordergrund,
// klingelt die Seite selbst; sonst kommt eine Benachrichtigung mit dem Telefon-Klingelton.
public class AlarmReceiver extends BroadcastReceiver {
    static final String CHANNEL = "timer_alarm";
    static final int NOTIF_ID = 1;

    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context ctx, Intent intent) {
        if (MainActivity.visible) return;
        try {
            Intent svc = new Intent(ctx, AlarmService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc); else ctx.startService(svc);
            return;
        } catch (Exception ignored) {
            // Fallback: Benachrichtigung mit Ton
        }
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        Uri sound = Uri.parse("android.resource://" + ctx.getPackageName() + "/raw/ring");

        Intent open = new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("alarm", true);
        PendingIntent pi = PendingIntent.getActivity(ctx, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Timer", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Klingeln, wenn der Timer abgelaufen ist");
            ch.setSound(sound, new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            ch.enableVibration(true);
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(ctx, CHANNEL);
            b.setTimeoutAfter(180000);
        } else {
            b = new Notification.Builder(ctx);
            b.setSound(sound, AudioManager.STREAM_ALARM);
            b.setVibrate(new long[]{0, 500, 300, 500});
            b.setPriority(Notification.PRIORITY_HIGH);
        }
        b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Timer abgelaufen")
                .setContentText("Zum Beenden antippen")
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setAutoCancel(true);
        Notification n = b.build();
        n.flags |= Notification.FLAG_INSISTENT;   // Ton wiederholen, bis die Benachrichtigung beendet wird
        nm.notify(NOTIF_ID, n);
    }
}
