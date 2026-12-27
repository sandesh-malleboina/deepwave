package dev.local.deepwave;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.audiofx.DynamicsProcessing;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.util.List;

/**
 * Keeps the dynamic-bass effect attached to the phone's output mix (audio session 0), and
 * re-tunes it when the output device or the media volume changes.
 */
public class EngineService extends Service {
    static final String TAG = "DeepWave";
    private static final String CHANNEL = "engine";
    private static final int NOTIF_ID = 1;
    private static final AudioAttributes MEDIA = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();

    /** One-line state for the UI. */
    static volatile String status = "Stopped";
    static volatile String deviceLabel = "";
    static volatile String deviceKey = "";
    static volatile int deviceKind = Prefs.KIND_OTHER;
    static volatile boolean deviceBluetooth;

    private final Handler main = new Handler(Looper.getMainLooper());
    private AudioManager am;
    private DynamicsProcessing dp;
    private BassEngine.Params applied;
    /** Tuning overrides sent over adb; null in normal use. */
    private BassEngine.Params debug;
    private Float debugVol;
    private boolean logStatus;
    private String lastError;
    private int failures;

    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] d) { refreshSoon(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] d) { refreshSoon(); }
    };

    private final BroadcastReceiver volumeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { refreshSoon(); }
    };

    private final Runnable refreshRunnable = this::refresh;

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            refresh();
            main.postDelayed(this, 15000);
        }
    };

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        am = getSystemService(AudioManager.class);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Bass engine",
                NotificationManager.IMPORTANCE_LOW));
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification("Starting"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notification("Starting"));
        }
        am.registerAudioDeviceCallback(deviceCallback, main);
        IntentFilter f = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(volumeReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(volumeReceiver, f);
        }
        main.postDelayed(watchdog, 15000);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        logStatus = false;
        if (intent != null) handle(intent);
        refresh();
        if (logStatus) Log.i(TAG, "status: " + describe());
        if (!Prefs.enabled(this) && debug == null) {
            stopSelf();
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        try { am.unregisterAudioDeviceCallback(deviceCallback); } catch (Throwable ignored) { }
        try { unregisterReceiver(volumeReceiver); } catch (Throwable ignored) { }
        TestPlayer.stop();
        release();
        status = "Stopped";
        super.onDestroy();
    }

    private void handle(Intent i) {
        String cmd = i.getStringExtra("cmd");
        if (cmd == null) return;
        switch (cmd) {
            case "on": Prefs.setEnabled(this, true); break;
            case "off": Prefs.setEnabled(this, false); debug = null; debugVol = null; break;
            case "set":
                updateDevice();
                Prefs.setStrength(this, deviceKey, Math.max(0f, Math.min(BassEngine.MAX_STRENGTH,
                        i.getFloatExtra("strength", 6f))));
                break;
            case "debug": {
                BassEngine.Params p = debug != null ? debug : new BassEngine.Params();
                p.strength = i.getFloatExtra("strength", p.strength);
                p.slope = i.getFloatExtra("slope", p.slope);
                p.onsetAbsDb = i.getFloatExtra("onset", p.onsetAbsDb);
                p.attackMs = i.getFloatExtra("attack", p.attackMs);
                p.releaseMs = i.getFloatExtra("release", p.releaseMs);
                p.kneeDb = i.getFloatExtra("knee", p.kneeDb);
                p.headroomExtraDb = i.getFloatExtra("extra", p.headroomExtraDb);
                p.subCutHz = i.getFloatExtra("subCut", p.subCutHz);
                p.frameMs = i.getFloatExtra("frame", p.frameMs);
                // "vol": pin the volume attenuation (dB) instead of following the real volume
                debugVol = i.hasExtra("vol") ? Float.valueOf(i.getFloatExtra("vol", 0f)) : null;
                debug = p;
                break;
            }
            case "nodebug": debug = null; debugVol = null; break;
            case "play": TestPlayer.play(i.getStringExtra("seq")); break;
            case "stopplay": TestPlayer.stop(); break;
            case "status": logStatus = true; break;
            case "forget":
                getSharedPreferences("dw", MODE_PRIVATE).edit()
                        .remove(String.valueOf(i.getStringExtra("key"))).apply();
                break;
            case "selftest": selfTest(); break;
            default: break;
        }
    }

    private void refreshSoon() {
        main.removeCallbacks(refreshRunnable);
        main.postDelayed(refreshRunnable, 250);
    }

    /** Works out what should be running right now and makes it so. */
    private void refresh() {
        updateDevice();
        boolean want = debug != null || Prefs.enabled(this);
        BassEngine.Params p;
        if (debug != null) {
            p = debug.copy();
        } else {
            p = new BassEngine.Params();
            p.strength = Prefs.strength(this, deviceKey, deviceKind);
        }
        p.volGainDb = debug != null && debugVol != null ? debugVol : volumeGainDb();
        if (!want || p.strength <= 0.05f) {
            release();
            status = !want ? "Off" : "Off for " + deviceLabel;
            lastError = null;
            updateNotification();
            return;
        }
        try {
            if (dp == null || p.needsRebuild(applied)) {
                release();
                dp = BassEngine.create(0, p);
                dp.setEnabled(true);
                Log.i(TAG, "engine created: " + p);
            } else {
                BassEngine.apply(dp, p, applied);
                if (!dp.getEnabled()) dp.setEnabled(true);
            }
            if (!dp.hasControl()) {
                throw new IllegalStateException("another app took control of the effect");
            }
            applied = p;
            lastError = null;
            failures = 0;
            status = String.format("On \u00B7 strength %.0f%s \u00B7 %s", p.strength,
                    p.strength > BassEngine.BASSWAVE_MAX ? " (beyond BassWave)" : "", deviceLabel);
        } catch (Throwable e) {
            Log.e(TAG, "engine failed", e);
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            status = "Error: " + lastError;
            release();
            if (++failures <= 5) main.postDelayed(refreshRunnable, 3000);
        }
        updateNotification();
    }

    private void release() {
        if (dp != null) {
            try { dp.setEnabled(false); } catch (Throwable ignored) { }
            try { dp.release(); } catch (Throwable ignored) { }
            dp = null;
        }
        applied = null;
    }

    /**
     * How far the current volume step sits below the loudest one, in dB. Only on Bluetooth,
     * where the headset applies the volume and the phone always sends full-scale audio; the
     * 2.6 dB per step was measured on the Buds 3 (15 steps) and is scaled for other step counts.
     */
    private float volumeGainDb() {
        if (!deviceBluetooth) return 0f;
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (max <= 0) return 0f;
        int v = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        return Math.max(-45f, -2.6f * 15f / max * (max - v));
    }

    private void updateDevice() {
        AudioDeviceInfo d = null;
        if (Build.VERSION.SDK_INT >= 33) {
            List<AudioDeviceInfo> l = am.getAudioDevicesForAttributes(MEDIA);
            if (!l.isEmpty()) d = l.get(0);
        }
        if (d == null) {
            for (AudioDeviceInfo x : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (d == null || kindOf(x.getType()) == Prefs.KIND_HEADPHONES) d = x;
            }
        }
        if (d == null) {
            deviceLabel = "Unknown output"; deviceKey = "unknown"; deviceKind = Prefs.KIND_OTHER;
            deviceBluetooth = false;
            return;
        }
        int kind = kindOf(d.getType());
        int type = d.getType();
        deviceBluetooth = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                || type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                || type == AudioDeviceInfo.TYPE_BLE_BROADCAST;
        String name = String.valueOf(d.getProductName());
        // HyperOS prefixes some Bluetooth names with an internal marker; it is not part of the name.
        if (name.startsWith("dontapplycevolume")) name = name.substring("dontapplycevolume".length());
        deviceKind = kind;
        deviceLabel = kind == Prefs.KIND_SPEAKER ? "Phone speaker" : name;
        deviceKey = d.getType() + ":" + name;
    }

    static int kindOf(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE:
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE:
                return Prefs.KIND_SPEAKER;
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_BLE_BROADCAST:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
                return Prefs.KIND_HEADPHONES;
            default:
                return Prefs.KIND_OTHER;
        }
    }

    /**
     * Builds the engine on a private audio session that nothing plays through, at strengths
     * across the whole range, and reads a few values back. Shows that this phone accepts every
     * setting, without touching what is being listened to.
     */
    private void selfTest() {
        int session = am.generateAudioSessionId();
        float[] strengths = {1f, 6f, 10f, 11f, 20f, 30f};
        float[] vols = {0f, -18.2f, -39f};
        int ok = 0, bad = 0;
        for (float s : strengths) {
            for (float v : vols) {
                BassEngine.Params p = new BassEngine.Params();
                p.strength = s;
                p.volGainDb = v;
                DynamicsProcessing e = null;
                try {
                    e = BassEngine.create(session, p);
                    e.setEnabled(true);
                    DynamicsProcessing.MbcBand b0 = e.getMbcBandByChannelIndex(0, 0);
                    DynamicsProcessing.EqBand q0 = e.getPreEqBandByChannelIndex(0, 0);
                    float in = e.getInputGainByChannelIndex(0);
                    boolean match = Math.abs(in + p.headroomDb()) < 0.01f
                            && Math.abs(q0.getGain() - p.k() * 10.51f) < 0.01f
                            && Math.abs(b0.getAttackTime() - p.attack()) < 0.5f;
                    Log.i(TAG, String.format("selftest: strength %.0f vol %.1f dB -> 0 Hz gain %.2f dB,"
                            + " band0 ratio %.2f thr %.1f dB att %.0f rel %.0f ms, input %.2f dB %s",
                            s, v, q0.getGain(), b0.getRatio(), b0.getThreshold(), b0.getAttackTime(),
                            b0.getReleaseTime(), in, match ? "OK" : "MISMATCH"));
                    if (match) ok++; else bad++;
                } catch (Throwable ex) {
                    bad++;
                    Log.e(TAG, "selftest: strength " + s + " vol " + v + " FAILED", ex);
                } finally {
                    if (e != null) { try { e.release(); } catch (Throwable ignored) { } }
                }
            }
        }
        Log.i(TAG, "selftest: done, " + ok + " ok, " + bad + " failed");
    }

    private String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append(status).append(" | device=").append(deviceKey)
                .append(" vol=").append(am.getStreamVolume(AudioManager.STREAM_MUSIC))
                .append('/').append(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                .append(" debug=").append(debug != null);
        if (dp != null) {
            try {
                sb.append(" | effect id=").append(dp.getId())
                        .append(" enabled=").append(dp.getEnabled())
                        .append(" control=").append(dp.hasControl())
                        .append(" channels=").append(dp.getChannelCount())
                        .append(" frameMs=").append(dp.getConfig().getPreferredFrameDuration());
            } catch (Throwable e) {
                sb.append(" | effect query failed: ").append(e);
            }
        } else {
            sb.append(" | no effect");
        }
        if (applied != null) sb.append(" | ").append(applied);
        if (lastError != null) sb.append(" | lastError=").append(lastError);
        return sb.toString();
    }

    private Notification notification(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_wave)
                .setContentTitle("DeepWave")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification() {
        try {
            getSystemService(NotificationManager.class).notify(NOTIF_ID, notification(status));
        } catch (Throwable ignored) { }
    }

    static void poke(Context c) {
        Intent i = new Intent(c, EngineService.class).putExtra("cmd", "reload");
        c.startForegroundService(i);
    }
}
