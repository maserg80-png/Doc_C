package ua.serg.cubearrows;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;

public class MainActivity extends Activity {
    private WebView web;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#dfe3ea"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setTextZoom(100);
        s.setMediaPlaybackRequiresUserGesture(false);
        // не даємо телефону примусово перефарбовувати гру в темну тему
        if (android.os.Build.VERSION.SDK_INT <= 32) s.setForceDark(WebSettings.FORCE_DARK_OFF);
        web.setForceDarkAllowed(false);
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("goBack()", handled -> { if (!"true".equals(handled)) finish(); });
    }

    @Override protected void onPause() { super.onPause(); web.evaluateJavascript("pauseAudio()", null); web.onPause(); }
    @Override protected void onResume() { super.onResume(); web.onResume(); web.evaluateJavascript("window.resumeAudio&&resumeAudio()", null); }
}
