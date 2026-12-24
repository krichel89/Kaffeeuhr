package de.krichel.espressostoppuhr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * Vordergrunddienst des Timers. Zwei Zustände: "läuft" (Benachrichtigung mit Countdown)
 * und "klingelt" (Ton und Vibration in Alarm-Lautstärke, bis jemand stoppt, höchstens 3 min).
 *
 * Beendet wird er nur über Aufträge an ihn selbst (STOP, IDLE), nie über stopService():
 * Android lässt die App abstürzen, wenn ein Dienst endet, bevor er startForeground() rufen konnte.
 */
public class AlarmService extends Service {
    static final String RUN = "run";     // Timer laufen; Extra "ends" = Endzeiten in ms
    static final String RING = "ring";   // jetzt klingeln
    static final String STOP = "stop";   // Klingeln beenden; weitere laufende Timer bleiben
    static final String IDLE = "idle";   // kein Timer läuft mehr (ein Klingeln geht weiter)

    private static final String CHANNEL_RING = "timer_alarm2", CHANNEL_RUN = "timer_run";
    private static final int ID_RUN = 1, ID_RING = 2;
    private static final long RING_MAX = 180_000;

    private static volatile boolean ringing = false, stopRequested = false;
    private static volatile long[] ends = {};

    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable selfRing = () -> { if (!MainActivity.visible) startRinging(); };
    private final Runnable timeout = () -> { stopRinging(); showNextOrFinish(-1); };
    private MediaPlayer mp;
    private PowerManager.WakeLock wl;

    /** Klingelt es gerade (und wurde noch nicht gestoppt)? */
    static boolean isRinging() { return ringing && !stopRequested; }

    static Intent intent(Context c, String action) {
        return new Intent(c, AlarmService.class).setAction(action);
    }

    /** RUN und RING: Start als Vordergrunddienst. */
    static void startForegroundAction(Context c, Intent i) {
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    /** STOP und IDLE. Aus dem Hintergrund ohne laufenden Dienst verboten, dann gibt es auch nichts zu beenden. */
    static void send(Context c, String action) {
        if (STOP.equals(action)) stopRequested = true;
        try { c.startService(intent(c, action)); } catch (IllegalStateException ignored) { }
    }

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent == null || intent.getAction() == null ? IDLE : intent.getAction();
        switch (act) {
            case RUN:
                long[] e = intent.getLongArrayExtra("ends");
                ends = e == null ? new long[0] : e;
                if (ringing) foreground(ID_RING, ringNotification()); else showRunning(nextEnd());
                break;
            case RING:
                if (ringing) foreground(ID_RING, ringNotification()); else startRinging();
                break;
            case STOP:
                stopRinging();
                showNextOrFinish(startId);
                break;
            default:
                ends = new long[0];
                if (!ringing) finish(startId);
        }
        return START_NOT_STICKY;
    }

    private static long nextEnd() {
        long now = System.currentTimeMillis(), min = Long.MAX_VALUE;
        for (long e : ends) if (e > now) min = Math.min(min, e);
        return min == Long.MAX_VALUE ? now : min;
    }

    private void showNextOrFinish(int startId) {
        long now = System.currentTimeMillis();
        for (long e : ends) if (e > now) { showRunning(nextEnd()); return; }
        finish(startId);
    }

    @SuppressWarnings("deprecation")
    private void finish(int startId) {
        h.removeCallbacksAndMessages(null);
        stopForeground(true);
        if (startId < 0) stopSelf(); else stopSelf(startId);   // mit Nummer: ein schon wartender Start bleibt gültig
    }

    private void foreground(int id, Notification n) {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(id, n);
        } catch (RuntimeException e) {
            getSystemService(NotificationManager.class).notify(id, n);
        }
    }

    @SuppressWarnings("deprecation")
    private Notification.Builder builder(String channel, String name, int importance) {
        if (Build.VERSION.SDK_INT < 26) return new Notification.Builder(this);
        NotificationChannel ch = new NotificationChannel(channel, name, importance);
        ch.setSound(null, null);           // Ton und Vibration kommen vom Dienst
        ch.enableVibration(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
        return new Notification.Builder(this, channel);
    }

    private PendingIntent openApp(int code, String extra) {
        Intent i = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (extra != null) i.putExtra(extra, true);
        return PendingIntent.getActivity(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void showRunning(long end) {
        foreground(ID_RUN, builder(CHANNEL_RUN, "Timer läuft", NotificationManager.IMPORTANCE_LOW)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Timer läuft")
                .setContentText("Zum Öffnen antippen")
                .setWhen(end).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
                .setOngoing(true)
                .setContentIntent(openApp(4, null))
                .build());
        // Zusätzlich zum Systemwecker selbst klingeln, falls die App nicht im Vordergrund ist
        h.removeCallbacks(selfRing);
        h.postDelayed(selfRing, Math.max(0, end - System.currentTimeMillis()));
    }

    @SuppressWarnings("deprecation")
    private Notification ringNotification() {
        PendingIntent stop = PendingIntent.getService(this, 6, intent(this, STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return builder(CHANNEL_RING, "Timer", NotificationManager.IMPORTANCE_HIGH)
                .setPriority(Notification.PRIORITY_MAX)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Timer abgelaufen")
                .setContentText("Zum Beenden antippen")
                .setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openApp(2, "stopRing"))
                .setFullScreenIntent(openApp(5, "alarm"), true)
                .addAction(new Notification.Action.Builder((Icon) null, "Stopp", stop).build())
                .setOngoing(true)
                .build();
    }

    private void startRinging() {
        if (ringing) return;
        ringing = true;
        stopRequested = false;
        h.removeCallbacks(selfRing);
        foreground(ID_RING, ringNotification());
        wl = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kaffeeuhr:alarm");
        wl.acquire(RING_MAX + 10_000);
        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
        SharedPreferences sp = getSharedPreferences("kaffeeuhr", MODE_PRIVATE);
        mp = open(sp.getString("ring_uri", ""), aa);
        if (mp == null) mp = MediaPlayer.create(this, R.raw.ring, aa, 0);
        if (mp != null) { mp.setLooping(true); mp.start(); }
        if (sp.getBoolean("vib", true)) vibrate(aa);
        h.postDelayed(timeout, RING_MAX);
    }

    /** Gewählter Ton des Geräts; null, wenn keiner gewählt ist oder er sich nicht abspielen lässt. */
    private MediaPlayer open(String uri, AudioAttributes aa) {
        if (uri.isEmpty()) return null;
        MediaPlayer p = new MediaPlayer();
        try {
            p.setAudioAttributes(aa);
            p.setDataSource(this, Uri.parse(uri));
            p.prepare();
            return p;
        } catch (Exception e) {
            p.release();
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private void vibrate(AudioAttributes aa) {
        Vibrator v = getSystemService(Vibrator.class);
        long[] pattern = {0, 600, 400};
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, 0), aa);
        else v.vibrate(pattern, 0, aa);
    }

    private void stopRinging() {
        h.removeCallbacks(timeout);
        if (mp != null) { mp.release(); mp = null; }
        if (ringing) getSystemService(Vibrator.class).cancel();
        if (wl != null && wl.isHeld()) wl.release();
        wl = null;
        ringing = false;
    }

    @Override
    public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        stopRinging();
        super.onDestroy();
    }
}
