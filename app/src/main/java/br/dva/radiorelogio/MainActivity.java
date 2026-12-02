package br.dva.radiorelogio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

/** Rádio Relógio do Daniel — criado por Daniel Vale Abrão */
public class MainActivity extends Activity implements RadioService.Listener {
    private WebView web;
    private long lastBack = 0;
    private boolean pageReady = false;
    private int pendingAlarm = -1;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);

        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        web.setKeepScreenOn(true);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String u) { pageReady = true; deliverAlarm(); }
        });
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "AndroidApp");
        setContentView(web);
        RadioService.listener = this;
        readAlarmIntent(getIntent());
        web.loadUrl("file:///android_asset/index.html");
        hideBars();
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        readAlarmIntent(i);
        deliverAlarm();
    }

    private void readAlarmIntent(Intent i) {
        if (i != null && i.hasExtra("alarm")) { pendingAlarm = i.getIntExtra("alarm", -1); i.removeExtra("alarm"); }
    }

    private void deliverAlarm() {
        if (!pageReady || pendingAlarm < 0) return;
        final int a = pendingAlarm; pendingAlarm = -1;
        web.evaluateJavascript("window.__rrAlarm&&window.__rrAlarm(" + a + ")", null);
    }

    @Override public void onRadioState(String state) {
        if (web != null && pageReady) web.evaluateJavascript("window.__rrNative&&window.__rrNative('" + state + "')", null);
    }

    private void svc(Intent i) {
        try {
            if (Build.VERSION.SDK_INT >= 26 && RadioService.ACT_PLAY.equals(i.getAction())) startForegroundService(i);
            else startService(i);
        } catch (Exception ignored) { /* app em segundo plano sem serviço ativo: nada a fazer */ }
    }

    class Bridge {
        @JavascriptInterface public void setBrightness(final float v) {
            runOnUiThread(() -> {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.screenBrightness = Math.max(0.01f, Math.min(1f, v));
                getWindow().setAttributes(lp);
            });
        }
        @JavascriptInterface public String version() { return BuildConfigVersion.NAME; }
        /** Bateria para o Painel de Mesa: {"l":0.0-1.0,"c":true/false} */
        @JavascriptInterface public String battery() {
            Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b == null) return "{\"l\":-1}";
            int lv = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean ch = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
            return "{\"l\":" + (lv < 0 ? -1 : lv / (float) sc) + ",\"c\":" + ch + "}";
        }

        @JavascriptInterface public void playRadio(String url, String name, float vol) {
            svc(new Intent(MainActivity.this, RadioService.class).setAction(RadioService.ACT_PLAY)
                    .putExtra("url", url).putExtra("name", name).putExtra("vol", vol));
        }
        @JavascriptInterface public void stopRadio() {
            svc(new Intent(MainActivity.this, RadioService.class).setAction(RadioService.ACT_STOP));
        }
        @JavascriptInterface public void setVolume(float vol) {
            svc(new Intent(MainActivity.this, RadioService.class).setAction(RadioService.ACT_VOL).putExtra("vol", vol));
        }
        @JavascriptInterface public void setSleep(double endMs) {
            svc(new Intent(MainActivity.this, RadioService.class).setAction(RadioService.ACT_SLEEP).putExtra("end", (long) endMs));
        }
        /** Agenda (ou cancela, com t=0) o próximo alarme no Android, para tocar mesmo com a tela desligada. */
        @JavascriptInterface public void scheduleAlarm(double t, int index) {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            Intent i = new Intent(MainActivity.this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("alarm", index);
            PendingIntent pi = PendingIntent.getActivity(MainActivity.this, 10, i, fl);
            am.cancel(pi);
            if (t <= 0 || index < 0) return;
            PendingIntent show = PendingIntent.getActivity(MainActivity.this, 11,
                    new Intent(MainActivity.this, MainActivity.class),
                    Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            try {
                am.setAlarmClock(new AlarmManager.AlarmClockInfo((long) t, show), pi);
            } catch (Exception e) {
                try {
                    if (Build.VERSION.SDK_INT >= 23) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, (long) t, pi);
                    else am.setExact(AlarmManager.RTC_WAKEUP, (long) t, pi);
                } catch (Exception ignored) { am.set(AlarmManager.RTC_WAKEUP, (long) t, pi); }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void hideBars() {
        web.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars(); }

    @Override protected void onResume() {
        super.onResume();
        RadioService.listener = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideBars();
    }

    // Não pausa o WebView em onPause/onStop: a rádio toca no serviço e continua.

    @Override public void onBackPressed() {
        long now = System.currentTimeMillis();
        if (now - lastBack < 2000) {
            svc(new Intent(this, RadioService.class).setAction(RadioService.ACT_STOP));
            super.onBackPressed();
            return;
        }
        lastBack = now;
        Toast.makeText(this, "Toque em voltar de novo para sair", Toast.LENGTH_SHORT).show();
    }

    @Override protected void onDestroy() {
        if (RadioService.listener == this) RadioService.listener = null;
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
