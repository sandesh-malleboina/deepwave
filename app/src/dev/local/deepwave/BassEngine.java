package dev.local.deepwave;

import android.media.audiofx.DynamicsProcessing;

/**
 * Dynamic bass modelled on measurements of OnePlus BassWave (Buds 3, slider at "Strong").
 *
 * What was measured: a low shelf (+10 dB at 30 Hz, +8 at 50, +5 at 80, +2 at 125, nothing above
 * 200 Hz) whose depth shrinks as the bass gets louder and as the volume goes up, adapting over
 * roughly a second, with no added harmonics and no effect on the mids.
 *
 * How it is rebuilt on Android's DynamicsProcessing effect:
 *   pre-EQ      the shelf, one band per FFT bin (4096-sample blocks, 11.7 Hz per bin)
 *   compressor  five bands across the shelf; each gives back the same fraction of its own boost
 *               per dB of level, so the shelf keeps its shape while it shrinks
 *   input gain  headroom for the boost that remains at full-scale bass, so nothing clips
 *
 * Strength 1..10 spans what BassWave does. 11..30 is an extension the earbuds do not have: the
 * same curves multiplied up to three times, with more headroom.
 *
 * The table and constants are fitted in measure/design.py against the recordings; keep the two
 * in step.
 */
final class BassEngine {

    /** Per-bin gains (dB) at strength 10, on an 11.72 Hz grid starting at 0 Hz. */
    private static final float[] TABLE_DB = {
            10.51f, 10.08f, 9.48f, 8.53f, 7.10f, 5.62f, 4.51f, 3.77f, 3.21f, 2.68f, 2.19f,
            1.81f, 1.50f, 1.19f, 0.89f, 0.60f, 0.36f, 0.18f, 0.08f, 0.01f, 0f, 0f, 0f};
    private static final float BIN_HZ = 11.71875f;

    /** Compressor bands: upper edge (Hz) and the measured boost (dB) that stands for the band. */
    private static final float[] BAND_EDGE_HZ = {41f, 64.5f, 88f, 135f, 205f};
    private static final float[] BAND_BOOST_DB = {10.0f, 8.2f, 5.1f, 3.2f, 1.3f};
    private static final float BOOST_AT_50HZ = 8.2f;

    private static final int PRE_BANDS = TABLE_DB.length + 1;
    private static final int MBC_BANDS = BAND_EDGE_HZ.length + 1;
    private static final int POST_BANDS = 2;

    /** 10 is BassWave's "Strong", the most HeyMelody offers; above that is our own extension. */
    static final float BASSWAVE_MAX = 10f;
    static final float MAX_STRENGTH = 30f;
    /** A band never gives up more than this many dB of boost per dB of level (ratio 10). */
    private static final float MAX_SLOPE = 0.9f;

    static final class Params {
        /** 0..30; 10 is BassWave's "Strong", 30 is three times its boost. */
        float strength = 6f;
        /**
         * How far the current volume step sits below the loudest one, in dB (0 or negative),
         * on routes where the headset applies the volume (Bluetooth). 0 elsewhere.
         */
        float volGainDb = 0f;
        /** dB of boost given up per dB of level, for a band boosted like 50 Hz, at strength 10. */
        float slope = 0.25f;
        /** Level (dBFS peak, as heard at full volume) above which the boost starts to shrink. */
        float onsetAbsDb = -47f;
        float attackMs = 900f;
        float releaseMs = 380f;
        float kneeDb = 8f;
        /**
         * Added to the steady-state headroom, per 10 of strength, to cover bass that arrives
         * before the engine has adapted. Set from the clipping test in measure/peaks.py.
         */
        float headroomExtraDb = 3.5f;
        /** Further allowance per 10 of strength above BassWave's range. */
        float headroomExtraFarDb = 2.0f;
        /** Above 0: attenuate everything below this frequency (protects small speakers). */
        float subCutHz = 0f;
        /** Block length request; 80 ms gives 4096-sample blocks. */
        float frameMs = 80f;

        float k() {
            return Math.max(0f, Math.min(MAX_STRENGTH, strength)) / BASSWAVE_MAX;
        }

        float bandSlope(int band) {
            return Math.min(MAX_SLOPE, slope * BAND_BOOST_DB[band] / BOOST_AT_50HZ * k());
        }

        /**
         * Beyond BassWave's range the engine reacts faster and recovers slower, in proportion,
         * so the larger boost overshoots no more between bass notes than it does at 10.
         */
        float attack() {
            return k() > 1f ? attackMs / k() : attackMs;
        }

