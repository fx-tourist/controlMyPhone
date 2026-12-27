package com.controlMyPhone;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.webkit.WebView;

/** Test-only HTML editor. Counts blur events so recovery cannot silently reset input focus. */
public class KeyboardWebFixtureActivity extends Activity {
    private WebView web;
    private final BroadcastReceiver read = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            PendingResult pending = goAsync();
            web.evaluateJavascript("JSON.stringify({value:document.getElementById('editor').value,focused:document.activeElement.id,blurs:window.blurs})",
                result -> { pending.setResultData(result); pending.finish(); });
        }
    };
    // Independent test APK: use platform registration and supply explicit flags on API33+.
    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        setContentView(web);
        web.loadDataWithBaseURL("https://keyboard-fixture.invalid/", "<html><meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<body><input id='editor' aria-label='Web editor' style='font-size:24px;width:90%;height:60px' onblur='window.blurs++'>"
            + "<script>window.blurs=0</script></body></html>", "text/html", "UTF-8", null);
        IntentFilter filter = new IntentFilter("com.controlMyPhone.test.WEB_IME_STATE");
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(read, filter, Context.RECEIVER_EXPORTED);
        else registerReceiver(read, filter);
    }
    @Override protected void onDestroy() { unregisterReceiver(read); web.destroy(); super.onDestroy(); }
}
