package dev.local.deepwave;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;

/**
 * Guided measurement of an earbud's own bass feature: the same test tones are recorded through
 * the phone's microphone once per earbud setting, so the settings can be compared afterwards.
 *
 * Started with the extra "auto" (a file name) it runs one recording straight away and closes,
 * which is how tuning runs are driven over adb.
 */
public class MeasureActivity extends Activity {
    /** Volume percentages and levels are kept moderate: the earbud sits on a microphone. */
    static final String SEQ_FULL =
            "v:55;t:1000:0.3:-20;s:0.4;"
            + "w:20:2000:6:-36;s:0.3;w:20:2000:6:-24;s:0.3;w:20:2000:6:-12;s:0.3;"
            + "t:50:0.7:-42;t:50:0.7:-36;t:50:0.7:-30;t:50:0.7:-24;t:50:0.7:-18;t:50:0.7:-12;t:50:0.7:-6;s:0.3;"
            + "t:100:0.7:-42;t:100:0.7:-36;t:100:0.7:-30;t:100:0.7:-24;t:100:0.7:-18;t:100:0.7:-12;t:100:0.7:-6;s:0.3;"
            + "t:60:1.5:-36;t:60:1.5:-12;t:60:1.5:-36;s:0.3;"
            + "m:60:1000:1.5:-36:-30;m:60:1000:1.5:-10:-30;m:60:1000:1.5:-36:-30;s:0.3;"
            + "v:85;t:1000:0.3:-20;s:0.4;"
            + "w:20:2000:6:-36;s:0.3;w:20:2000:6:-18;s:0.3;"
            + "t:50:0.7:-36;t:50:0.7:-24;t:50:0.7:-12;s:0.3";
    static final String SEQ_CHECK = "v:85;t:1000:0.3:-20;s:0.2;w:30:600:2.5:-18;s:0.2";

    private static final String[][] STEPS = {
            {"bw_off_1", "BassWave OFF"},
            {"bw_min", "BassWave ON, slider fully to Weak"},
            {"bw_mid", "BassWave ON, slider in the middle"},
            {"bw_max", "BassWave ON, slider fully to Strong"},
            {"bw_off_2", "BassWave OFF again"},
    };

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView stepView;
    private TextView resultView;
    private Button checkButton;
    private Button stepButton;
    private CheckBox safe;
    private ProgressBar bar;
    private int step;
    private boolean busy;
    private boolean levelOk;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        root.addView(text("Measure the earbuds' own bass feature", 20));
        TextView how = text(
                "1. Connect the earbuds and take them OUT of your ears.\n"
                + "2. In HeyMelody set noise control to Off.\n"
                + "3. Press one earbud's tip over the microphone hole on the bottom edge of the "
                + "phone and fix it there with tape or a rubber band. It must not move until "
                + "the last step is done. Put the other earbud in its case.\n"
                + "4. Keep the room quiet. Each step plays about a minute of test tones.", 14);
        how.setPadding(0, dp(12), 0, dp(12));
        root.addView(how);

        safe = new CheckBox(this);
        safe.setText("The earbuds are not in my ears");
        safe.setOnCheckedChangeListener((v, on) -> render());
        root.addView(safe);

        checkButton = new Button(this);
        checkButton.setText("Check level (5 seconds)");
        checkButton.setOnClickListener(v -> runCheck());
        root.addView(checkButton);

        stepView = text("", 16);
        stepView.setPadding(0, dp(20), 0, dp(8));
        root.addView(stepView);

        stepButton = new Button(this);
        stepButton.setOnClickListener(v -> runStep());
        root.addView(stepButton);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        root.addView(bar);

        resultView = text("", 13);
        resultView.setPadding(0, dp(16), 0, 0);
        root.addView(resultView);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(root);
        setContentView(scroll);

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, 2);
        }

        String auto = getIntent().getStringExtra("auto");
        if (auto != null) {
            // adb-driven runs must work while the phone sits locked with the earbud taped on
            setShowWhenLocked(true);
            setTurnScreenOn(true);
            String seq = getIntent().getStringExtra("seq");
            runAuto(auto, seq != null ? seq : SEQ_FULL);
        } else {
            // The comparison is about the earbuds alone, so our own effect stays out of it.
            Prefs.setEnabled(this, false);
            EngineService.poke(this);
        }
        render();
    }

    private File fileFor(String name) {
        return new File(getExternalFilesDir("measure"), name + ".wav");
    }

    private void render() {
        boolean ready = safe.isChecked() && !busy;
        checkButton.setEnabled(ready);
        if (step < STEPS.length) {
            stepView.setText("Step " + (step + 1) + " of " + STEPS.length + ": in HeyMelody set "
                    + STEPS[step][1] + ", come back here, then tap Record.");
            stepButton.setText("Record step " + (step + 1));
            stepButton.setEnabled(ready && levelOk);
        } else {
            stepView.setText("All steps recorded. You can take the earbud off the microphone "
                    + "and tell Claude it is done.");
            stepButton.setText("Done");
            stepButton.setEnabled(false);
        }
    }

    private void runCheck() {
        busy = true;
        render();
        new Thread(() -> {
            Measurer.Result r = Measurer.run(this, SEQ_CHECK, fileFor("check"),
                    f -> main.post(() -> bar.setProgress((int) (f * 1000))));
            main.post(() -> {
                busy = false;
                String verdict;
                if (r.error != null) {
                    verdict = "Failed: " + r.error;
                } else if (r.peakDb > -3f) {
                    verdict = "Too loud for the microphone. Move the earbud slightly so it is "
                            + "not sealed so tightly, and check again.";
                } else if (r.peakDb < -40f) {
                    verdict = "Too quiet. Make sure the sound comes from the earbud and its tip "
                            + "sits right over the small microphone hole next to the charging "
                            + "port, then check again.";
                } else {
                    verdict = "Level is good.";
                    levelOk = true;
                }
                resultView.setText(String.format("Level check: peak %.1f dB. %s", r.peakDb, verdict));
                render();
            });
        }, "DeepWaveMeasure").start();
    }

    private void runStep() {
        final int s = step;
        busy = true;
        render();
        new Thread(() -> {
            Measurer.Result r = Measurer.run(this, SEQ_FULL, fileFor(STEPS[s][0]),
                    f -> main.post(() -> bar.setProgress((int) (f * 1000))));
            main.post(() -> {
                busy = false;
                if (r.error != null) {
                    resultView.setText("Step " + (s + 1) + " failed: " + r.error + ". Tap Record to retry.");
                } else {
                    resultView.setText(String.format("Step %d recorded (%.0f s, peak %.1f dB).",
                            s + 1, r.seconds, r.peakDb));
                    step = s + 1;
                }
                render();
            });
        }, "DeepWaveMeasure").start();
    }

    private void runAuto(String name, String seq) {
        busy = true;
        stepView.setText("Automatic run: " + name);
        new Thread(() -> {
            // give the permission dialog / window a moment on first use
            try { Thread.sleep(800); } catch (InterruptedException ignored) { }
            int rate = getIntent().getIntExtra("rate", Measurer.RATE);
            Measurer.Result r = Measurer.run(this, seq, fileFor(name),
                    f -> main.post(() -> bar.setProgress((int) (f * 1000))), rate);
            Log.i(EngineService.TAG, "auto: " + name + (r.error != null ? " FAILED " + r.error
                    : " ok peak=" + r.peakDb + " seconds=" + r.seconds));
            main.post(this::finish);
        }, "DeepWaveMeasure").start();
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
