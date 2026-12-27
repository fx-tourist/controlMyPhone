package com.controlMyPhone;

import android.app.Activity;
import android.os.Bundle;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;
import android.view.WindowManager;

/** Platform-only independent test window; never packaged in the production APK. */
public class ScreenshotFixtureActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setRequestedOrientation(getIntent().getBooleanExtra("landscape", false)
                ? (getIntent().getBooleanExtra("reverse", false)
                    ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                    : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        final boolean secure = getIntent().getBooleanExtra("secure", true);
        if (secure) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(new View(this) {
            @Override protected void onDraw(Canvas canvas) {
                Paint paint = new Paint();
                int[] colors = {Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW};
                for (int i = 0; i < colors.length; i++) {
                    paint.setColor(colors[i]);
                    canvas.drawRect(0, i * getHeight() / 4f, getWidth(), (i + 1) * getHeight() / 4f, paint);
                }
                paint.setColor(Color.WHITE); paint.setTextSize(64);
                canvas.drawText(secure ? "SECURE TEST" : "NORMAL TEST", 48, getHeight() / 2f, paint);
            }
        });
    }
}
