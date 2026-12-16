package de.krichel.espressostoppuhr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.content.SharedPreferences;
import android.net.Uri;

// Spielt den Klingelton selbst (Alarm-Lautstärke) und zeigt eine Benachrichtigung zum Beenden.
// Läuft als Vordergrunddienst, damit der Ton auch bei gesperrtem Bildschirm zuverlässig kommt.
public class AlarmService extends Service {
    static final String CHANNEL = "timer_alarm2";
    static final String CHANNEL_RUN = "timer_run";
    private boolean ringing = false;
    private Notification lastRing = null;
    private long end = 0;
    private MediaPlayer mp;
    private PowerManager.WakeLock wl;
    private final Handler h = new Handler(Looper.getMainLooper());

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    @SuppressWarnings("deprecation")
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent == null ? "ring" : String.valueOf(intent.getAction());
        if (act.equals("stop")) { stopSelf(); return START_NOT_STICKY; }
        if (act.equals("quiet")) { if (ringing || end == 0) stopSelf(); return START_NOT_STICKY; }
        // Wer startForegroundService() ruft, verlangt startForeground() – sonst stürzt die App ab
        if (act.equals("run")) {
            if (ringing && lastRing != null) { try { startForeground(AlarmReceiver.NOTIF_ID, lastRing); } catch (Exception e) { stopSelf(); } return START_NOT_STICKY; }
            runMode(intent.getLongExtra("end", 0)); return START_NOT_STICKY;
        }
        if (ringing) {
            if (lastRing != null) { try { startForeground(AlarmReceiver.NOTIF_ID, lastRing); } catch (Exception e) { stopSelf(); } }
            return START_NOT_STICKY;
        }
        ringing = true;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("alarm", true);
        PendingIntent pi = PendingIntent.getActivity(this, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Timer", NotificationManager.IMPORTANCE_HIGH);
            ch.setSound(null, null);       // der Ton kommt vom Dienst
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this).setPriority(Notification.PRIORITY_HIGH);
        }
        b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Timer abgelaufen")
                .setContentText("Zum Beenden antippen")
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setOngoing(true);
        Notification n = b.build();
        lastRing = n;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(AlarmReceiver.NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(AlarmReceiver.NOTIF_ID, n);
            }
        } catch (Exception e) {
            nm.notify(AlarmReceiver.NOTIF_ID, n);
            ringing = false; stopSelf(); return START_NOT_STICKY;
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kaffeeuhr:alarm");
            wl.acquire(190000);
            AudioAttributes aa = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
            SharedPreferences sp = getSharedPreferences("kaffeeuhr", MODE_PRIVATE);
            String uri = sp.getString("ring_uri", "");
            if (!uri.isEmpty()) {
                try {
                    mp = new MediaPlayer();
                    mp.setAudioAttributes(aa);
                    mp.setDataSource(this, Uri.parse(uri));
                    mp.prepare();
                } catch (Exception e) {
                    try { mp.release(); } catch (Exception ignored) { }
                    mp = null;
                }
            }
            if (mp == null) mp = MediaPlayer.create(this, R.raw.ring, aa, 0);
            if (mp != null) { mp.setLooping(true); mp.start(); }
            if (sp.getBoolean("vib", true)) {
                Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                long[] pat = {0, 600, 400};
                if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pat, 0), aa);
                else v.vibrate(pat, 0, aa);
            }
        } catch (Exception ignored) {
        }
        h.postDelayed(this::stopSelf, 180000);
        return START_NOT_STICKY;
    }

    // Timer läuft: Dauerbenachrichtigung mit Countdown in der Statuszeile; hält die App am Leben
    @SuppressWarnings("deprecation")
    private void runMode(long endMs) {
        if (ringing) return;
        end = endMs;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        PendingIntent pi = PendingIntent.getActivity(this, 4,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_RUN, "Timer läuft", NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(this, CHANNEL_RUN);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Timer läuft")
                .setContentText("Zum Öffnen antippen")
                .setWhen(endMs).setShowWhen(true).setUsesChronometer(true)
                .setOngoing(true).setContentIntent(pi);
        if (Build.VERSION.SDK_INT >= 24) b.setChronometerCountDown(true);
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(AlarmReceiver.NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(AlarmReceiver.NOTIF_ID, n);
        } catch (Exception e) {
            stopSelf(); return;
        }
        // Zusätzlich zum Systemwecker: selbst klingeln, falls die App nicht im Vordergrund ist
        h.removeCallbacksAndMessages(null);
        h.postDelayed(() -> {
            if (!MainActivity.visible && !ringing) {
                try { startService(new Intent(this, AlarmService.class)); } catch (Exception ignored) { }
            }
        }, Math.max(0, endMs - System.currentTimeMillis()));
    }

    @Override
    public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        try { if (mp != null) { mp.stop(); mp.release(); } } catch (Exception ignored) { }
        try { ((Vibrator) getSystemService(VIBRATOR_SERVICE)).cancel(); } catch (Exception ignored) { }
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
