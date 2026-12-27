package com.controlMyPhone;

import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;

/** Harmless full-screen tap target for end-to-end timing and tree observation tests. */
public final class SequenceFixtureActivity extends Activity {
    private int count;
    private long previous;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        TextView target = new TextView(this);
        target.setGravity(Gravity.CENTER);
        target.setTextSize(32);
        target.setText("Sequence ready");
        boolean fixed = getIntent().getBooleanExtra("fixed", false);
        target.setOnClickListener(view -> {
            long now = SystemClock.elapsedRealtime();
            count++;
            Log.i("SequenceFixture", "tap=" + count + " deltaMs=" + (previous == 0 ? 0 : now - previous));
            previous = now;
            if (!fixed) target.setText("Tap " + count);
        });
        setContentView(target);
    }
}
