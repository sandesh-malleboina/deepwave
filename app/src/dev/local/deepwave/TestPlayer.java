package dev.local.deepwave;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

/**
 * Plays generated measurement signals as ordinary media audio, so they pass through the same
 * system effect chain as any music app.
 *
 * Sequence grammar, segments separated by ';':
 *   s:SEC                         silence
 *   t:HZ:SEC:DBFS                 sine tone
 *   w:HZ0:HZ1:SEC:DBFS            logarithmic sweep
 *   m:HZ_A:HZ_B:SEC:DB_A:DB_B     two tones mixed
 */
final class TestPlayer {
    private static final int RATE = 48000;
    private static volatile Thread running;

    private TestPlayer() {}

    static void stop() {
        Thread t = running;
        if (t != null) t.interrupt();
    }

    static void play(final String seq) {
        stop();
        Thread t = new Thread(() -> run(seq), "DeepWaveTest");
        running = t;
        t.start();
    }

    private static void run(String seq) {
        AudioTrack track = null;
        try {
            int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_FLOAT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(Math.max(min, RATE / 5 * 8))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();
            Log.i(EngineService.TAG, "test: start session=" + track.getAudioSessionId() + " seq=" + seq);
            for (String raw : seq.split(";")) {
                String s = raw.trim();
                if (s.isEmpty()) continue;
                if (Thread.currentThread().isInterrupted()) break;
                String[] f = s.split(":");
                float[] mono = render(f);
                float[] st = new float[mono.length * 2];
                for (int i = 0; i < mono.length; i++) { st[2 * i] = mono[i]; st[2 * i + 1] = mono[i]; }
                int off = 0;
                while (off < st.length && !Thread.currentThread().isInterrupted()) {
                    int n = track.write(st, off, Math.min(4800, st.length - off), AudioTrack.WRITE_BLOCKING);
                    if (n <= 0) break;
                    off += n;
                }
            }
            // let the tail drain
            float[] tail = new float[RATE / 2 * 2];
            track.write(tail, 0, tail.length, AudioTrack.WRITE_BLOCKING);
            track.stop();
            Log.i(EngineService.TAG, "test: done");
        } catch (Throwable e) {
            Log.e(EngineService.TAG, "test: failed", e);
        } finally {
            if (track != null) track.release();
            running = null;
        }
    }

    static float[] render(String[] f) {
        String kind = f[0];
        if (kind.equals("s")) {
            return new float[(int) (Float.parseFloat(f[1]) * RATE)];
        }
        if (kind.equals("t")) {
            double hz = Double.parseDouble(f[1]);
            int n = (int) (Float.parseFloat(f[2]) * RATE);
            double a = Math.pow(10, Double.parseDouble(f[3]) / 20.0);
            float[] o = new float[n];
            for (int i = 0; i < n; i++) o[i] = (float) (a * Math.sin(2 * Math.PI * hz * i / RATE));
            fade(o);
            return o;
        }
        if (kind.equals("w")) {
            double f0 = Double.parseDouble(f[1]), f1 = Double.parseDouble(f[2]);
            double sec = Double.parseDouble(f[3]);
            int n = (int) (sec * RATE);
            double a = Math.pow(10, Double.parseDouble(f[4]) / 20.0);
            double k = Math.log(f1 / f0);
            float[] o = new float[n];
            for (int i = 0; i < n; i++) {
                double t = (double) i / RATE;
                double phase = 2 * Math.PI * f0 * sec / k * (Math.exp(t / sec * k) - 1);
                o[i] = (float) (a * Math.sin(phase));
            }
            fade(o);
            return o;
        }
        if (kind.equals("m")) {
            double ha = Double.parseDouble(f[1]), hb = Double.parseDouble(f[2]);
            int n = (int) (Float.parseFloat(f[3]) * RATE);
            double aa = Math.pow(10, Double.parseDouble(f[4]) / 20.0);
            double ab = Math.pow(10, Double.parseDouble(f[5]) / 20.0);
            float[] o = new float[n];
            for (int i = 0; i < n; i++) {
                o[i] = (float) (aa * Math.sin(2 * Math.PI * ha * i / RATE)
                        + ab * Math.sin(2 * Math.PI * hb * i / RATE));
            }
            fade(o);
            return o;
        }
        throw new IllegalArgumentException("unknown segment " + kind);
    }

    private static void fade(float[] o) {
        int n = Math.min(RATE / 200, o.length / 2); // 5 ms
        for (int i = 0; i < n; i++) {
            float g = (float) i / n;
            o[i] *= g;
            o[o.length - 1 - i] *= g;
        }
    }
}
