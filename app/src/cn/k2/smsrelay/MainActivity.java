package cn.k2.smsrelay;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.util.ArrayList;

public class MainActivity extends Activity {
    private WebView wv;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Cfg.init(this);
        boolean dark = isDarkNow();
        int bg = Color.parseColor(dark ? "#11151b" : "#F5F6F8");
        if (Build.VERSION.SDK_INT >= 21) getWindow().setStatusBarColor(bg);

        wv = new WebView(this);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        wv.setBackgroundColor(bg);
        wv.setWebViewClient(new WebViewClient());
        // 不设 WebChromeClient 时，WebView 会静默吞掉 JS 的 alert/confirm（confirm 直接返回 false），
        // 表现为按钮「点了没反应」。这里补上原生对话框兜底。
        wv.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) { result.confirm(); }
                        })
                        .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) { result.cancel(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            @Override public void onCancel(DialogInterface d) { result.cancel(); }
                        })
                        .show();
                return true;
            }

            @Override public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("知道了", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) { result.confirm(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            @Override public void onCancel(DialogInterface d) { result.confirm(); }
                        })
                        .show();
                return true;
            }
        });
        wv.addJavascriptInterface(new Bridge(this, wv), "App");
        setContentView(wv);
        wv.loadUrl("file:///android_asset/index.html");

        Util.log("Main", "App 启动");
        askPermissions();
        RelayService.start(this, RelayService.ACTION_TICK);
        handleIntent(getIntent());
    }

    /** 把状态栏、导航栏、WebView 底色一起切到当前主题，避免深色页面配白边 */
    public void applyThemeColors(boolean dark) {
        int bg = Color.parseColor(dark ? "#11151b" : "#F5F6F8");
        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(bg);
            getWindow().setNavigationBarColor(bg);
            int f = getWindow().getDecorView().getSystemUiVisibility();
            if (dark) f &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            else f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 26) {
                if (dark) f &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                else f |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            getWindow().getDecorView().setSystemUiVisibility(f);
        }
        if (wv != null) wv.setBackgroundColor(bg);
    }

    /** 「跟随系统」时要看系统是否处于深色 */
    private boolean isDarkNow() {
        String t = Cfg.theme();
        if ("dark".equals(t)) return true;
        if ("light".equals(t)) return false;
        try {
            return (getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        } catch (Exception e) { return false; }
    }

    public void askPermissions() {
        if (Build.VERSION.SDK_INT < 23) return;
        ArrayList<String> need = new ArrayList<String>();
        if (checkSelfPermission(Manifest.permission.RECEIVE_SMS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECEIVE_SMS);
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.READ_SMS);
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1001);
    }

    @Override public void onRequestPermissionsResult(int req, String[] ps, int[] rs) {
        super.onRequestPermissionsResult(req, ps, rs);
        if (wv != null) wv.evaluateJavascript("window.onPermResult && window.onPermResult()", null);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handleIntent(i);
    }

    private void handleIntent(Intent i) {
        if (i == null || wv == null) return;
        final String tab = i.getStringExtra("tab");
        if (tab == null) return;
        wv.post(new Runnable() {
            @Override public void run() {
                wv.evaluateJavascript("window.gotoTab && window.gotoTab(" + Util.jq(tab) + ")", null);
            }
        });
    }

    @Override protected void onResume() {
        super.onResume();
        if (wv != null) wv.evaluateJavascript("window.__refresh && window.__refresh()", null);
    }

    @Override public void onBackPressed() {
        if (wv != null) wv.evaluateJavascript("window.__back && window.__back()", null);
    }
}
