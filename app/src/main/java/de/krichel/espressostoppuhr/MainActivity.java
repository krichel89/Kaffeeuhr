package de.krichel.espressostoppuhr;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

public class MainActivity extends Activity {

    private static final int REQ_AUDIO = 1;
    private static final int REQ_NOTIF = 2;
    private static final int REQ_RING = 3;
    static volatile boolean visible = false;   // App ist im Vordergrund: dann klingelt die Seite selbst
    private boolean askedNotif = false;
    private WebView web;
    private PermissionRequest pending;
    private boolean asking;   // Berechtigungsdialog ist gerade offen

    private boolean hasMic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private PendingIntent alarmIntent() {
        return PendingIntent.getBroadcast(this, 1, new Intent(this, AlarmReceiver.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private android.media.MediaPlayer preview;
    private final android.os.Handler previewH = new android.os.Handler(android.os.Looper.getMainLooper());

    private void stopPreviewNow() {
        previewH.removeCallbacksAndMessages(null);
        try { if (preview != null) { preview.stop(); preview.release(); } } catch (Exception ignored) { }
        preview = null;
    }

    private PendingIntent alarmIntent(int i) {
        return PendingIntent.getBroadcast(this, 10 + i, new Intent(this, AlarmReceiver.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent showIntent() {
        Intent i = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 3, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    // Brücke zur Seite: Timer-Alarm, der auch bei geschlossenem Bildschirm und im Hintergrund klingelt
    public class Bridge {
        @JavascriptInterface
        public void setAlarm(String ms) {
            try {
                long at = Long.parseLong(ms);
                AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, showIntent()), alarmIntent());
            } catch (Exception ignored) {
            }
            try {
                Intent svc = new Intent(MainActivity.this, AlarmService.class).setAction("run").putExtra("end", Long.parseLong(ms));
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
            } catch (Exception ignored) {
            }
            runOnUiThread(() -> askNotifications());
        }

        // Endzeiten aller laufenden Timer (ms, kommagetrennt, leer = keine)
        @JavascriptInterface
        public void setAlarms(String csv) {
            try {
                AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                am.cancel(alarmIntent());
                String[] p = csv == null || csv.trim().isEmpty() ? new String[0] : csv.split(",");
                long min = Long.MAX_VALUE;
                for (int i = 0; i < 2; i++) {
                    am.cancel(alarmIntent(i));
                    if (i < p.length) {
                        long at = Long.parseLong(p[i].trim());
                        am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, showIntent()), alarmIntent(i));
                        min = Math.min(min, at);
                    }
                }
                if (p.length == 0) {
                    stopService(new Intent(MainActivity.this, AlarmService.class));
                } else if (MainActivity.visible) {   // Dienst nur aus dem Vordergrund starten (sonst Fehler)
                    Intent svc = new Intent(MainActivity.this, AlarmService.class).setAction("run").putExtra("end", min);
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
                    runOnUiThread(() -> askNotifications());
                }
            } catch (Exception ignored) {
            }
        }

        // Töne des Geräts (Wecker, Klingelton, Benachrichtigung) als JSON [{t:Titel,u:Uri}]
        @JavascriptInterface
        public String listRings() {
            org.json.JSONArray a = new org.json.JSONArray();
            try {
                android.media.RingtoneManager rm = new android.media.RingtoneManager(MainActivity.this);
                rm.setType(android.media.RingtoneManager.TYPE_ALARM | android.media.RingtoneManager.TYPE_RINGTONE
                        | android.media.RingtoneManager.TYPE_NOTIFICATION);
                android.database.Cursor c = rm.getCursor();
                int n = 0;
                while (c != null && c.moveToNext() && n < 300) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("t", c.getString(android.media.RingtoneManager.TITLE_COLUMN_INDEX));
                    o.put("u", rm.getRingtoneUri(c.getPosition()).toString());
                    a.put(o); n++;
                }
            } catch (Exception ignored) {
            }
            return a.toString();
        }

        @JavascriptInterface
        public String getRingUri() {
            return getSharedPreferences("kaffeeuhr", MODE_PRIVATE).getString("ring_uri", "");
        }

        @JavascriptInterface
        public void setRing(String uri) {
            getSharedPreferences("kaffeeuhr", MODE_PRIVATE).edit().putString("ring_uri", uri == null ? "" : uri).apply();
        }

        @JavascriptInterface
        public void previewRing(String uri) {
            runOnUiThread(() -> {
                try {
                    stopPreviewNow();
                    preview = new android.media.MediaPlayer();
                    preview.setAudioAttributes(new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
                    preview.setDataSource(MainActivity.this, Uri.parse(uri));
                    preview.prepare();
                    preview.start();
                    previewH.postDelayed(MainActivity.this::stopPreviewNow, 4000);
                } catch (Exception e) {
                    stopPreviewNow();
                }
            });
        }

        @JavascriptInterface
        public void stopPreview() {
            runOnUiThread(MainActivity.this::stopPreviewNow);
        }

        @JavascriptInterface
        public String getCrash() {
            return getSharedPreferences("kaffeeuhr", MODE_PRIVATE).getString("crash", "");
        }

        @JavascriptInterface
        public void clearCrash() {
            getSharedPreferences("kaffeeuhr", MODE_PRIVATE).edit().remove("crash").apply();
        }

        @JavascriptInterface
        public void pickRing() {
            runOnUiThread(() -> {
                try {
                    String cur = getSharedPreferences("kaffeeuhr", MODE_PRIVATE).getString("ring_uri", "");
                    Intent i = new Intent(android.media.RingtoneManager.ACTION_RINGTONE_PICKER)
                            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_TYPE,
                                    android.media.RingtoneManager.TYPE_ALARM | android.media.RingtoneManager.TYPE_RINGTONE)
                            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_TITLE, "Timer-Klingelton");
                    if (!cur.isEmpty()) i.putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri.parse(cur));
                    ((android.media.AudioManager) getSystemService(Context.AUDIO_SERVICE)).setMode(android.media.AudioManager.MODE_NORMAL);
                    startActivityForResult(i, REQ_RING);
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void resetRing() {
            getSharedPreferences("kaffeeuhr", MODE_PRIVATE).edit().putString("ring_uri", "").apply();
        }

        @JavascriptInterface
        public String getRingName() {
            try {
                String u = getSharedPreferences("kaffeeuhr", MODE_PRIVATE).getString("ring_uri", "");
                if (u.isEmpty()) return "Altes Telefon";
                return android.media.RingtoneManager.getRingtone(MainActivity.this, Uri.parse(u)).getTitle(MainActivity.this);
            } catch (Exception e) {
                return "Altes Telefon";
            }
        }

        @JavascriptInterface
        public void setVibrate(boolean on) {
            getSharedPreferences("kaffeeuhr", MODE_PRIVATE).edit().putBoolean("vib", on).apply();
        }

        @JavascriptInterface
        public void ringNow() {
            try {
                ((android.media.AudioManager) getSystemService(Context.AUDIO_SERVICE)).setMode(android.media.AudioManager.MODE_NORMAL);
                Intent svc = new Intent(MainActivity.this, AlarmService.class);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void ringStop() {
            try { stopService(new Intent(MainActivity.this, AlarmService.class)); } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void setBars(String hex) {
            try {
                final int c = Color.parseColor(hex);
                runOnUiThread(() -> {
                    getWindow().setStatusBarColor(c);
                    getWindow().setNavigationBarColor(c);
                    if (web != null) web.setBackgroundColor(c);
                });
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void cancelAlarm() {
            try {
                AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                am.cancel(alarmIntent());
            } catch (Exception ignored) {
            }
            try { stopService(new Intent(MainActivity.this, AlarmService.class)); } catch (Exception ignored) { }
        }
    }

    private void askNotifications() {
        if (Build.VERSION.SDK_INT < 33 || askedNotif || asking) return;
        String perm = "android.permission.POST_NOTIFICATIONS";
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            askedNotif = true;
            requestPermissions(new String[]{perm}, REQ_NOTIF);
        }
    }

    // Start über die Alarm-Benachrichtigung: über dem Sperrbildschirm anzeigen
    private void handleIntent(Intent i) {
        if (i != null && i.getBooleanExtra("alarm", false)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQ_RING) {
            if (result == RESULT_OK && data != null) {
                Uri u = data.getParcelableExtra(android.media.RingtoneManager.EXTRA_RINGTONE_PICKED_URI);
                if (u != null) getSharedPreferences("kaffeeuhr", MODE_PRIVATE).edit().putString("ring_uri", u.toString()).apply();
            }
            if (web != null) web.evaluateJavascript("window.ringChanged&&ringChanged()", null);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        try { startService(new Intent(this, AlarmService.class).setAction("quiet")); } catch (Exception ignored) { }
    }

    @Override
    protected void onPause() {
        stopPreviewNow();
        visible = false;
        super.onPause();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Absturzbericht merken und beim nächsten Start in den Einstellungen anzeigen
        final Thread.UncaughtExceptionHandler prevH = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((th, ex) -> {
            try {
                StringBuilder sb = new StringBuilder(ex.toString());
                StackTraceElement[] st = ex.getStackTrace();
                for (int i = 0; i < st.length && i < 6; i++) sb.append(" | ").append(st[i]);
                if (ex.getCause() != null) sb.append(" | Ursache: ").append(ex.getCause());
                getSharedPreferences("kaffeeuhr", MODE_PRIVATE).edit().putString("crash", sb.toString()).commit();
            } catch (Throwable ignored) {
            }
            if (prevH != null) prevH.uncaughtException(th, ex);
        });
        handleIntent(getIntent());
        // Bildschirm bleibt an, solange die App offen ist
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Mikrofon-Berechtigung gleich beim Start abfragen
        if (!hasMic()) {
            asking = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
        }

        web = new WebView(this);
        final int navy = Color.parseColor("#0A1A3C");
        web.setBackgroundColor(navy);
        getWindow().setStatusBarColor(navy);
        getWindow().setNavigationBarColor(navy);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "KaffeeBridge");

        // Über https://appassets.androidplatform.net ausliefern -> sicherer Kontext (Mikrofon erlaubt)
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                // Absturz des WebView-Prozesses: App nicht mitreißen, Seite neu aufbauen (Timer sind gespeichert)
                try { getSharedPreferences("kaffeeuhr", MODE_PRIVATE).edit().putString("crash", "WebView-Prozess beendet (Absturz=" + detail.didCrash() + ")").commit(); } catch (Exception ignored) { }
                runOnUiThread(MainActivity.this::recreate);
                return true;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // nur die eigene Seite laden, keine fremden Adressen (die Seite hat Zugriff auf die Brücke)
                return !"appassets.androidplatform.net".equals(request.getUrl().getHost());
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    if (hasMic()) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    } else {
                        // Die Seite fragt beim Start sofort nach dem Mikrofon: Anfrage merken,
                        // den Systemdialog nicht ein zweites Mal öffnen, wenn er schon offen ist.
                        pending = request;
                        if (!asking) {
                            asking = true;
                            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
                        }
                    }
                });
            }
        });

        String ver = "";
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html?v=" + ver);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_AUDIO) return;
        asking = false;
        if (pending != null) {
            // Maßgeblich ist der tatsächliche Berechtigungsstand (leere Ergebnisse = abgebrochene Anfrage)
            if (hasMic()) {
                pending.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            } else {
                pending.deny();
            }
            pending = null;
        }
    }

    @Override
    public void onBackPressed() {
        // Zurück schließt zuerst das Einstellungs-Unterfenster (liegt im WebView-Verlauf)
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.destroy();
        }
        super.onDestroy();
    }
}