        float release() {
            return k() > 1f ? releaseMs * k() : releaseMs;
        }

        float headroomDb() {
            float k = k();
            float g = k * BAND_BOOST_DB[0];
            float thr = onsetAbsDb - volGainDb - 3f + g;
            float over = Math.max(0f, (-3f + g) - thr);
            float steady = Math.max(0f, g - bandSlope(0) * over);
            float extra = headroomExtraDb * k + headroomExtraFarDb * Math.max(0f, k - 1f);
            return Math.min(g, steady + extra);
        }

        Params copy() {
            Params p = new Params();
            p.strength = strength; p.volGainDb = volGainDb; p.slope = slope;
            p.onsetAbsDb = onsetAbsDb; p.attackMs = attackMs; p.releaseMs = releaseMs;
            p.kneeDb = kneeDb; p.headroomExtraDb = headroomExtraDb;
            p.headroomExtraFarDb = headroomExtraFarDb; p.subCutHz = subCutHz;
            p.frameMs = frameMs;
            return p;
        }

        /** True when the engine has to be rebuilt rather than re-parameterised. */
        boolean needsRebuild(Params o) {
            return o == null || o.frameMs != frameMs;
        }

        @Override public String toString() {
            return "strength=" + strength + " volGain=" + volGainDb + " slope=" + slope
                    + " onset=" + onsetAbsDb + " att=" + attack() + " rel=" + release()
                    + " knee=" + kneeDb + " headroom=" + headroomDb() + " subCut=" + subCutHz
                    + " frame=" + frameMs;
        }
    }

    private BassEngine() {}

    static DynamicsProcessing create(int session, Params p) {
        DynamicsProcessing.Config.Builder b = new DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                true, PRE_BANDS,
                true, MBC_BANDS,
                true, POST_BANDS,
                true);
        b.setPreferredFrameDuration(p.frameMs);
        DynamicsProcessing dp = new DynamicsProcessing(0, session, b.build());
        apply(dp, p, null);
        return dp;
    }

    /** previous: what the engine currently holds, to skip the parts that have not changed. */
    static void apply(DynamicsProcessing dp, Params p, Params previous) {
        float k = p.k();

        if (previous == null || previous.strength != p.strength) {
            for (int j = 0; j < TABLE_DB.length; j++) {
                dp.setPreEqBandAllChannelsTo(j, new DynamicsProcessing.EqBand(true,
                        (j + 0.5f) * BIN_HZ, k * TABLE_DB[j]));
            }
            dp.setPreEqBandAllChannelsTo(TABLE_DB.length,
                    new DynamicsProcessing.EqBand(true, 20000f, 0f));
        }

        float onsetRms = p.onsetAbsDb - p.volGainDb - 3f;
        float attack = p.attack();
        float release = p.release();
        for (int i = 0; i < BAND_EDGE_HZ.length; i++) {
            float g = k * BAND_BOOST_DB[i];
            float c = p.bandSlope(i);
            boolean active = c > 0.001f;
            float ratio = active ? 1f / (1f - c) : 1f;
            dp.setMbcBandAllChannelsTo(i, new DynamicsProcessing.MbcBand(true, BAND_EDGE_HZ[i],
                    attack, release, ratio, active ? onsetRms + g : 0f,
                    active ? p.kneeDb : 0f, -90f, 1f, 0f, 0f));
        }
        dp.setMbcBandAllChannelsTo(BAND_EDGE_HZ.length, new DynamicsProcessing.MbcBand(true,
                20000f, attack, release, 1f, 0f, 0f, -90f, 1f, 0f, 0f));

        boolean cut = p.subCutHz > 0f;
        dp.setPostEqBandAllChannelsTo(0, new DynamicsProcessing.EqBand(true,
                cut ? p.subCutHz : 5f, cut ? -18f : 0f));
        dp.setPostEqBandAllChannelsTo(1, new DynamicsProcessing.EqBand(true, 20000f, 0f));

        // The engine's limiter works on block RMS, not peaks, so it cannot stop clipping by
        // itself; headroom does that job. It is set high, as a backstop that only acts on a
        // gross overload (a full-scale sine reads -3 dB here).
        dp.setLimiterAllChannelsTo(new DynamicsProcessing.Limiter(true, true, 0,
                1f, 100f, 10f, -3.5f, 0f));
        dp.setInputGainAllChannelsTo(-p.headroomDb());
    }
}
