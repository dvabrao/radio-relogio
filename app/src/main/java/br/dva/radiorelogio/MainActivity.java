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
import android.os.PowerManager;
import android.provider.Settings;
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
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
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
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (u != null && "fotos.dva".equals(u.getHost())) return photoResponse(u);
                return null;
            }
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

    // ---------- Fotos: pasta escolhida pelo usuário (sem pedir acesso à galeria inteira) ----------
    private static final int PICK_FOLDER = 77;
    private final List<Uri> photos = new ArrayList<>();
    private String photoFolder = "";

    private SharedPreferences prefs() { return getSharedPreferences("fotos", MODE_PRIVATE); }

    private synchronized void scanPhotos() {
        photos.clear(); photoFolder = "";
        String t = prefs().getString("tree", null);
        if (t == null) return;
        try {
            Uri tree = Uri.parse(t);
            String docId = DocumentsContract.getTreeDocumentId(tree);
            photoFolder = docId.contains(":") ? docId.substring(docId.lastIndexOf(':') + 1) : docId;
            if (photoFolder.contains("/")) photoFolder = photoFolder.substring(photoFolder.lastIndexOf('/') + 1);
            if (photoFolder.isEmpty()) photoFolder = "pasta escolhida";
            scanDir(tree, docId, 0);
            Collections.sort(photos, (a, b) -> a.toString().compareTo(b.toString()));
        } catch (Exception e) { photos.clear(); }
    }

    private void scanDir(Uri tree, String docId, int depth) {
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor c = getContentResolver().query(kids, cols, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext() && photos.size() < 2000) {
                String id = c.getString(0), mime = c.getString(1);
                if (mime == null) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) { if (depth < 2) scanDir(tree, id, depth + 1); }
                else if (mime.startsWith("image/") && !mime.contains("gif")) photos.add(DocumentsContract.buildDocumentUriUsingTree(tree, id));
            }
        } catch (Exception ignored) { }
    }

    private final HashMap<String, byte[]> photoCache = new HashMap<>();

    private WebResourceResponse photoResponse(Uri u) {
        try {
            int idx = Integer.parseInt(u.getLastPathSegment());
            int max = 1280;
            try { max = Math.max(320, Math.min(2400, Integer.parseInt(u.getQueryParameter("w")))); } catch (Exception ignored) { }
            Uri src;
            synchronized (this) { if (idx < 0 || idx >= photos.size()) return null; src = photos.get(idx); }
            String key = idx + "@" + max;
            byte[] out;
            synchronized (photoCache) { out = photoCache.get(key); }
            if (out == null) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                try (InputStream in = getContentResolver().openInputStream(src)) { BitmapFactory.decodeStream(in, null, o); }
                int ss = 1;
                while (Math.max(o.outWidth, o.outHeight) / (ss * 2) >= max) ss *= 2;
                o = new BitmapFactory.Options(); o.inSampleSize = ss;
                Bitmap bmp;
                try (InputStream in = getContentResolver().openInputStream(src)) { bmp = BitmapFactory.decodeStream(in, null, o); }
                if (bmp == null) return null;
                int rot = 0;
                if (Build.VERSION.SDK_INT >= 24) {
                    try (InputStream in = getContentResolver().openInputStream(src)) {
                        int or = new android.media.ExifInterface(in).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
                        rot = or == 6 ? 90 : or == 3 ? 180 : or == 8 ? 270 : 0;
                    } catch (Exception ignored) { }
                }
                float sc = Math.min(1f, max / (float) Math.max(bmp.getWidth(), bmp.getHeight()));
                if (rot != 0 || sc < 1f) {
                    Matrix m = new Matrix(); m.postScale(sc, sc); m.postRotate(rot);
                    Bitmap b2 = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                    if (b2 != bmp) bmp.recycle();
                    bmp = b2;
                }
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, bo);
                bmp.recycle();
                out = bo.toByteArray();
                synchronized (photoCache) { if (photoCache.size() > 6) photoCache.clear(); photoCache.put(key, out); }
            }
            WebResourceResponse r = new WebResourceResponse("image/jpeg", null, new ByteArrayInputStream(out));
            HashMap<String, String> h = new HashMap<>(); h.put("Access-Control-Allow-Origin", "*"); h.put("Cache-Control", "no-store");
            r.setResponseHeaders(h);
            return r;
        } catch (Throwable e) { return null; }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK_FOLDER || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        try { getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
        prefs().edit().putString("tree", tree.toString()).apply();
        new Thread(() -> { scanPhotos(); runOnUiThread(() -> { if (web != null) web.evaluateJavascript("window.__rrPhotos&&window.__rrPhotos()", null); }); }).start();
    }

    class Bridge {
        /** Abre o seletor de pastas do Android para escolher o álbum de fotos. */
        @JavascriptInterface public void pickPhotoFolder() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(i, PICK_FOLDER);
                } catch (Exception e) { Toast.makeText(MainActivity.this, "Não foi possível abrir as pastas", Toast.LENGTH_LONG).show(); }
            });
        }
        /** {"n":quantidade,"name":"nome da pasta"} — relê a pasta quando rescan=true */
        @JavascriptInterface public String photoInfo(boolean rescan) {
            if (rescan || (photos.isEmpty() && prefs().contains("tree"))) scanPhotos();
            return "{\"n\":" + photos.size() + ",\"name\":\"" + photoFolder.replace("\\", "").replace("\"", "") + "\"}";
        }
        @JavascriptInterface public void setBrightness(final float v) {
            runOnUiThread(() -> {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.screenBrightness = Math.max(0.01f, Math.min(1f, v));
                getWindow().setAttributes(lp);
            });
        }
        @JavascriptInterface public String version() { return BuildConfigVersion.NAME; }
        /** Visualizador: true se o app já tem a permissão de microfone. */
        @JavascriptInterface public boolean micOk() {
            return Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        }
        @JavascriptInterface public void askMic() {
            if (Build.VERSION.SDK_INT >= 23) runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 42));
        }
        /** 48 faixas de 0 a 1 (grave → agudo), ou "" se não houver som recente. */
        @JavascriptInterface public String vizBands() {
            if (System.currentTimeMillis() - RadioService.bandsAt > 600) return "";
            float[] b = RadioService.bands; StringBuilder sb = new StringBuilder(260);
            for (int i = 0; i < b.length; i++) { if (i > 0) sb.append(','); sb.append(Math.round(b[i] * 100)); }
            return sb.toString();
        }
        /** true quando o app já está fora da economia de bateria (Samsung: "Sem restrições"). */
        @JavascriptInterface public boolean batteryFree() {
            if (Build.VERSION.SDK_INT < 23) return true;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        }
        /** Abre o pedido do Android para tirar o app da economia de bateria. */
        @JavascriptInterface public void askBatteryFree() {
            if (Build.VERSION.SDK_INT < 23) return;
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                    catch (Exception e2) { Toast.makeText(MainActivity.this, "Abra Configurações › Bateria e deixe o app sem restrições", Toast.LENGTH_LONG).show(); }
                }
            });
        }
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
        if (web != null && pageReady) web.evaluateJavascript("window.__rrBattery&&window.__rrBattery()", null);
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

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == 42) {
            boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
            if (ok) RadioService.attachVisualizer();
            if (web != null) web.evaluateJavascript("window.__rrMic&&window.__rrMic(" + ok + ")", null);
        }
    }
}
