package dev.local.deepwave;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

/** One screen: master switch, and a strength slider remembered per output device. */
public class MainActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private Switch master;
    private SeekBar strength;
    private TextView deviceTitle;
    private TextView strengthValue;
    private TextView statusView;
    private String shownKey = "";
    private boolean userTouching;
    private int defaultTextColor;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            render();
            main.postDelayed(this, 700);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        int pad = dp(24);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView intro = text("Boosts deep bass on whatever you are listening through, and backs "
                + "off by itself when the bass is already loud, so it does not distort.", 14);
        root.addView(intro);

        master = new Switch(this);
        master.setText("Dynamic bass");
        master.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        master.setPadding(0, dp(24), 0, dp(8));
        master.setChecked(Prefs.enabled(this));
        master.setOnCheckedChangeListener((v, on) -> {
            Prefs.setEnabled(this, on);
            EngineService.poke(this);
        });
        root.addView(master);

        deviceTitle = text("", 14);
        deviceTitle.setPadding(0, dp(24), 0, dp(2));
        deviceTitle.setAlpha(0.7f);
        root.addView(deviceTitle);
        defaultTextColor = deviceTitle.getCurrentTextColor();

        strengthValue = text("", 16);
        strengthValue.setPadding(0, 0, 0, dp(4));
        root.addView(strengthValue);

        strength = new SeekBar(this);
        strength.setMax((int) BassEngine.MAX_STRENGTH);
        strength.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean fromUser) {
                if (!fromUser) return;
                Prefs.setStrength(MainActivity.this, EngineService.deviceKey, v);
                showStrength(v);
                EngineService.poke(MainActivity.this);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { userTouching = true; }
            @Override public void onStopTrackingTouch(SeekBar s) { userTouching = false; }
        });
        root.addView(strength);

        // Scale under the slider: BassWave's own range ends a third of the way along.
        LinearLayout ends = new LinearLayout(this);
        ends.setOrientation(LinearLayout.HORIZONTAL);
        TextView low = text("Off", 12);
        TextView mark = text("\u25B2 BassWave max", 12);
        TextView high = text("3\u00D7 BassWave", 12);
        high.setGravity(Gravity.END);
        ends.addView(low, new LinearLayout.LayoutParams(0, -2, BassEngine.BASSWAVE_MAX));
        ends.addView(mark, new LinearLayout.LayoutParams(-2, -2));
        ends.addView(high, new LinearLayout.LayoutParams(0, -2,
                BassEngine.MAX_STRENGTH - BassEngine.BASSWAVE_MAX));
        root.addView(ends);

        TextView range = text("1 to 10 covers what BassWave does; 10 is its Strong setting, the "
                + "most HeyMelody offers. 11 to 30 goes beyond that, up to three times the boost. "
                + "The further past 10 you go, the quieter everything else gets, because the app "
                + "has to leave room for the bass so it does not distort.", 12);
        range.setPadding(0, dp(12), 0, 0);
        range.setAlpha(0.7f);
        root.addView(range);

        statusView = text("", 14);
        statusView.setPadding(0, dp(28), 0, 0);
        root.addView(statusView);

        TextView note = text("Each output (earbuds, headphones, speaker) keeps its own strength. "
                + "Set it to 0 for earbuds that already have their own bass feature turned on.", 12);
        note.setPadding(0, dp(28), 0, 0);
        note.setAlpha(0.7f);
        root.addView(note);

        Button measure = new Button(this);
        measure.setText("Measure earbuds");
        measure.setOnClickListener(v -> startActivity(new Intent(this, MeasureActivity.class)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(28);
        root.addView(measure, lp);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(root);
        setContentView(scroll);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (Prefs.enabled(this)) EngineService.poke(this);
        main.post(tick);
    }

    @Override protected void onPause() {
        main.removeCallbacks(tick);
        super.onPause();
    }

    private void render() {
        String key = EngineService.deviceKey;
        boolean known = !key.isEmpty();
        deviceTitle.setText(known ? "Strength for " + EngineService.deviceLabel
                : "Strength (turn on to detect the output)");
        strength.setEnabled(known);
        if (known && !userTouching && !key.equals(shownKey)) {
            shownKey = key;
        }
        if (known && !userTouching) {
            int v = Math.round(Prefs.strength(this, key, EngineService.deviceKind));
            if (strength.getProgress() != v) strength.setProgress(v);
            showStrength(v);
        }
        statusView.setText(EngineService.status);
    }

    /** Says in words where the setting sits relative to BassWave's own maximum. */
    static String label(int v) {
        int max = (int) BassEngine.BASSWAVE_MAX;
        if (v <= 0) return "Off";
        if (v < max) return "Strength " + v;
        if (v == max) return "Strength " + v + " \u00B7 BassWave's maximum";
        return String.format("Strength %d \u00B7 beyond BassWave (%.1f\u00D7 its maximum)",
                v, v / BassEngine.BASSWAVE_MAX);
    }

    private void showStrength(int v) {
        strengthValue.setText(label(v));
        strengthValue.setTextColor(v > BassEngine.BASSWAVE_MAX ? 0xFFFF9800 : defaultTextColor);
    }

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
