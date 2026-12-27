package dev.local.deepwave;

import android.content.Context;
import android.content.SharedPreferences;

/** Stored settings: the master switch and one strength per output device. */
final class Prefs {
    static final int KIND_SPEAKER = 0;
    static final int KIND_HEADPHONES = 1;
    static final int KIND_OTHER = 2;

    private Prefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("dw", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return sp(c).getBoolean("enabled", false);
    }

    static void setEnabled(Context c, boolean on) {
        sp(c).edit().putBoolean("enabled", on).apply();
    }

    /** The phone's own speaker cannot reproduce deep bass, so it starts at 0. */
    static float defaultStrength(int kind) {
        return kind == KIND_SPEAKER ? 0f : 6f;
    }

    static float strength(Context c, String deviceKey, int kind) {
        float v = sp(c).getFloat("s:" + deviceKey, defaultStrength(kind));
        return Math.max(0f, Math.min(BassEngine.MAX_STRENGTH, v));
    }

    static void setStrength(Context c, String deviceKey, float v) {
        sp(c).edit().putFloat("s:" + deviceKey, v).apply();
    }
}
