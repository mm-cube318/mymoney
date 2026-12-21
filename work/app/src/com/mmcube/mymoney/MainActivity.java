package com.mmcube.mymoney;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

public class MainActivity extends Activity {

    /* 带版本号查询串 + LOAD_NO_CACHE：覆盖安装新 APK 后不会继续使用旧版 HTML 缓存 */
    private static final String HOME_URL = "file:///android_asset/www/index.html?v=404";
    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_STORAGE_PERM = 1002;
    private static final int REQ_NOTIF_PERM = 1003;
    private static final String DOWNLOAD_DIR = "我的记账";
    private static final String NOTIFY_CHANNEL_BUDGET = "budget_alerts";
    private static final int BUDGET_NOTIFY_ID = 1001;

    private WebView webView;
    private Dialog manualDialog;
    private ValueCallback<Uri[]> filePathCallback;
    private String pendingName;
    private String pendingBase64;

    /* 页面加载完成后注入：导出下载接管 + 返回键关闭弹层 */
    private static final String INJECT_JS =
        "(function(){" +
        "  if (window.__mymoneyInjected) return;" +
        "  window.__mymoneyInjected = true;" +
        "  var blobs = {};" +
        "  var origCreate = URL.createObjectURL.bind(URL);" +
        "  URL.createObjectURL = function(b){ var u = origCreate(b); try { blobs[u] = b; } catch(e) {} return u; };" +
        "  document.addEventListener('click', function(ev){" +
        "    var t = ev.target;" +
        "    var a = (t && t.closest) ? t.closest('a[download]') : null;" +
        "    if (!a || !a.href || !a.download) return;" +
        "    if (!window.AndroidBridge || !blobs[a.href]) return;" +
        "    ev.preventDefault(); ev.stopPropagation();" +
        "    var blob = blobs[a.href];" +
        "    var fr = new FileReader();" +
        "    fr.onload = function(){" +
        "      var s = String(fr.result || '');" +
        "      var i = s.indexOf(',');" +
        "      try { AndroidBridge.saveBackup(a.download, i >= 0 ? s.slice(i + 1) : ''); }" +
        "      catch(e) { AndroidBridge.toast('导出失败'); }" +
        "    };" +
        "    fr.readAsDataURL(blob);" +
        "  }, true);" +
        "  window.__mymoneyBack = function(){" +
        "    try {" +
        "      var ic = document.getElementById('iconSheet');" +
        "      if (ic && !ic.hidden) { closeIconPicker(); return true; }" +
        "      var as = document.getElementById('addSheet');" +
        "      if (as && as.classList.contains('show')) { closeAddSheet(); return true; }" +
        "      var ds = document.getElementById('dataSheet');" +
        "      if (ds && ds.classList.contains('show')) { closeDataSheet(); return true; }" +
        "      var bs = document.getElementById('bookSheet');" +
        "      if (bs && bs.classList.contains('show')) { closeBookSheet(); return true; }" +
        "    } catch(e) {}" +
        "    return false;" +
        "  };" +
        "})();";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        createBudgetChannel();
        getWindow().setStatusBarColor(0xFFF7F7F7);
        getWindow().setNavigationBarColor(0xFFF7F7F7);

