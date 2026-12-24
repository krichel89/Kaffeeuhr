package de.krichel.espressostoppuhr;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {

    private static final int REQ_AUDIO = 1;
    private static final int REQ_NOTIF = 2;
    private static final int TIMERS = 3;
    private static boolean crashHandlerSet = false;
    static volatile boolean visible = false;   // App ist im Vordergrund: dann klingelt die Seite selbst
    private boolean askedNotif = false;
    private WebView web;
    private PermissionRequest pending;
    private boolean asking;   // Berechtigungsdialog ist gerade offen

    private boolean hasMic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("kaffeeuhr", MODE_PRIVATE);
    }

    private MediaPlayer preview;
    private final Handler previewH = new Handler(Looper.getMainLooper());

    private void stopPreviewNow() {
        previewH.removeCallbacksAndMessages(null);
        if (preview != null) preview.release();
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
        // Endzeiten aller laufenden Timer (ms, kommagetrennt, leer = keine)
        @JavascriptInterface
        public void setAlarms(String csv) {
            long[] ends;
            try {
                String[] p = csv == null || csv.isEmpty() ? new String[0] : csv.split(",");
                ends = new long[Math.min(p.length, TIMERS)];
                for (int i = 0; i < ends.length; i++) ends[i] = Long.parseLong(p[i]);
            } catch (NumberFormatException e) {
                return;
            }
            AlarmManager am = getSystemService(AlarmManager.class);
            for (int i = 0; i < TIMERS; i++) {
                am.cancel(alarmIntent(i));
                if (i >= ends.length) continue;
                try {
                    am.setAlarmClock(new AlarmManager.AlarmClockInfo(ends[i], showIntent()), alarmIntent(i));
                } catch (SecurityException e) {      // Recht "Wecker und Erinnerungen" entzogen: der Dienst klingelt trotzdem
                    prefs().edit().putString("crash", "Wecker-Recht fehlt: " + e.getMessage()).apply();
                }
            }
            if (ends.length == 0) {
                AlarmService.send(MainActivity.this, AlarmService.IDLE);
            } else if (visible) {                    // Vordergrunddienst nur aus dem Vordergrund starten
                AlarmService.startForegroundAction(MainActivity.this,
                        AlarmService.intent(MainActivity.this, AlarmService.RUN).putExtra("ends", ends));
                runOnUiThread(MainActivity.this::askNotifications);
            }
        }

        @JavascriptInterface
        public void ringNow() {
            getSystemService(AudioManager.class).setMode(AudioManager.MODE_NORMAL);
            try {
                AlarmService.startForegroundAction(MainActivity.this,
                        AlarmService.intent(MainActivity.this, AlarmService.RING));
            } catch (IllegalStateException ignored) {   // gerade in den Hintergrund gewechselt: der Wecker übernimmt
            }
        }

        @JavascriptInterface
        public void ringStop() {
            AlarmService.send(MainActivity.this, AlarmService.STOP);
            runOnUiThread(() -> getWindow().clearFlags(LOCKSCREEN_FLAGS));
        }

        @JavascriptInterface
        public boolean isRinging() {
            return AlarmService.isRinging();
        }

        // Töne des Geräts (Wecker, Klingelton, Benachrichtigung) als JSON [{t:Titel,u:Uri}]
        @JavascriptInterface
        public String listRings() {
            JSONArray a = new JSONArray();
            RingtoneManager rm = new RingtoneManager(getApplicationContext());
            rm.setType(RingtoneManager.TYPE_ALARM | RingtoneManager.TYPE_RINGTONE | RingtoneManager.TYPE_NOTIFICATION);
            try (Cursor c = rm.getCursor()) {
                while (c != null && c.moveToNext() && a.length() < 300) {
                    a.put(new JSONObject()
                            .put("t", c.getString(RingtoneManager.TITLE_COLUMN_INDEX))
                            .put("u", rm.getRingtoneUri(c.getPosition()).toString()));
                }
            } catch (Exception e) {
                Log.w("Kaffeeuhr", "Tonliste nicht lesbar", e);
            }
            return a.toString();
        }

        @JavascriptInterface
        public String getRingUri() {
            return prefs().getString("ring_uri", "");
        }

        @JavascriptInterface
        public void setRing(String uri) {
            prefs().edit().putString("ring_uri", uri == null ? "" : uri).apply();
        }

        @JavascriptInterface
        public String getRingName() {
            String u = getRingUri();
            try {
                if (!u.isEmpty()) return RingtoneManager.getRingtone(MainActivity.this, Uri.parse(u)).getTitle(MainActivity.this);
            } catch (RuntimeException ignored) {
            }
            return "Altes Telefon";
        }

        @JavascriptInterface
        public void previewRing(String uri) {
            runOnUiThread(() -> {
                stopPreviewNow();
                try {
                    preview = new MediaPlayer();
                    preview.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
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
        public void setVibrate(boolean on) {
            prefs().edit().putBoolean("vib", on).apply();
        }

        @JavascriptInterface
        public String getCrash() {
            return prefs().getString("crash", "");
        }

        @JavascriptInterface
        public void clearCrash() {
            prefs().edit().remove("crash").apply();
        }

        @JavascriptInterface
        public void setBars(String hex) {
            final int c;
            try { c = Color.parseColor(hex); } catch (IllegalArgumentException e) { return; }
            runOnUiThread(() -> setBarColor(c));
        }
    }

    private void setBarColor(int c) {
        getWindow().setStatusBarColor(c);
        getWindow().setNavigationBarColor(c);
        web.setBackgroundColor(c);
    }

    private void askNotifications() {
        if (Build.VERSION.SDK_INT < 33 || askedNotif || asking) return;
        String perm = "android.permission.POST_NOTIFICATIONS";
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            askedNotif = true;
            requestPermissions(new String[]{perm}, REQ_NOTIF);
        }
    }

    @SuppressWarnings("deprecation")
    private static final int LOCKSCREEN_FLAGS =
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON;

    // "alarm": vom System über dem Sperrbildschirm geöffnet, es klingelt weiter bis "Stopp" (dann fallen die Rechte wieder weg).
    // "stopRing": Benachrichtigung angetippt, das beendet das Klingeln.
    private void handleIntent(Intent i) {
        if (i == null) return;
        if (i.getBooleanExtra("alarm", false) && AlarmService.isRinging()) getWindow().addFlags(LOCKSCREEN_FLAGS);
        if (i.getBooleanExtra("stopRing", false)) AlarmService.send(this, AlarmService.STOP);
        i.removeExtra("alarm");
        i.removeExtra("stopRing");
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
    }

    @Override
    protected void onPause() {
        stopPreviewNow();
        visible = false;
        super.onPause();
    }

    // Absturzbericht merken und beim nächsten Start in den Einstellungen anzeigen
    private static void rememberCrashes(Context app) {
        if (crashHandlerSet) return;
        crashHandlerSet = true;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((th, ex) -> {
            try {
                StringBuilder sb = new StringBuilder(ex.toString());
                StackTraceElement[] st = ex.getStackTrace();
                for (int i = 0; i < st.length && i < 6; i++) sb.append(" | ").append(st[i]);
                if (ex.getCause() != null) sb.append(" | Ursache: ").append(ex.getCause());
                app.getSharedPreferences("kaffeeuhr", MODE_PRIVATE).edit().putString("crash", sb.toString()).commit();
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(th, ex);
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        rememberCrashes(getApplicationContext());
        handleIntent(getIntent());
        // Bildschirm bleibt an, solange die App offen ist
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Mikrofon-Berechtigung gleich beim Start abfragen
        if (!hasMic()) {
            asking = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
        }

        web = new WebView(this);
        setBarColor(Color.parseColor("#0A1A3C"));
        setContentView(web);

        // Fernwartung der Seite nur in Testversionen
        WebView.setWebContentsDebuggingEnabled((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0);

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
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // Absturz des WebView-Prozesses: App nicht mitreißen, Seite neu aufbauen (Timer sind gespeichert)
                prefs().edit().putString("crash", "WebView-Prozess beendet (Absturz=" + detail.didCrash() + ")").apply();
                recreate();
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
