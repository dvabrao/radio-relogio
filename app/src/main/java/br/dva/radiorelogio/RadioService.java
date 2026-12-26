package br.dva.radiorelogio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.audiofx.Visualizer;
import android.content.pm.PackageManager;
import android.Manifest;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * Toca a rádio em primeiro plano (foreground service), com trava de CPU e Wi-Fi,
 * para continuar tocando com a tela desligada. Timer de desligar também roda aqui.
 */
public class RadioService extends Service {
    public static final String ACT_PLAY = "play", ACT_STOP = "stop", ACT_VOL = "vol", ACT_SLEEP = "sleep";
    private static final String CH = "radio";
    private static final int NID = 7;

    public interface Listener { void onRadioState(String state); }
    public static Listener listener;

    private MediaPlayer mp;
    // ---------- visualizador de áudio (barras que seguem a música) ----------
    private static RadioService inst;
    private Visualizer viz;
    public static volatile float[] bands = new float[48];
    public static volatile long bandsAt = 0;

    /** Liga o visualizador no player atual (precisa da permissão de microfone). */
    public static void attachVisualizer() { RadioService s = inst; if (s != null) s.h.post(s::startViz); }

    private void startViz() {
        stopViz();
        if (mp == null) return;
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        try {
            viz = new Visualizer(mp.getAudioSessionId());
            int[] range = Visualizer.getCaptureSizeRange();
            viz.setCaptureSize(Math.min(1024, range[1]));
            if (Build.VERSION.SDK_INT >= 19) viz.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED);
            viz.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override public void onWaveFormDataCapture(Visualizer v, byte[] w, int rate) { }
                @Override public void onFftDataCapture(Visualizer v, byte[] fft, int rate) {
                    int n = fft.length / 2; float[] out = new float[48];
                    for (int b = 0; b < 48; b++) {
                        // faixas em escala logarítmica, do grave ao agudo
                        int lo = (int) Math.max(1, Math.round(Math.pow(n, b / 48.0)));
                        int hi = (int) Math.max(lo + 1, Math.round(Math.pow(n, (b + 1) / 48.0)));
                        float m = 0;
                        for (int k = lo; k < hi && k < n; k++) {
                            float re = fft[2 * k], im = fft[2 * k + 1];
                            m = Math.max(m, (float) Math.hypot(re, im));
                        }
                        float db = (float) (20 * Math.log10(m + 1));
                        out[b] = Math.max(0f, Math.min(1f, (db - 8f) / 32f));
                    }
                    bands = out; bandsAt = System.currentTimeMillis();
                }
            }, Math.min(Visualizer.getMaxCaptureRate(), 20000), false, true);
            viz.setEnabled(true);
        } catch (Throwable t) { viz = null; }
    }

    private void stopViz() {
        if (viz != null) { try { viz.setEnabled(false); viz.release(); } catch (Throwable ignored) {} viz = null; }
        bands = new float[48]; bandsAt = 0;
    }
    private String url, name = "";
    private float volume = 0.7f;
    private int retries = 0;
    private long sleepEnd = 0;
    private WifiManager.WifiLock wifiLock;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable sleepTask = this::fadeOutAndStop;
    private Runnable fadeTask;

    @Override public void onCreate() { super.onCreate(); inst = this; }

    private void emit(final String s) { try { if (listener != null) listener.onRadioState(s); } catch (Exception ignored) {} }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent in, int flags, int startId) {
        String act = in != null ? in.getAction() : null;
        if (act == null) { stopAll(); return START_NOT_STICKY; }
        switch (act) {
            case ACT_PLAY:
                url = in.getStringExtra("url");
                name = in.getStringExtra("name"); if (name == null) name = "";
                volume = in.getFloatExtra("vol", volume);
                retries = 0;
                goForeground();
                startPlayer();
                break;
            case ACT_VOL:
                volume = in.getFloatExtra("vol", volume);
                cancelFade();
                if (mp != null) try { mp.setVolume(volume, volume); } catch (Exception ignored) {}
                break;
            case ACT_SLEEP:
                sleepEnd = in.getLongExtra("end", 0);
                h.removeCallbacks(sleepTask); cancelFade();
                if (sleepEnd > 0) h.postDelayed(sleepTask, Math.max(0, sleepEnd - System.currentTimeMillis()));
                break;
            case ACT_STOP:
                stopAll();
                break;
        }
        return START_NOT_STICKY;
    }

    private void goForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
            NotificationChannel c = new NotificationChannel(CH, "Rádio tocando", NotificationManager.IMPORTANCE_LOW);
            c.setShowBadge(false);
            nm.createNotificationChannel(c);
        }
        int fl = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent open = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), fl);
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, RadioService.class).setAction(ACT_STOP), fl);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Rádio Relógio do Daniel")
                .setContentText(name.isEmpty() ? "Rádio tocando" : name)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause, "Parar", stop);
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(NID, n);
        if (wifiLock == null) {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "rr:radio");
                wifiLock.setReferenceCounted(false);
            }
        }
        if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
    }

    @SuppressWarnings("deprecation")
    private void startPlayer() {
        releasePlayer();
        if (url == null) return;
        emit("connecting");
        try {
            mp = new MediaPlayer();
            mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            if (Build.VERSION.SDK_INT >= 21) {
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            } else mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(url);
            mp.setVolume(volume, volume);
            mp.setOnPreparedListener(p -> { p.start(); retries = 0; emit("playing"); startViz(); });
            mp.setOnErrorListener((p, what, extra) -> { retryLater(); return true; });
            mp.setOnCompletionListener(p -> retryLater()); // stream caiu
            mp.prepareAsync();
        } catch (Exception e) {
            retryLater();
        }
    }

    private void retryLater() {
        releasePlayer();
        if (url == null) return;
        if (retries < 20) {
            retries++;
            emit("retry");
            h.postDelayed(this::startPlayer, Math.min(30000, 3000L * retries));
        } else emit("fail");
    }

    private void fadeOutAndStop() {
        cancelFade();
        final float start = volume;
        fadeTask = new Runnable() {
            int step = 0;
            @Override public void run() {
                step++;
                float v = start * (1f - step / 20f);
                if (v <= 0 || mp == null) { stopAll(); return; }
                try { mp.setVolume(v, v); } catch (Exception ignored) {}
                h.postDelayed(this, 1000);
            }
        };
        h.post(fadeTask);
    }

    private void cancelFade() { if (fadeTask != null) { h.removeCallbacks(fadeTask); fadeTask = null; } }

    private void releasePlayer() {
        h.removeCallbacksAndMessages(null);
        if (sleepEnd > 0) h.postDelayed(sleepTask, Math.max(0, sleepEnd - System.currentTimeMillis()));
        stopViz();
        if (mp != null) {
            try { mp.reset(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
            mp = null;
        }
    }

    private void stopAll() {
        url = null; sleepEnd = 0;
        releasePlayer();
        h.removeCallbacksAndMessages(null);
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE); else stopForeground(true);
        stopSelf();
        emit("stopped");
    }

    @Override public void onDestroy() {
        stopViz(); if (inst == this) inst = null;
        url = null;
        releasePlayer();
        h.removeCallbacksAndMessages(null);
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }
}