        webView = findViewById(R.id.webview);
        webView.setBackgroundColor(0xFFF7F7F7);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setMediaPlaybackRequiresUserGesture(true);
        ws.setJavaScriptCanOpenWindowsAutomatically(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
        ws.setTextZoom(100);
        ws.setUserAgentString(ws.getUserAgentString() + " MyMoneyApp/1.0");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme() == null ? "" : uri.getScheme();
                if ("file".equals(scheme) || "javascript".equals(scheme) || "data".equals(scheme)
                        || "blob".equals(scheme)) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                view.evaluateJavascript(INJECT_JS, null);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setCancelable(false)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setCancelable(false)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .setNegativeButton("取消", (d, w) -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "application/json", "text/plain", "application/octet-stream", "*/*"
                });
                if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                try {
                    startActivityForResult(Intent.createChooser(intent, "选择备份文件"), REQ_FILE_CHOOSER);
                } catch (Exception e) {
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this, "没有找到可用的文件管理器", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }
        });

        webView.addJavascriptInterface(new JsBridge(), "AndroidBridge");
        webView.loadUrl(HOME_URL);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER) {
            if (filePathCallback == null) {
                super.onActivityResult(requestCode, resultCode, data);
                return;
            }
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                try {
                    results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                } catch (Exception ignored) {
                }
                if (results == null && data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_STORAGE_PERM) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                writeBackup();
            } else {
                Toast.makeText(this, "未授予存储权限，备份将保存到应用目录", Toast.LENGTH_LONG).show();
                writeBackupToAppDir();
            }
            return;
        }
        if (requestCode == REQ_NOTIF_PERM) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            // 用户允许后系统仍可能整体关闭了应用通知，统一用 hasNotificationPermissionInternal 复核
            dispatchNotifPermission(granted && hasNotificationPermissionInternal());
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    /* ------------------------- 系统通知（预算超支提醒） ------------------------- */

    private void createBudgetChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (nm.getNotificationChannel(NOTIFY_CHANNEL_BUDGET) == null) {
                NotificationChannel ch = new NotificationChannel(
                        NOTIFY_CHANNEL_BUDGET, "预算超支提醒", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("记账预算超支时发送的本机系统通知（不联网）");
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean hasNotificationPermissionInternal() {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            return nm == null || nm.areNotificationsEnabled();
        } catch (Throwable e) {
            return false;
        }
    }

    private void dispatchNotifPermission(final boolean granted) {
        if (webView == null) return;
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "(function(){try{if(window.__mymoneyNotifPerm)window.__mymoneyNotifPerm(" + (granted ? "true" : "false") + ");}catch(e){}})()",
                        null);
            }
        });
    }

    private void openAppNotificationSettingsInternal() {
        try {
            Intent intent;
            if (Build.VERSION.SDK_INT >= 26) {
                intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            } else {
                intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable e) {
            try {
                Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(fallback);
            } catch (Throwable ignored) {
            }
        }
    }

    /* ------------------------- v0.3.7 权限自检与引导 ------------------------- */

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }

    /** 汇总本机权限 / 安装来源 / 监听状态，供页面“权限与环境自检”和“复制诊断信息”使用 */
    private String buildPermissionAudit() {
        JSONObject o = new JSONObject();
        try {
            PackageManager pm = getPackageManager();
            PackageInfo pi = pm.getPackageInfo(getPackageName(), 0);
            o.put("versionName", safeStr(pi.versionName));
            o.put("versionCode", Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : (long) pi.versionCode);
        } catch (Throwable ignored) {
        }
        try {
            o.put("sdkInt", Build.VERSION.SDK_INT);
            o.put("release", safeStr(Build.VERSION.RELEASE));
            o.put("manufacturer", safeStr(Build.MANUFACTURER));
            o.put("brand", safeStr(Build.BRAND));
            o.put("model", safeStr(Build.MODEL));
        } catch (Throwable ignored) {
        }
        try {
            PackageManager pm = getPackageManager();
            String installer = "";
            String initiating = "";
            String originating = "";
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    InstallSourceInfo info = pm.getInstallSourceInfo(getPackageName());
                    initiating = safeStr(info.getInitiatingPackageName());
                    installer = safeStr(info.getInstallingPackageName());
                    originating = safeStr(info.getOriginatingPackageName());
                } catch (Throwable ignored) {
                }
            } else {
                try {
                    installer = safeStr(pm.getInstallerPackageName(getPackageName()));
                } catch (Throwable ignored) {
                }
            }
            o.put("installer", installer);
            o.put("initiatingInstaller", initiating);
            o.put("originatingInstaller", originating);
        } catch (Throwable ignored) {
        }
        try {
            o.put("notificationAccess", PayNotifyListener.isEnabled(this));
        } catch (Throwable e) {
            try { o.put("notificationAccess", false); } catch (Throwable ignored) {}
        }
        try {
            o.put("listener", new JSONObject(PayNotifyListener.getStatusJson(this)));
        } catch (Throwable ignored) {
        }
        try {
            o.put("keepAliveRunning", KeepAliveService.isRunning());
        } catch (Throwable ignored) {
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            boolean appEnabled = nm != null && nm.areNotificationsEnabled();
            o.put("appNotificationsEnabled", appEnabled);
            boolean needPost = Build.VERSION.SDK_INT >= 33;
            o.put("requiresPostNotifications", needPost);
            boolean postGranted = !needPost || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
            o.put("postNotificationsGranted", postGranted);
            boolean chEnabled = true;
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel ch = nm.getNotificationChannel(NOTIFY_CHANNEL_BUDGET);
                chEnabled = ch != null && ch.getImportance() != NotificationManager.IMPORTANCE_NONE;
            }
            o.put("budgetChannelEnabled", chEnabled);
        } catch (Throwable ignored) {
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            o.put("ignoringBatteryOptimizations", pm != null && pm.isIgnoringBatteryOptimizations(getPackageName()));
            o.put("powerSaveMode", pm != null && pm.isPowerSaveMode());
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    private void openAppDetailsSettingsInternal() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable ignored) {
        }
    }

    private void requestIgnoreBatteryOptimizationsInternal() {
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Intent list = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            list.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(list);
        } catch (Throwable e) {
            openAppDetailsSettingsInternal();
        }
    }

    /** 尝试各厂商的自启动 / 后台管理页，找不到则退回应用详情 */
    private void openAutoStartSettingsInternal() {
        String[][] targets = {
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"},
                {"com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.hihonor.systemmanager", "com.hihonor.systemmanager.optimize.process.ProtectActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
                {"com.oplus.safecenter", "com.oplus.safecenter.permission.startupapp.StartupAppListActivity"},
                {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
                {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
                {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"},
                {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                {"com.letv.android.letvsafe", "com.letv.android.letvsafe.AutobootManageActivity"},
                {"com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"},
                {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"},
                {"com.meizu.safe", "com.meizu.safe.security.SHOW_APPSEC"},
                {"com.transsion.phonemaster", "com.transsion.phonemaster.ui.startup.StartupManagerActivity"}
        };
        for (String[] t : targets) {
            try {
                Intent intent = new Intent();
                intent.setComponent(new android.content.ComponentName(t[0], t[1]));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                return;
            } catch (Throwable ignored) {
            }
        }
        openAppDetailsSettingsInternal();
    }

    @Override
    public void onBackPressed() {
        if (manualDialog != null && manualDialog.isShowing()) {
            manualDialog.dismiss();
            return;
        }
        if (webView == null || webView.getUrl() == null) {
            super.onBackPressed();
            return;
        }
        webView.evaluateJavascript(
                "(function(){try{return (window.__mymoneyBack && window.__mymoneyBack()) ? '1' : '0';}catch(e){return '0';}})()",
                value -> {
                    if (!"\"1\"".equals(value)) {
                        if (webView.canGoBack()) {
                            webView.goBack();
                        } else {
                            finish();
                        }
                    }
                });
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) {
            webView.onPause();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // v0.3.8：授权仍在但服务未被系统绑定时（vivo/OriginOS 清理后台后常见），回前台自动退避重绑
        try {
            PayNotifyListener.ensureBound(this);
        } catch (Throwable ignored) {
        }
        // v0.3.9：已授权监听 / 无障碍时自动拉起前台常驻服务，清理后台后由看门狗自动重绑
        try {
            if (PayNotifyListener.isEnabled(this)) {
                KeepAliveService.start(this);
            }
        } catch (Throwable ignored) {
        }
        if (webView != null) {
            webView.onResume();
            webView.evaluateJavascript(
                    "(function(){try{if(window.__mymoneyRefreshPending)window.__mymoneyRefreshPending();}catch(e){}})()",
                    null);
        }
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            ViewGroup parent = (ViewGroup) webView.getParent();
            if (parent != null) {
                parent.removeView(webView);
            }
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    /* ------------------------- JS 桥 ------------------------- */

    public class JsBridge {
        @JavascriptInterface
        public void saveBackup(String name, String base64) {
            if (base64 == null || base64.isEmpty()) {
                return;
            }
            pendingName = sanitize(name);
            pendingBase64 = base64;
            if (Build.VERSION.SDK_INT < 29
                    && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(() -> requestPermissions(
                        new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE_PERM));
                return;
            }
            writeBackup();
        }

        @JavascriptInterface
        public void toast(String msg) {
            if (msg == null) {
                return;
            }
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }

        /* ---------- v0.3.1 支付通知待确认队列 ---------- */

        @JavascriptInterface
        public String getPendingPayments() {
            return PayNotifyListener.getPendingJson(MainActivity.this);
        }

        @JavascriptInterface
        public boolean removePendingPayment(String id) {
            return PayNotifyListener.removePending(MainActivity.this, id);
        }

        @JavascriptInterface
        public void clearPendingPayments() {
            PayNotifyListener.clearPending(MainActivity.this);
        }

        @JavascriptInterface
        public boolean hasNotificationAccess() {
            return PayNotifyListener.isEnabled(MainActivity.this);
        }

        @JavascriptInterface
        public void openNotificationSettings() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                } catch (Exception e) {
                    try {
                        Intent fallback = new Intent(Settings.ACTION_SETTINGS);
                        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(fallback);
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        /* ---------- v0.3.6 监听状态 / 诊断 ---------- */

        @JavascriptInterface
        public String getListenerStatus() {
            return PayNotifyListener.getStatusJson(MainActivity.this);
        }

        @JavascriptInterface
        public String getNotifyDiagnostics() {
            return PayNotifyListener.getDiagJson(MainActivity.this);
        }

        /* ---------- v0.3.6 系统通知（预算超支提醒原生通道） ---------- */

        @JavascriptInterface
        public boolean hasNotificationPermission() {
            return hasNotificationPermissionInternal();
        }

        @JavascriptInterface
        public void requestNotificationPermission() {
            runOnUiThread(() -> {
                try {
                    if (hasNotificationPermissionInternal()) {
                        dispatchNotifPermission(true);
                        return;
                    }
                    if (Build.VERSION.SDK_INT >= 33
                            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
                        return;
                    }
                    // 已有运行时权限但通知被系统 / 渠道关闭：跳到本应用通知设置，返回时 onResume 会再次检测
                    openAppNotificationSettingsInternal();
                } catch (Throwable e) {
                    dispatchNotifPermission(false);
                }
            });
        }

        @JavascriptInterface
        public void openAppNotificationSettings() {
            runOnUiThread(() -> openAppNotificationSettingsInternal());
        }

        @JavascriptInterface
        public boolean showBudgetNotification(String title, String body) {
            try {
                if (!hasNotificationPermissionInternal()) return false;
                String t = (title == null || title.trim().isEmpty()) ? "预算超支提醒" : title.trim();
                String b = body == null ? "" : body;
                Intent it = new Intent(MainActivity.this, MainActivity.class);
                it.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                PendingIntent pi = PendingIntent.getActivity(MainActivity.this, 0, it,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                Notification.Builder bd = Build.VERSION.SDK_INT >= 26
                        ? new Notification.Builder(MainActivity.this, NOTIFY_CHANNEL_BUDGET)
                        : new Notification.Builder(MainActivity.this);
                bd.setSmallIcon(R.drawable.ic_stat_money)
                        .setContentTitle(t)
                        .setContentText(b)
                        .setStyle(new Notification.BigTextStyle().bigText(b))
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(false)
                        .setContentIntent(pi);
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm == null) return false;
                nm.notify(BUDGET_NOTIFY_ID, bd.build());
                return true;
            } catch (Throwable e) {
                return false;
            }
        }

        /* ---------- v0.3.8 自动重绑 / 自检通知 / 无障碍 ---------- */

        @JavascriptInterface
        public void requestListenerRebind() {
            runOnUiThread(() -> {
                try {
                    PayNotifyListener.ensureBound(MainActivity.this);
                } catch (Throwable ignored) {
                }
            });
        }

        /** 应用自己发一条带标记的通知，让监听服务抓取自证“绑定与回调是否通” */
        @JavascriptInterface
        public boolean sendTestNotification() {
            try {
                if (!hasNotificationPermissionInternal()) return false;
                Notification.Builder bd = Build.VERSION.SDK_INT >= 26
                        ? new Notification.Builder(MainActivity.this, NOTIFY_CHANNEL_BUDGET)
                        : new Notification.Builder(MainActivity.this);
                String t = "我的记账 · 通知监听自检";
                String b = PayNotifyListener.TEST_MARK + " 自检测试通知：能看到这条说明系统通知正常";
                bd.setSmallIcon(R.drawable.ic_stat_money)
                        .setContentTitle(t)
                        .setContentText(b)
                        .setStyle(new Notification.BigTextStyle().bigText(b))
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(true);
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm == null) return false;
                nm.notify(1002, bd.build());
                return true;
            } catch (Throwable e) {
                return false;
            }
        }

        @JavascriptInterface
        public void openManual() {
            runOnUiThread(() -> {
                try { showManualDialog(); } catch (Throwable ignored) { }
            });
        }

        @JavascriptInterface
        public void setTextZoom(int percent) {
            runOnUiThread(() -> {
                try {
                    int v = Math.max(80, Math.min(160, percent));
                    if (webView != null) webView.getSettings().setTextZoom(v);
                } catch (Throwable ignored) {
                }
            });
        }

        @JavascriptInterface
        public boolean isKeepAliveRunning() {
            return KeepAliveService.isRunning();
        }

        @JavascriptInterface
        public void startKeepAlive() {
            runOnUiThread(() -> {
                try {
                    KeepAliveService.start(MainActivity.this);
                } catch (Throwable ignored) {
                }
            });
        }

        @JavascriptInterface
        public void openAccessibilitySettings() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                } catch (Throwable e) {
                    openAppDetailsSettingsInternal();
                }
            });
        }

        /* ---------- v0.3.7 权限自检与设置入口 ---------- */

        @JavascriptInterface
        public String getPermissionAudit() {
            return buildPermissionAudit();
        }

        @JavascriptInterface
        public void openAppDetailsSettings() {
            runOnUiThread(() -> openAppDetailsSettingsInternal());
        }

        @JavascriptInterface
        public void requestIgnoreBatteryOptimizations() {
            runOnUiThread(() -> requestIgnoreBatteryOptimizationsInternal());
        }

        @JavascriptInterface
        public void openAutoStartSettings() {
            runOnUiThread(() -> openAutoStartSettingsInternal());
        }

        @JavascriptInterface
        public void copyToClipboard(String label, String text) {
            if (text == null) return;
            final String lb = (label == null || label.isEmpty()) ? "我的记账诊断" : label;
            runOnUiThread(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm == null) return;
                    cm.setPrimaryClip(ClipData.newPlainText(lb, text));
                    Toast.makeText(MainActivity.this, "已复制诊断信息，可直接粘贴发送", Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            });
        }
    }

    /** v0.5.2：应用内独立窗口加载打包在 assets/www/manual.html 的使用说明手册 */
    private void showManualDialog() {
        if (manualDialog != null && manualDialog.isShowing()) return;
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(20 * getResources().getDisplayMetrics().density);
        root.setBackground(bg);
        root.setClipToOutline(true);
        root.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), 20 * getResources().getDisplayMetrics().density);
            }
        });
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(10), dp(8), dp(10));
        TextView title = new TextView(this);
        title.setText("使用说明");
        title.setTextSize(16);
        title.setTextColor(0xFF17201B);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button close = new Button(this);
        close.setText("关闭");
        close.setTextSize(13);
        close.setTextColor(0xFF2D8A46);
        close.setBackgroundColor(Color.TRANSPARENT);
        bar.addView(close);
        root.addView(bar);
        View line = new View(this);
        line.setBackgroundColor(0xFFEAEAEA);
        root.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        final WebView wv = new WebView(this);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowFileAccessFromFileURLs(true);
        ws.setAllowUniversalAccessFromFileURLs(true);
        wv.setBackgroundColor(0xFFF3F5F4);
        wv.loadUrl("file:///android_asset/www/manual.html");
        root.addView(wv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        d.setContentView(root);
        close.setOnClickListener(v -> d.dismiss());
        d.setOnDismissListener(di -> { manualDialog = null; try { wv.destroy(); } catch (Throwable ignored) { } });
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            w.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.94f),
                    (int) (getResources().getDisplayMetrics().heightPixels * 0.88f));
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.gravity = Gravity.CENTER;
            w.setAttributes(lp);
        }
        manualDialog = d;
        d.show();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private String sanitize(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "我的记账备份.json";
        }
        String cleaned = name.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        return cleaned.isEmpty() ? "我的记账备份.json" : cleaned;
    }

    private void writeBackup() {
        final String name = pendingName;
        final String b64 = pendingBase64;
        if (b64 == null) {
            return;
        }
        new Thread(() -> {
            String where = null;
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                where = saveBytes(name, data);
            } catch (Exception ignored) {
            }
            final String msg = where == null
                    ? "备份保存失败"
                    : "备份已保存到 " + where;
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
        }).start();
    }

    private void writeBackupToAppDir() {
        final String name = pendingName;
        final String b64 = pendingBase64;
        if (b64 == null) {
            return;
        }
        new Thread(() -> {
            String where = null;
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                where = saveToAppDir(name, data);
            } catch (Exception ignored) {
            }
            final String msg = where == null
                    ? "备份保存失败"
                    : "备份已保存到 " + where;
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
        }).start();
    }

    private String saveBytes(String name, byte[] data) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + File.separator + DOWNLOAD_DIR);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) {
                    return saveToAppDir(name, data);
                }
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os == null) {
                    return saveToAppDir(name, data);
                }
                os.write(data);
                os.flush();
                os.close();
                return "下载/" + DOWNLOAD_DIR + "/" + name;
            }
            File dir = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    DOWNLOAD_DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                return saveToAppDir(name, data);
            }
            File file = new File(dir, name);
            FileOutputStream fos = new FileOutputStream(file);
            fos.write(data);
            fos.flush();
            fos.close();
            return "下载/" + DOWNLOAD_DIR + "/" + name;
        } catch (Exception e) {
            return saveToAppDir(name, data);
        }
    }

    private String saveToAppDir(String name, byte[] data) {
        try {
            File dir = new File(getExternalFilesDir(null) != null
                    ? getExternalFilesDir(null)
                    : getFilesDir(), "backup");
            if (!dir.exists() && !dir.mkdirs()) {
                return null;
            }
            File file = new File(dir, name);
            FileOutputStream fos = new FileOutputStream(file);
            fos.write(data);
            fos.flush();
            fos.close();
            return file.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }
}
