package dev.local.deepwave;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.util.Log;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Plays a test sequence through the current media output while recording the phone's own
 * microphone, unprocessed, to a WAV file. Used to compare what an earbud does to the sound
 * with its bass feature off and on.
 *
 * Sequence grammar is TestPlayer's, plus "v:PERCENT" to change the media volume mid-run.
 */
final class Measurer {
    static final int RATE = 48000;

    interface Progress {
        void update(float fraction);
    }

    static final class Result {
        File file;
        float peakDb;
        float rmsDb;
        float seconds;
        int source;
        String error;
    }

    private Measurer() {}

    static float duration(String seq) {
        float t = 0;
        for (String raw : seq.split(";")) {
            String[] f = raw.trim().split(":");
            if (f[0].isEmpty()) continue;
            switch (f[0]) {
                case "s": t += Float.parseFloat(f[1]); break;
                case "t": t += Float.parseFloat(f[2]); break;
                case "w": t += Float.parseFloat(f[3]); break;
                case "m": t += Float.parseFloat(f[3]); break;
                case "v": t += 1.2f; break;
                default: break;
            }
        }
        return t;
    }

    /** Blocking. Call from a worker thread while an activity of this app is visible. */
    static Result run(Context ctx, String seq, File out, Progress progress) {
        return run(ctx, seq, out, progress, RATE);
    }

    /** recRate: sample rate of the recording only; playback always runs at RATE. */
    static Result run(Context ctx, String seq, File out, Progress progress, int recRate) {
        Result r = new Result();
        r.file = out;
        AudioManager am = ctx.getSystemService(AudioManager.class);
        int startVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        AudioRecord rec = null;
        AudioTrack track = null;
        RandomAccessFile wav = null;
        final boolean[] stop = {false};
        Thread reader = null;
        try {
            boolean unprocessed = "true".equals(
                    am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
            r.source = unprocessed ? MediaRecorder.AudioSource.UNPROCESSED
                    : MediaRecorder.AudioSource.VOICE_RECOGNITION;
            int minRec = AudioRecord.getMinBufferSize(recRate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord.Builder()
                    .setAudioSource(r.source)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(recRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                    .setBufferSizeInBytes(Math.max(minRec, recRate * 2))
                    .build();
            // Prefer the bottom microphone: that is where the earbud is asked to sit.
            AudioDeviceInfo mic = null;
            StringBuilder inputs = new StringBuilder();
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                inputs.append(d.getType()).append('/').append(d.getAddress()).append(' ');
                if (d.getType() != AudioDeviceInfo.TYPE_BUILTIN_MIC) continue;
                if (mic == null || String.valueOf(d.getAddress()).contains("bottom")) mic = d;
            }
            if (mic != null) rec.setPreferredDevice(mic);
            Log.i(EngineService.TAG, "measure: inputs " + inputs + "using "
                    + (mic != null ? mic.getAddress() : "default") + " source=" + r.source);
            out.getParentFile().mkdirs();
            wav = new RandomAccessFile(out, "rw");
            wav.setLength(0);
            wav.write(new byte[44]);

            final AudioRecord fRec = rec;
            final RandomAccessFile fWav = wav;
            final long[] stats = new long[3]; // samples, peak, sum of squares (scaled)
            final double[] sumSq = {0};
            rec.startRecording();
            reader = new Thread(() -> {
                short[] buf = new short[4800];
                byte[] bytes = new byte[buf.length * 2];
                while (true) {
                    int n = fRec.read(buf, 0, buf.length);
                    if (n <= 0) break;
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(buf, 0, n);
                    try { fWav.write(bytes, 0, n * 2); } catch (Exception e) { break; }
                    for (int i = 0; i < n; i++) {
                        int a = Math.abs(buf[i]);
                        if (a > stats[1]) stats[1] = a;
                        sumSq[0] += (double) buf[i] * buf[i];
                    }
                    stats[0] += n;
                    synchronized (stop) { if (stop[0]) break; }
                }
            }, "DeepWaveRec");
            reader.start();

            int minPlay = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_FLOAT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(Math.max(minPlay, RATE / 5 * 8))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();

            float total = duration(seq) + 1.5f;
            float done = 0;
            writeSilence(track, 0.7f);
            done += 0.7f;
            for (String raw : seq.split(";")) {
                String s = raw.trim();
                if (s.isEmpty()) continue;
                String[] f = s.split(":");
                if (f[0].equals("v")) {
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int idx = Math.round(max * Float.parseFloat(f[1]) / 100f);
                    writeSilence(track, 0.4f);
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0);
                    writeSilence(track, 0.8f);
                    done += 1.2f;
                } else {
                    float[] mono = TestPlayer.render(f);
                    float[] st = new float[mono.length * 2];
                    for (int i = 0; i < mono.length; i++) { st[2 * i] = mono[i]; st[2 * i + 1] = mono[i]; }
                    int off = 0;
                    while (off < st.length) {
                        int n = track.write(st, off, Math.min(9600, st.length - off),
                                AudioTrack.WRITE_BLOCKING);
                        if (n <= 0) throw new IllegalStateException("playback write failed " + n);
                        off += n;
                        if (progress != null) {
                            progress.update(Math.min(1f, (done + off / 2f / RATE) / total));
                        }
                    }
                    done += mono.length / (float) RATE;
                }
            }
            writeSilence(track, 0.8f);
            track.stop();
            Thread.sleep(600);
            synchronized (stop) { stop[0] = true; }
            rec.stop();
            reader.join(3000);

            long bytes = stats[0] * 2;
            ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes()).putInt((int) (36 + bytes)).put("WAVE".getBytes());
            h.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1);
            h.putInt(recRate).putInt(recRate * 2).putShort((short) 2).putShort((short) 16);
            h.put("data".getBytes()).putInt((int) bytes);
            wav.seek(0);
            wav.write(h.array());
            r.seconds = stats[0] / (float) recRate;
            r.peakDb = (float) (20 * Math.log10(Math.max(1, stats[1]) / 32768.0));
            r.rmsDb = (float) (10 * Math.log10(Math.max(1e-9, sumSq[0] / Math.max(1, stats[0]))
                    / (32768.0 * 32768.0)));
            Log.i(EngineService.TAG, "measure: " + out.getName() + " " + r.seconds + "s peak="
                    + r.peakDb + "dB rms=" + r.rmsDb + "dB source=" + r.source);
        } catch (Throwable e) {
            Log.e(EngineService.TAG, "measure failed", e);
            r.error = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            synchronized (stop) { stop[0] = true; }
            if (track != null) { try { track.release(); } catch (Throwable ignored) { } }
            if (rec != null) { try { rec.release(); } catch (Throwable ignored) { } }
            if (wav != null) { try { wav.close(); } catch (Throwable ignored) { } }
            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, startVolume, 0); } catch (Throwable ignored) { }
        }
        return r;
    }

    private static void writeSilence(AudioTrack track, float sec) {
        float[] z = new float[(int) (sec * RATE) * 2];
        track.write(z, 0, z.length, AudioTrack.WRITE_BLOCKING);
    }
}
