package com.controlMyPhone;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;

/** Independent editor in the test APK; uses only platform classes in its own process. */
public class KeyboardFixtureActivity extends Activity {
    private EditText editor;
    private final BroadcastReceiver probe = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String operation = intent.getStringExtra("operation");
            if ("hide".equals(operation)) {
                if (Build.VERSION.SDK_INT >= 30) getWindow().getDecorView().getWindowInsetsController().hide(WindowInsets.Type.ime());
                else ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(editor.getWindowToken(), 0);
            } else if ("show".equals(operation)) {
                editor.requestFocus();
                ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(editor, 0);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                android.util.Log.i("ImeRestoreFixture", "operation=" + operation + " visible=" +
                    getWindow().getDecorView().getRootWindowInsets().isVisible(WindowInsets.Type.ime()) +
                    "focused=" + editor.hasFocus());
            }
        }
    };

    // The fixture runs as the independent test APK, without the target's AndroidX runtime.
    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag") // Pre-33 branch; 33+ supplies the explicit flag.
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean initiallyHidden = getIntent().getBooleanExtra("initiallyHidden", false);
        if (initiallyHidden) getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN |
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        editor = new EditText(this);
        editor.setHint("Keyboard fixture");
        editor.setSingleLine(true);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return insets;
        });
        layout.addView(editor, new LinearLayout.LayoutParams(-1, -2));
        setContentView(layout);
        IntentFilter filter = new IntentFilter("com.controlMyPhone.test.IME_RESTORE_PROBE");
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(probe, filter, Context.RECEIVER_EXPORTED);
        else registerReceiver(probe, filter);
        editor.requestFocus();
        if (!initiallyHidden) editor.postDelayed(() -> ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
            .showSoftInput(editor, 0), 300);
    }

    @Override protected void onDestroy() { unregisterReceiver(probe); super.onDestroy(); }
}
