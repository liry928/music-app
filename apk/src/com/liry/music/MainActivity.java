package com.liry.music;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Rect;
import android.media.MediaMetadataRetriever;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.UnknownHostException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int REQ_PICK_DIR = 1001;
    private static final int REQ_PICK_COVER = 1002;
    private static final int REQ_PICK_PLCOVER = 1003;
    private static final String REPO_API = "https://api.github.com/repos/liry928/music-app/releases/latest";
    private static final String REPO_ATOM = "https://github.com/liry928/music-app/releases.atom";
    private static final String REPO_DOWNLOAD_BASE = "https://github.com/liry928/music-app/releases/download/";
    private static final String APK_ASSET_NAME = "music.apk";
    private static final long MANUAL_CHECK_COOLDOWN_MS = 2500L;

    private WebView webView;
    private View splashView;
    private WebView splashWebView;
    private boolean splashLoaded = false;
    private boolean pageReady = false;
    private SharedPreferences prefs;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private boolean isCheckingUpdate = false;
    private boolean isDownloading = false;
    private boolean pendingManualCheck = false;
    private boolean pendingInstallAfterPermission = false;
    private boolean pendingCleanup = false;
    private long lastManualCheckAt = 0L;
    private int viewportHeight = 0;
    private AlertDialog updateDialog = null;
    private String pendingCoverArtist = null;
    private int pendingCoverSlot = 0;
    private volatile boolean dirScanRunning = false;
    private String pendingPlaylistCoverId = null;

    private static final List<String> AUDIO_EXT = Arrays.asList(
            ".m4a", ".mp3", ".flac", ".wav", ".ogg", ".aac", ".opus", ".wma", ".aiff", ".m4b");

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!PlaybackService.STATE_EVENT.equals(intent.getAction())) return;
            String event = intent.getStringExtra(PlaybackService.EXTRA_EVENT);
            if (event == null) event = "state";
            JSONObject o = new JSONObject();
            try {
                o.put("event", event);
                o.put("position", intent.getIntExtra("position", 0));
                o.put("duration", intent.getIntExtra("duration", 0));
                o.put("playing", intent.getBooleanExtra("playing", false));
                o.put("speed", intent.getFloatExtra("speed", 1.0f));
                String m = intent.getStringExtra("mode");
                o.put("mode", m == null ? "" : m);
                String u = intent.getStringExtra("uri");
                o.put("uri", u == null ? "" : u);
                String t = intent.getStringExtra("title");
                o.put("title", t == null ? "" : t);
                if (!"tick".equals(event)) {
                    o.put("baseIndex", intent.getIntExtra("baseIndex", -1));
                    o.put("curFromUpNext", intent.getBooleanExtra("curFromUpNext", false));
                    o.put("orphan", intent.getBooleanExtra("orphan", false));
                    o.put("baseNextRandom", intent.getBooleanExtra("baseNextRandom", false));
                    String base = intent.getStringExtra("base");
                    o.put("base", base == null ? "[]" : base);
                    String baseTitles = intent.getStringExtra("baseTitles");
                    o.put("baseTitles", baseTitles == null ? "[]" : baseTitles);
                    String upNext = intent.getStringExtra("upNext");
                    o.put("upNext", upNext == null ? "[]" : upNext);
                    String upNextTitles = intent.getStringExtra("upNextTitles");
                    o.put("upNextTitles", upNextTitles == null ? "[]" : upNextTitles);
                }
            } catch (Exception ignored) {}
            webView.evaluateJavascript("window.__onPlaybackState(" + jsQuote(o.toString()) + ");", null);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("music_prefs", MODE_PRIVATE);
        AppLog.init(this);
        AppLog.installCrashHandler();
        AppLog.i("App", "启动 " + currentVersionName());

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#f4f5f7"));
        // 启动背景：纯色底 + 应用图标，盖在 WebView 上面；首屏画好后由 JS 通知淡出
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#f4f5f7"));
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        FrameLayout splash = new FrameLayout(this);
        splash.setBackgroundColor(Color.parseColor("#f4f5f7"));
        WebView splashWeb = new WebView(this);
        splashWeb.setBackgroundColor(Color.parseColor("#D9DAE0"));
        WebSettings ss = splashWeb.getSettings();
        ss.setJavaScriptEnabled(true);
        ss.setAllowFileAccess(true);
        ss.setBlockNetworkLoads(true);   // 启动页纯本地，不联网
        splash.addView(splashWeb, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(splash, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        splashView = splash;
        splashWebView = splashWeb;
        splashWeb.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                splashLoaded = true;
                hideSplashIfReady();
            }
        });
        splashWeb.loadUrl("file:///android_asset/splash.html");
        setContentView(root);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUserAgentString(s.getUserAgentString() + " DiaryMusic/1.0");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri == null ? "" : uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, uri);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Exception ignored) {}
                    return true;
                }
                return false;
            }
            @Override
            public void onReceivedError(WebView view, android.webkit.WebResourceRequest request,
                                        android.webkit.WebResourceError error) {
                AppLog.e("WebView", "加载失败 " + (request == null ? "" : request.getUrl())
                        + " : " + (error == null ? "" : error.getDescription()));
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new Bridge(), "AndroidMusic");
        webView.loadUrl("file:///android_asset/index.html");
        webView.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                Rect r = new Rect();
                webView.getWindowVisibleDisplayFrame(r);
                int h = r.bottom - r.top;
                if (h <= 0 || h == viewportHeight) return;
                viewportHeight = h;
                try {
                    // 只当触发信号：高度差由 JS 用 CSS 像素的 window.innerHeight 自己算
                    webView.evaluateJavascript("window.__onViewportResize && window.__onViewportResize();", null);
                } catch (Exception ignored) {}
            }
        });

        IntentFilter filter = new IntentFilter(PlaybackService.STATE_EVENT);
        registerReceiver(stateReceiver, filter);

        // 播放状态由服务自己持久化并恢复；JS 侧的目录/歌单数据另行恢复
        PlaybackService.cmd(this, "restore", "");
        checkForUpdate(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingCleanup) {
            pendingCleanup = false;
            cleanupUpdateCache();
        }
        if (pendingInstallAfterPermission && canInstallUnknownApps()) {
            pendingInstallAfterPermission = false;
            File f = updateApkFile();
            if (f.exists()) installApk(f);
        }
        if (PlaybackService.isRunning()) {
            PlaybackService.cmd(this, "state", "");
        }
    }

    /** 首屏已就绪且启动页本身已加载完，才淡出启动页；任一未到先等着。 */
    private void hideSplashIfReady() {
        if (splashView == null || !pageReady || !splashLoaded) return;
        final View v = splashView;
        splashView = null;
        v.animate().alpha(0f).setDuration(220).withEndAction(new Runnable() {
            @Override
            public void run() {
                try {
                    v.setVisibility(View.GONE);
                    if (splashWebView != null) { splashWebView.destroy(); splashWebView = null; }
                } catch (Exception ignored) {}
            }
        }).start();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(stateReceiver); } catch (Exception ignored) {}
        try { if (splashWebView != null) { splashWebView.destroy(); splashWebView = null; } } catch (Exception ignored) {}
        super.onDestroy();
    }

    // ==================== Directory scan ====================
    private static boolean isAudio(String name, String mime) {
        if (mime != null && mime.startsWith("audio/")) return true;
        String lower = name.toLowerCase(Locale.US);
        for (String ext : AUDIO_EXT) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    /**
     * 自然排序：把文件名里的连续数字当数值比较，避免 p142 排在 p22 前面。
     * 字母不分大小写；数字相同时（如 p01 与 p1）再比完整字符。
     */
    static int naturalCompare(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            char ca = a.charAt(i), cb = b.charAt(j);
            boolean da = Character.isDigit(ca), db = Character.isDigit(cb);
            if (da && db) {
                int si = i, sj = j;
                while (i < a.length() && Character.isDigit(a.charAt(i))) i++;
                while (j < b.length() && Character.isDigit(b.charAt(j))) j++;
                String na = stripLeadingZeros(a.substring(si, i));
                String nb = stripLeadingZeros(b.substring(sj, j));
                if (na.length() != nb.length()) return na.length() < nb.length() ? -1 : 1;
                int c = na.compareTo(nb);
                if (c != 0) return c;
            } else if (da != db) {
                return da ? -1 : 1;   // 数字排在字母前
            } else {
                char la = Character.toLowerCase(ca), lb = Character.toLowerCase(cb);
                if (la != lb) return la < lb ? -1 : 1;
                i++;
                j++;
            }
        }
        if (i < a.length()) return 1;
        if (j < b.length()) return -1;
        return a.compareTo(b);
    }

    private static String stripLeadingZeros(String s) {
        int k = 0;
        while (k < s.length() - 1 && s.charAt(k) == '0') k++;
        return s.substring(k);
    }

    private static String jsQuote(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"' || ch == '\\') sb.append('\\').append(ch);
            else if (ch == '\n') sb.append("\\n");
            else if (ch == '\r') sb.append("\\r");
            else sb.append(ch);
        }
        return sb.append('"').toString();
    }

    // ==================== Update check ====================
    private void checkForUpdate(final boolean silent) {
        if (isCheckingUpdate) return;
        isCheckingUpdate = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                JSONObject rel = null;
                Exception error = null;
                try {
                    rel = fetchLatestRelease();
                } catch (Exception e) {
                    error = e;
                }
                isCheckingUpdate = false;
                boolean isManual = !silent || pendingManualCheck;
                pendingManualCheck = false;
                if (error != null) {
                    AppLog.e("Update", "检查更新失败: " + describeCheckError(error), error);
                    if (isManual) {
                        final String msg = describeCheckError(error);
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                toast(msg);
                            }
                        });
                    }
                    return;
                }
                final String tag = optString(rel, "tag_name");
                final String body = optString(rel, "body");
                String version = normalizeVersion(tag);
                final boolean newer = isNewerVersion(version, currentVersionName());
                String apkUrl = null;
                long size = 0;
                String digest = "";
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a != null && APK_ASSET_NAME.equals(a.optString("name"))) {
                            apkUrl = a.optString("browser_download_url");
                            size = a.optLong("size");
                            digest = a.optString("digest", "");
                            break;
                        }
                    }
                }
                final String urlFinal = apkUrl;
                final long sizeFinal = size;
                final String digestFinal = digest;
                AppLog.i("Update", "检查完成: 远端 " + tag + " 本地 " + currentVersionName()
                        + " 有新版=" + newer + " 包=" + (urlFinal == null ? "无" : urlFinal));
                if (newer && urlFinal != null && !urlFinal.isEmpty()) {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            showUpdateDialog(tag, body, urlFinal, sizeFinal, digestFinal);
                        }
                    });
                } else if (isManual) {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            toast("已是最新版本（" + currentVersionName() + "）");
                        }
                    });
                }
            }
        }).start();
    }

    private static class HttpStatusException extends Exception {
        final int code;
        HttpStatusException(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    private static String describeCheckError(Exception e) {
        if (e instanceof HttpStatusException) {
            int code = ((HttpStatusException) e).code;
            if (code == 403) return "检查更新失败：GitHub 接口限流（403），请稍后再试";
            if (code == 404) return "检查更新失败：未找到发布信息（404）";
            return "检查更新失败：服务器返回 " + code;
        }
        if (e instanceof java.net.SocketTimeoutException) return "检查更新失败：请求超时，请检查网络";
        if (e instanceof UnknownHostException) return "检查更新失败：域名解析失败，请检查网络";
        if (e instanceof ConnectException) return "检查更新失败：连接失败，请检查网络";
        if (e instanceof javax.net.ssl.SSLException) return "检查更新失败：HTTPS 握手失败，请检查网络代理";
        if (e instanceof JSONException) return "检查更新失败：返回数据解析失败";
        String m = e.getMessage();
        return "检查更新失败：" + ((m == null || m.isEmpty()) ? e.getClass().getSimpleName() : m);
    }

    private void showUpdateDialog(String tag, String body, final String apkUrl, final long size, final String digest) {
        if (updateDialog != null && updateDialog.isShowing()) return;
        StringBuilder msg = new StringBuilder();
        msg.append("当前版本 ").append(currentVersionName())
                .append(" → 新版本 ").append(tag).append("\n\n");
        if (body != null && !body.trim().isEmpty()) msg.append(body.trim()).append("\n\n");
        if (size > 0) msg.append("安装包大小：").append(Math.round(size / 1024.0 / 10.0) / 100.0).append(" MB");
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("发现新版本")
                .setMessage(msg.toString())
                .setPositiveButton("下载并安装", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        downloadAndInstall(apkUrl, size, digest);
                    }
                })
                .setNegativeButton("以后再说", null)
                .create();
        updateDialog = d;
        d.show();
    }

    // GitHub Release 资产在部分网络下直连会卡住/被重置，失败后依次尝试备用镜像；每个通道都要校验大小与 sha256
    private static final String[] DOWNLOAD_MIRROR_PREFIX = new String[]{
            "https://gh-proxy.com/",
            "https://gh-proxy.org/",
            "https://ghproxy.imciel.com/",
            "https://ghproxy.net/"
    };

    private static String sha256Hex(File f) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        InputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally {
            in.close();
        }
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }

    private void downloadAndInstall(final String apkUrl, final long expectedSize, final String expectedDigest) {
        if (isDownloading) return;
        isDownloading = true;
        final AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle("正在下载更新")
                .setMessage("0%")
                .setCancelable(false)
                .create();
        progress.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String[] urls = new String[1 + DOWNLOAD_MIRROR_PREFIX.length];
                urls[0] = apkUrl;
                for (int i = 0; i < DOWNLOAD_MIRROR_PREFIX.length; i++) urls[i + 1] = DOWNLOAD_MIRROR_PREFIX[i] + apkUrl;
                File dir = updateDir();
                if (!dir.exists()) dir.mkdirs();
                File part = new File(dir, APK_ASSET_NAME + ".part");
                File out = updateApkFile();
                String lastErr = "";
                boolean ok = false;
                for (int attempt = 0; attempt < urls.length && !ok; attempt++) {
                    HttpURLConnection conn = null;
                    InputStream in = null;
                    FileOutputStream fos = null;
                    try {
                        final int channel = attempt;
                        AppLog.i("Update", "下载通道 " + attempt + ": " + urls[attempt]);
                        if (attempt > 0) {
                            uiHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    progress.setMessage("直连失败，尝试备用通道 " + channel + "…");
                                }
                            });
                        }
                        if (part.exists()) part.delete();
                        conn = (HttpURLConnection) new URL(urls[attempt]).openConnection();
                        conn.setConnectTimeout(attempt == 0 ? 10000 : 15000);
                        conn.setReadTimeout(30000);
                        conn.setInstanceFollowRedirects(true);
                        conn.setRequestProperty("User-Agent", "MusicApp");
                        conn.connect();
                        int code = conn.getResponseCode();
                        if (code != 200) throw new Exception("HTTP " + code);
                        long total = expectedSize > 0 ? expectedSize : conn.getContentLength();
                        in = conn.getInputStream();
                        fos = new FileOutputStream(part);
                        byte[] buf = new byte[8192];
                        long done = 0;
                        int n;
                        int lastPct = -1;
                        while ((n = in.read(buf)) > 0) {
                            fos.write(buf, 0, n);
                            done += n;
                            if (total > 0) {
                                final int pct = (int) (done * 100 / total);
                                if (pct != lastPct && pct % 5 == 0) {
                                    lastPct = pct;
                                    uiHandler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            progress.setMessage(pct + "%");
                                        }
                                    });
                                }
                            }
                        }
                        fos.flush();
                        fos.close(); fos = null;
                        in.close(); in = null;
                        conn.disconnect(); conn = null;
                        if (expectedSize > 0 && part.length() != expectedSize) {
                            throw new Exception("大小不符 " + part.length() + "/" + expectedSize);
                        }
                        if (expectedDigest != null && expectedDigest.startsWith("sha256:")) {
                            String want = expectedDigest.substring(7).toLowerCase(Locale.US);
                            String got = sha256Hex(part);
                            if (!want.equals(got)) throw new Exception("校验失败");
                        }
                        if (out.exists()) out.delete();
                        if (!part.renameTo(out)) throw new Exception("保存失败");
                        ok = true;
                        AppLog.i("Update", "下载成功 通道" + attempt + " 字节 " + out.length());
                    } catch (final Exception e) {
                        lastErr = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                        AppLog.e("Update", "下载失败 通道" + attempt + ": " + lastErr, e);
                        if (fos != null) try { fos.close(); } catch (Exception ignored) {}
                        if (in != null) try { in.close(); } catch (Exception ignored) {}
                        if (conn != null) conn.disconnect();
                        if (part.exists()) part.delete();
                    }
                }
                final boolean success = ok;
                final String errFinal = lastErr;
                if (!success) AppLog.e("Update", "全部下载通道失败，最后错误: " + errFinal);
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        progress.dismiss();
                        isDownloading = false;
                        if (success) startInstall();
                        else toast("下载失败：" + errFinal + "（直连与备用通道均不可用，请检查网络或代理）");
                    }
                });
            }
        }).start();
    }

    private void startInstall() {
        File f = updateApkFile();
        if (!f.exists()) { AppLog.e("Update", "安装包不存在: " + f); toast("安装包不存在"); return; }
        if (!canInstallUnknownApps()) {
            pendingInstallAfterPermission = true;
            AppLog.w("Update", "缺少安装未知应用权限");
            toast("请允许本应用安装未知应用");
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            try { startActivity(i); } catch (Exception ignored) {}
            return;
        }
        installApk(f);
    }

    private boolean canInstallUnknownApps() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return getPackageManager().canRequestPackageInstalls();
        }
        return true;
    }

    private void installApk(File apk) {
        try {
            Uri uri = Uri.parse("content://" + UpdateFileProvider.AUTHORITY + "/" + apk.getName());
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            pendingCleanup = true;
        } catch (Exception e) {
            AppLog.e("Update", "无法启动安装: " + e, e);
            toast("无法启动安装：" + e.getMessage());
        }
    }

    private File updateDir() { return new File(getCacheDir(), "update"); }
    private File updateApkFile() { return new File(updateDir(), APK_ASSET_NAME); }

    private void cleanupUpdateCache() {
        try {
            File[] files = updateDir().listFiles();
            if (files != null) for (File f : files) f.delete();
            updateDir().delete();
        } catch (Exception ignored) {}
    }

    private String currentVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.0";
        }
    }

    private static String normalizeVersion(String tag) {
        if (tag == null) return "";
        String v = tag.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        return v;
    }

    private static boolean isNewerVersion(String remote, String local) {
        try {
            String[] a = remote.split("\\.");
            String[] b = local.split("\\.");
            int len = Math.max(a.length, b.length);
            for (int i = 0; i < len; i++) {
                int x = i < a.length ? Integer.parseInt(a[i].replaceAll("[^0-9]", "")) : 0;
                int y = i < b.length ? Integer.parseInt(b[i].replaceAll("[^0-9]", "")) : 0;
                if (x != y) return x > y;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasNetworkHint() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) {
            return true;
        }
    }

    private static JSONObject httpGetJson(String url) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "MusicApp");
            conn.connect();
            int code = conn.getResponseCode();
            if (code != 200) throw new HttpStatusException(code);
            InputStream in = conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new JSONObject(bos.toString("UTF-8"));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String httpGetText(String url, String accept) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "MusicApp");
            conn.connect();
            int code = conn.getResponseCode();
            if (code != 200) throw new HttpStatusException(code);
            InputStream in = conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toString("UTF-8");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static JSONObject fetchLatestRelease() throws Exception {
        Exception apiError;
        try {
            return httpGetJson(REPO_API);
        } catch (Exception e) {
            apiError = e;
            AppLog.w("Update", "REST 接口失败: " + e);
        }
        try {
            String xml = httpGetText(REPO_ATOM, "application/atom+xml");
            JSONObject rel = parseLatestFromAtom(xml);
            if (rel != null) return rel;
            AppLog.w("Update", "Atom 解析无结果");
        } catch (Exception e2) {
            AppLog.w("Update", "Atom 回退失败: " + e2);
        }
        throw apiError;
    }

    private static JSONObject parseLatestFromAtom(String xml) {
        try {
            int entryStart = xml.indexOf("<entry>");
            int entryEnd = xml.indexOf("</entry>");
            if (entryStart < 0 || entryEnd < 0) return null;
            String entry = xml.substring(entryStart + 7, entryEnd);
            String tag = between(entry, "<title>", "</title>");
            if (tag == null) return null;
            tag = tag.trim();
            if (tag.isEmpty()) return null;
            String bodyHtml = between(entry, "<content", "</content>");
            if (bodyHtml != null) bodyHtml = bodyHtml.substring(bodyHtml.indexOf('>') + 1);
            String body = bodyHtml == null ? "" : htmlToText(unescapeXml(bodyHtml)).trim();
            JSONObject rel = new JSONObject();
            rel.put("tag_name", tag);
            rel.put("body", body);
            JSONObject asset = new JSONObject();
            asset.put("name", APK_ASSET_NAME);
            asset.put("browser_download_url", REPO_DOWNLOAD_BASE + tag + "/" + APK_ASSET_NAME);
            asset.put("size", 0);
            JSONArray assets = new JSONArray();
            assets.put(asset);
            rel.put("assets", assets);
            return rel;
        } catch (Exception e) {
            return null;
        }
    }

    private static String between(String s, String startToken, String endToken) {
        int a = s.indexOf(startToken);
        if (a < 0) return null;
        int b = s.indexOf(endToken, a + startToken.length());
        if (b < 0) return null;
        return s.substring(a + startToken.length(), b);
    }

    private static String unescapeXml(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&");
    }

    private static String htmlToText(String html) {
        String s = html.replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</p>", "\n")
                .replaceAll("(?i)</li>", "\n")
                .replaceAll("(?i)<li[^>]*>", "")
                .replaceAll("<[^>]+>", "");
        return s.replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n").trim();
    }

    private static String optString(JSONObject o, String key) {
        try { return o == null ? "" : o.optString(key, ""); } catch (Exception e) { return ""; }
    }

    private void toast(final String msg) {
        try {
            webView.evaluateJavascript("window.__toast && window.__toast(" + jsQuote(msg) + ");", null);
        } catch (Exception e) {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        }
    }

    // ==================== JS Bridge ====================
    private class Bridge {

        @JavascriptInterface
        public void pickDirectory() {
            runOnUiThread(new Runnable() {
                public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(i, REQ_PICK_DIR);
                }
            });
        }

        @JavascriptInterface
        public String getDirName() {
            return prefs.getString("dir_name", "");
        }

        /** 全部歌曲累计听歌毫秒数（个人主页显示用）。服务在跑取内存里的实时值，否则读已落盘的。 */
        @JavascriptInterface
        public String getListenMs() {
            long total = 0;
            try {
                if (PlaybackService.isRunning()) {
                    long live = PlaybackService.getTotalListenMs();
                    if (live >= 0) return String.valueOf(live);
                }
                String s = prefs.getString("play_stats", "");
                if (s != null && !s.isEmpty()) {
                    JSONObject stats = new JSONObject(s);
                    java.util.Iterator<String> it = stats.keys();
                    while (it.hasNext()) {
                        JSONObject v = stats.optJSONObject(it.next());
                        if (v != null) total += Math.max(0L, v.optLong("ms", 0L));
                    }
                }
            } catch (Exception e) {
                AppLog.e("Stats", "读取听歌时长失败: " + e, e);
            }
            return String.valueOf(total);
        }

        @JavascriptInterface
        public String scanDir() {
            try {
                JSONObject r = SongLibrary.get(MainActivity.this).scan();
                SongLibrary.get(MainActivity.this).startFingerprintFill();
                // 歌曲库更新后让播放队列里的旧 uri 跟着改名更新
                if (PlaybackService.isRunning()) PlaybackService.cmd(MainActivity.this, "remapUris", "");
                return r.toString();
            } catch (Exception e) {
                AppLog.e("Scan", "扫描失败: " + e, e);
                return "{}";
            }
        }

        /** 启动时的后台扫描：不阻塞 JS，扫完回调 window.__onDirScanned(json)。 */
        @JavascriptInterface
        public void scanDirAsync() {
            if (dirScanRunning) return;
            dirScanRunning = true;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String json = "{}";
                    try {
                        JSONObject r = SongLibrary.get(MainActivity.this).scan();
                        SongLibrary.get(MainActivity.this).startFingerprintFill();
                        if (PlaybackService.isRunning()) PlaybackService.cmd(MainActivity.this, "remapUris", "");
                        json = r.toString();
                    } catch (Exception e) {
                        AppLog.e("Scan", "异步扫描失败: " + e, e);
                    }
                    final String out = json;
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            dirScanRunning = false;
                            try {
                                webView.evaluateJavascript("window.__onDirScanned && window.__onDirScanned("
                                        + jsQuote(out) + ");", null);
                            } catch (Exception ignored) {}
                        }
                    });
                }
            }, "dir-scan").start();
        }

        @JavascriptInterface
        public String getSongSid(String uri) {
            return SongLibrary.get(MainActivity.this).sidForUri(uri);
        }

        @JavascriptInterface
        public void purgeMissingSongs() {
            SongLibrary.get(MainActivity.this).purgeMissing();
        }

        /** 读歌曲自带封面（后台线程）；有则回调 __onSongCover(key, dataUri)，没有回调 __onSongCover(key, "")。 */
        @JavascriptInterface
        public void getSongCoverAsync(final String uri) {
            if (uri == null || uri.isEmpty()) return;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    final String key = SongLibrary.get(MainActivity.this).coverKey(uri);
                    final String dataUri = loadEmbeddedCover(uri, key);
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                webView.evaluateJavascript("window.__onSongCover && window.__onSongCover("
                                        + jsQuote(uri) + "," + jsQuote(dataUri == null ? "" : dataUri)
                                        + ");", null);
                            } catch (Exception ignored) {}
                        }
                    });
                }
            }, "embedded-cover").start();
        }

        @JavascriptInterface
        public String getState() {
            return prefs.getString("ui_state", "{}");
        }

        @JavascriptInterface
        public void saveState(String json) {
            prefs.edit().putString("ui_state", json == null ? "{}" : json).apply();
            BackupStore.scheduleWrite(MainActivity.this);
        }

        @JavascriptInterface
        public void cmd(String command, String arg) {
            PlaybackService.cmd(MainActivity.this, command, arg == null ? "" : arg);
        }

        @JavascriptInterface
        public void playList(String json) {
            PlaybackService.cmd(MainActivity.this, "setList", json == null ? "{}" : json);
        }

        @JavascriptInterface
        public void insertNext(String json) {
            PlaybackService.cmd(MainActivity.this, "insertNext", json == null ? "{}" : json);
        }

        @JavascriptInterface
        public void checkUpdate() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    long now = System.currentTimeMillis();
                    if (isCheckingUpdate) {
                        pendingManualCheck = true;
                        return;
                    }
                    if (now - lastManualCheckAt < MANUAL_CHECK_COOLDOWN_MS) return;
                    lastManualCheckAt = now;
                    checkForUpdate(false);
                }
            });
        }

        @JavascriptInterface
        public String getVersion() {
            return currentVersionName();
        }

        /** 分享整个歌单的歌曲文件（多文件）；uris 是 JSON 数组字符串。 */
        @JavascriptInterface
        public void shareSongs(final String json) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        JSONObject o = new JSONObject(json == null ? "{}" : json);
                        JSONArray arr = o.optJSONArray("uris");
                        String name = o.optString("name", "歌单");
                        ArrayList<Uri> list = new ArrayList<>();
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                String u = arr.optString(i, "");
                                if (!u.isEmpty()) list.add(Uri.parse(u));
                            }
                        }
                        if (list.isEmpty()) { toast("没有可分享的歌曲"); return; }
                        Intent i;
                        if (list.size() == 1) {
                            i = new Intent(Intent.ACTION_SEND);
                            i.setType("audio/*");
                            i.putExtra(Intent.EXTRA_STREAM, list.get(0));
                        } else {
                            i = new Intent(Intent.ACTION_SEND_MULTIPLE);
                            i.setType("audio/*");
                            i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, list);
                        }
                        i.putExtra(Intent.EXTRA_SUBJECT, name);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        ClipData clip = ClipData.newRawUri(name, list.get(0));
                        for (int k = 1; k < list.size(); k++) clip.addItem(new ClipData.Item(list.get(k)));
                        i.setClipData(clip);
                        startActivity(Intent.createChooser(i, "分享歌单"));
                    } catch (Exception e) {
                        toast("无法分享");
                    }
                }
            });
        }

        @JavascriptInterface
        public void shareSong(final String uri, final String title) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Uri u = Uri.parse(uri);
                        Intent i = new Intent(Intent.ACTION_SEND);
                        i.setType("audio/*");
                        i.putExtra(Intent.EXTRA_STREAM, u);
                        i.putExtra(Intent.EXTRA_SUBJECT, title == null ? "" : title);
                        i.putExtra(Intent.EXTRA_TEXT, title == null ? "" : title);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        i.setClipData(ClipData.newRawUri(title == null ? "music" : title, u));
                        startActivity(Intent.createChooser(i, "分享歌曲"));
                    } catch (Exception e) {
                        toast("无法分享");
                    }
                }
            });
        }

        @JavascriptInterface
        public void getArtistAsync(final String uri) {
            if (uri == null || uri.isEmpty()) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        webView.evaluateJavascript("window.__onArtist(" + jsQuote(uri) + "," + jsQuote("未知歌手") + ");", null);
                    }
                });
                return;
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String a = readArtist(uri);
                    final String artist = a;
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                webView.evaluateJavascript("window.__onArtist(" + jsQuote(uri) + "," + jsQuote(artist) + ");", null);
                            } catch (Exception ignored) {}
                        }
                    });
                }
            }).start();
        }

        @JavascriptInterface
        public String getArtist(String uri) {
            return readArtist(uri);
        }

        @JavascriptInterface
        public String getLogs() {
            return AppLog.readTail(2000);
        }

        @JavascriptInterface
        public void logJsError(String msg) {
            AppLog.e("JS", msg == null ? "(empty)" : msg);
        }

        @JavascriptInterface
        public void logInfo(String tag, String msg) {
            AppLog.i(tag == null ? "JS" : tag, msg == null ? "" : msg);
        }

        @JavascriptInterface
        public void clearLogs() {
            AppLog.clear();
        }

        @JavascriptInterface
        public void copyText(final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("日志", text == null ? "" : text));
                        toast("已复制");
                    } catch (Exception e) {
                        toast("复制失败");
                    }
                }
            });
        }

        @JavascriptInterface
        public void shareLogs() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        final String text = AppLog.readTail(2000);
                        File dir = updateDir();
                        if (!dir.exists()) dir.mkdirs();
                        File f = new File(dir, "music-log.txt");
                        FileOutputStream out = new FileOutputStream(f);
                        out.write(text.getBytes("UTF-8"));
                        out.close();
                        Uri u = Uri.parse("content://" + UpdateFileProvider.AUTHORITY + "/" + f.getName());
                        Intent i = new Intent(Intent.ACTION_SEND);
                        i.setType("text/plain");
                        i.putExtra(Intent.EXTRA_STREAM, u);
                        i.putExtra(Intent.EXTRA_SUBJECT, "音乐日志");
                        i.putExtra(Intent.EXTRA_TEXT, text);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        i.setClipData(ClipData.newRawUri("music-log.txt", u));
                        startActivity(Intent.createChooser(i, "分享日志"));
                    } catch (Exception e) {
                        AppLog.e("Log", "分享日志失败: " + e, e);
                        toast("分享日志失败");
                    }
                }
            });
        }

        @JavascriptInterface
        public String getArtistCovers() {
            return loadArtistCoversJson(true);
        }

        @JavascriptInterface
        public void pickArtistCover(final String artist, final int slot) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    pendingCoverArtist = artist == null ? "" : artist;
                    pendingCoverSlot = slot;
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.setType("image/*");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try { startActivityForResult(i, REQ_PICK_COVER); }
                    catch (Exception e) { AppLog.e("Cover", "选择图片失败: " + e, e); toast("无法选择图片"); }
                }
            });
        }

        @JavascriptInterface
        public void onPageReady() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    pageReady = true;
                    hideSplashIfReady();
                }
            });
        }

        @JavascriptInterface
        public String removeArtistCoverRel(final String artist, int slot) {
            if (artist == null || artist.isEmpty() || slot < 1 || slot > 2) return "";
            try {
                JSONObject relMap = readJsonMap(BackupStore.PREF_ARTIST_COVER_REL);
                JSONObject rv = relMap.optJSONObject(artist);
                if (rv != null) {
                    rv.remove("c" + slot);
                    prefs.edit().putString(BackupStore.PREF_ARTIST_COVER_REL, relMap.toString()).apply();
                }
                JSONObject legacy = readCoverMap();
                JSONObject lv = legacy.optJSONObject(artist);
                if (lv != null) {
                    String oldFn = lv.optString("c" + slot, "");
                    if (!oldFn.isEmpty()) { deleteCoverFile(oldFn); lv.remove("c" + slot); }
                    writeCoverMap(legacy);
                }
                JSONObject foc = readJsonMap("artist_cover_focus");
                JSONObject fv = foc.optJSONObject(artist);
                if (fv != null) {
                    fv.remove("c" + slot);
                    prefs.edit().putString("artist_cover_focus", foc.toString()).apply();
                }
                BackupStore.scheduleWrite(MainActivity.this);
                return "1";
            } catch (Exception e) {
                AppLog.e("Cover", "删除歌手封面失败: " + e, e);
                return "";
            }
        }

        @JavascriptInterface
        public String addArtistCoverName(final String artist) {
            try {
                String name = artist == null ? "" : artist.trim();
                if (name.isEmpty()) return loadArtistCoversJson(true);
                JSONObject map = readCoverMap();
                if (!map.has(name)) {
                    map.put(name, new JSONObject());
                    writeCoverMap(map);
                }
            } catch (Exception ignored) {}
            return loadArtistCoversJson(true);
        }

        @JavascriptInterface
        public String getPlaylistCoverRels() {
            return readJsonMap(BackupStore.PREF_PL_COVER_REL).toString();
        }

        @JavascriptInterface
        public String getArtistCoverRels() {
            return readJsonMap(BackupStore.PREF_ARTIST_COVER_REL).toString();
        }

        @JavascriptInterface
        public String getPlaylistCoverFocus() {
            return playlistCoverFocusJson();
        }

        @JavascriptInterface
        public String getArtistCoverFocus() {
            return artistCoverFocusJson();
        }

        @JavascriptInterface
        public String getPlaylistCovers() {
            try {
                JSONObject out = new JSONObject();
                // 新方式：封面记的是相对音频文件夹的路径，按路径读原图
                JSONObject relMap = readJsonMap(BackupStore.PREF_PL_COVER_REL);
                java.util.Iterator<String> rit = relMap.keys();
                while (rit.hasNext()) {
                    String id = rit.next();
                    String rel = relMap.optString(id, "");
                    if (rel.isEmpty()) continue;
                    String data = dataUriOfRel(rel, null);
                    if (!data.isEmpty()) out.put(id, data);
                }
                // 旧方式：升级前设在应用私有目录里的副本，原样保留
                JSONObject map = readPlaylistCoverMap();
                java.util.Iterator<String> it = map.keys();
                while (it.hasNext()) {
                    String id = it.next();
                    if (out.has(id)) continue;
                    String fn = map.optString(id, "");
                    if (fn.isEmpty() || fn.contains("/") || fn.contains("..")) continue;
                    File f = new File(coverDir(), fn);
                    if (!f.exists() || f.length() == 0) continue;
                    out.put(id, dataUriOf(f, "image/jpeg"));
                }
                return out.toString();
            } catch (Exception e) {
                AppLog.e("Cover", "读取歌单封面失败: " + e, e);
                return "{}";
            }
        }

        @JavascriptInterface
        public void pickPlaylistCover(final String id) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    pendingPlaylistCoverId = id == null ? "" : id;
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.setType("image/*");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try { startActivityForResult(i, REQ_PICK_PLCOVER); }
                    catch (Exception e) { AppLog.e("Cover", "选择歌单封面失败: " + e, e); toast("无法选择图片"); }
                }
            });
        }

        @JavascriptInterface
        public String readBackup() {
            return BackupStore.readBackup(MainActivity.this);
        }

        @JavascriptInterface
        public String restoreBackup(String json) {
            return BackupStore.restore(MainActivity.this, json);
        }

        @JavascriptInterface
        public String listImages() {
            return BackupStore.listImages(MainActivity.this).toString();
        }

        /** 封面编辑用预览：图片缩小到最长边 1200 后返回 JPEG data URI，找不到返回 ""。 */
        @JavascriptInterface
        public String imagePreview(String rel) {
            return coverPreviewDataUri(rel);
        }

        @JavascriptInterface
        public String setPlaylistCoverRel(String id, String rel) {
            return savePlaylistCoverRel(id, rel);
        }

        @JavascriptInterface
        public String setArtistCoverRel(String artist, int slot, String rel) {
            return saveArtistCoverRel(artist, slot, rel);
        }

        /** 封面焦点位置：0-100（中点为 50），空串或 "50,50" 表示居中。 */
        @JavascriptInterface
        public String setArtistCoverFocus(String artist, int slot, String fx, String fy) {
            return saveArtistCoverFocus(artist, slot, fx, fy);
        }

        @JavascriptInterface
        public String setPlaylistCoverFocus(String id, String fx, String fy) {
            return savePlaylistCoverFocus(id, fx, fy);
        }

        @JavascriptInterface
        public String getProfileImages() {
            JSONObject o = new JSONObject();
            try {
                String bg = prefs.getString("profile_bg_rel", "");
                if (!bg.isEmpty()) {
                    String d = coverPreviewDataUri(bg);
                    if (!d.isEmpty()) o.put("bg", d);
                }
                String av = prefs.getString("profile_avatar_rel", "");
                if (!av.isEmpty()) {
                    String d = coverPreviewDataUri(av);
                    if (!d.isEmpty()) o.put("avatar", d);
                }
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface
        public String setProfileBgRel(String rel) {
            if (rel == null || rel.isEmpty()) return "";
            prefs.edit().putString("profile_bg_rel", rel).apply();
            BackupStore.scheduleWrite(MainActivity.this);
            return "1";
        }

        @JavascriptInterface
        public String setProfileAvatarRel(String rel) {
            if (rel == null || rel.isEmpty()) return "";
            prefs.edit().putString("profile_avatar_rel", rel).apply();
            BackupStore.scheduleWrite(MainActivity.this);
            return "1";
        }

        @JavascriptInterface
        public String setProfileAvatarFocus(String fx, String fy) {
            String x = clampPct(fx), y = clampPct(fy);
            if (x.isEmpty() || y.isEmpty()) return "";
            prefs.edit().putString("profile_avatar_focus", x + "," + y).apply();
            BackupStore.scheduleWrite(MainActivity.this);
            return "1";
        }

        /** 乐龄：首次播放至今；没有记录时用初始版本日期 2026-12-24 兜底。 */
        @JavascriptInterface
        public String getAgeText() {
            try {
                long first = prefs.getLong("first_play_at", 0L);
                if (first <= 0) {
                    java.util.Calendar c = java.util.Calendar.getInstance();
                    c.set(2026, java.util.Calendar.DECEMBER, 24, 0, 0, 0);
                    c.set(java.util.Calendar.MILLISECOND, 0);
                    first = c.getTimeInMillis();
                }
                java.util.Calendar a = java.util.Calendar.getInstance();
                a.setTimeInMillis(first);
                java.util.Calendar b = java.util.Calendar.getInstance();
                int months = (b.get(java.util.Calendar.YEAR) - a.get(java.util.Calendar.YEAR)) * 12
                        + (b.get(java.util.Calendar.MONTH) - a.get(java.util.Calendar.MONTH));
                if (b.get(java.util.Calendar.DAY_OF_MONTH) < a.get(java.util.Calendar.DAY_OF_MONTH)) months--;
                if (months < 1) return "1个月";
                int y = months / 12, m = months % 12;
                if (y > 0 && m > 0) return y + "年" + m + "个月";
                if (y > 0) return y + "年";
                return m + "个月";
            } catch (Exception e) {
                return "1个月";
            }
        }

        @JavascriptInterface
        public String getTimer() {
            return PlaybackService.timerJson();
        }

        @JavascriptInterface
        public boolean getAllowShare() {
            return prefs.getBoolean("allow_audio_share", false);
        }

        @JavascriptInterface
        public void setAllowShare(final boolean on) {
            prefs.edit().putBoolean("allow_audio_share", on).apply();
            if (PlaybackService.isRunning()) {
                PlaybackService.cmd(MainActivity.this, "setAllowShare", on ? "1" : "0");
            }
            BackupStore.scheduleWrite(MainActivity.this);
        }

        @JavascriptInterface
        public void holdBackup(boolean hold) {
            BackupStore.hold(MainActivity.this, hold);
        }

        @JavascriptInterface
        public void shareText(final String text, final String subject) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_SEND);
                        i.setType("text/plain");
                        i.putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
                        i.putExtra(Intent.EXTRA_SUBJECT, subject == null ? "" : subject);
                        startActivity(Intent.createChooser(i, "分享歌单"));
                    } catch (Exception e) { toast("无法分享"); }
                }
            });
        }
    }

    // ==================== 歌手封面 ====================

    private File coverDir() { return new File(getFilesDir(), "covers"); }

    private JSONObject readJsonMap(String key) {
        try {
            String s = prefs.getString(key, "{}");
            return new JSONObject(s == null ? "{}" : s);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** 相对音频文件夹的路径 → data URI；找不到返回 ""。 */
    private String dataUriOfRel(String rel, String fallbackMime) {
        InputStream in = null;
        try {
            Uri u = SongLibrary.get(this).documentUriForRel(rel);
            if (u == null) return "";
            in = getContentResolver().openInputStream(u);
            if (in == null) return "";
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            if (bos.size() == 0) return "";
            String mime = fallbackMime;
            String lower = rel.toLowerCase(Locale.US);
            if (lower.endsWith(".png")) mime = "image/png";
            else if (lower.endsWith(".webp")) mime = "image/webp";
            else if (lower.endsWith(".gif")) mime = "image/gif";
            else if (lower.endsWith(".bmp")) mime = "image/bmp";
            else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) mime = "image/jpeg";
            if (mime == null) mime = "image/jpeg";
            return "data:" + mime + ";base64," + android.util.Base64.encodeToString(
                    bos.toByteArray(), android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
        }
    }

    /** 相对路径图片 → 缩小后 JPEG data URI（给封面拖动编辑层预览用）。 */
    private String coverPreviewDataUri(String rel) {
        InputStream in = null;
        try {
            Uri u = SongLibrary.get(this).documentUriForRel(rel);
            if (u == null) return "";
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            in = getContentResolver().openInputStream(u);
            BitmapFactory.decodeStream(in, null, bounds);
            try { if (in != null) in.close(); } catch (Exception ignored) {}
            in = null;
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return "";
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= 1200 && bounds.outHeight / (sample * 2) >= 1200) sample *= 2;
            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = sample;
            in = getContentResolver().openInputStream(u);
            Bitmap bmp = BitmapFactory.decodeStream(in, null, dec);
            try { if (in != null) in.close(); } catch (Exception ignored) {}
            in = null;
            if (bmp == null) return "";
            int w = bmp.getWidth(), h = bmp.getHeight();
            int max = Math.max(w, h);
            Bitmap out = bmp;
            if (max > 1200) {
                float k = 1200f / max;
                out = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)), true);
                if (out != bmp) bmp.recycle();
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, 86, bos);
            if (out != bmp) out.recycle(); else bmp.recycle();
            byte[] bytes = bos.toByteArray();
            if (bytes.length == 0) return "";
            return "data:image/jpeg;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            AppLog.w("Cover", "读封面预览失败 " + rel + ": " + e);
            return "";
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
        }
    }

    /** 歌单封面改用音频文件夹里的图片：只记相对路径。 */
    private String savePlaylistCoverRel(String id, String rel) {
        if (id == null || id.isEmpty() || rel == null || rel.isEmpty()) return "";
        try {
            if (SongLibrary.get(this).documentUriForRel(rel) == null) return "";
            JSONObject relMap = readJsonMap(BackupStore.PREF_PL_COVER_REL);
            relMap.put(id, rel);
            prefs.edit().putString(BackupStore.PREF_PL_COVER_REL, relMap.toString()).apply();
            JSONObject legacy = readPlaylistCoverMap();
            if (legacy.has(id)) {
                deleteCoverFile(legacy.optString(id, ""));
                legacy.remove(id);
                writePlaylistCoverMap(legacy);
            }
            BackupStore.scheduleWrite(this);
            AppLog.i("Cover", "已记录歌单封面路径 " + id + " -> " + rel);
            return "1";
        } catch (Exception e) {
            AppLog.e("Cover", "保存歌单封面路径失败: " + e, e);
            return "";
        }
    }

    /** 歌手封面改用音频文件夹里的图片：只记相对路径。 */
    private String saveArtistCoverRel(String artist, int slot, String rel) {
        if (artist == null || artist.isEmpty() || rel == null || rel.isEmpty() || slot < 1 || slot > 2) return "";
        try {
            if (SongLibrary.get(this).documentUriForRel(rel) == null) return "";
            JSONObject relMap = readJsonMap(BackupStore.PREF_ARTIST_COVER_REL);
            JSONObject v = relMap.optJSONObject(artist);
            if (v == null) { v = new JSONObject(); relMap.put(artist, v); }
            v.put("c" + slot, rel);
            prefs.edit().putString(BackupStore.PREF_ARTIST_COVER_REL, relMap.toString()).apply();
            JSONObject legacy = readCoverMap();
            JSONObject lv = legacy.optJSONObject(artist);
            if (lv != null) {
                String oldFn = lv.optString("c" + slot, "");
                if (!oldFn.isEmpty()) { deleteCoverFile(oldFn); lv.remove("c" + slot); }
                writeCoverMap(legacy);
            }
            BackupStore.scheduleWrite(this);
            AppLog.i("Cover", "已记录歌手封面路径 " + artist + " #" + slot + " -> " + rel);
            return "1";
        } catch (Exception e) {
            AppLog.e("Cover", "保存歌手封面路径失败: " + e, e);
            return "";
        }
    }

    /** 百分比数值规整到 0-100；非法返回 ""。 */
    private String clampPct(String v) {
        try {
            double d = Double.parseDouble(v == null ? "" : v.trim());
            if (Double.isNaN(d)) return "";
            if (d < 0) d = 0;
            if (d > 100) d = 100;
            return String.format(Locale.US, "%.1f", d);
        } catch (Exception e) {
            return "";
        }
    }

    /** 歌手封面焦点：存在 artist_cover_focus 的 {artist:{c1:"x,y",c2:"x,y"}} 里。 */
    private String saveArtistCoverFocus(String artist, int slot, String fx, String fy) {
        if (artist == null || artist.isEmpty() || slot < 1 || slot > 2) return "";
        String x = clampPct(fx), y = clampPct(fy);
        if (x.isEmpty() || y.isEmpty()) return "";
        try {
            JSONObject map = readJsonMap("artist_cover_focus");
            JSONObject v = map.optJSONObject(artist);
            if (v == null) { v = new JSONObject(); map.put(artist, v); }
            v.put("c" + slot, x + "," + y);
            prefs.edit().putString("artist_cover_focus", map.toString()).apply();
            BackupStore.scheduleWrite(this);
            return "1";
        } catch (Exception e) {
            AppLog.e("Cover", "保存歌手封面焦点失败: " + e, e);
            return "";
        }
    }

    /** 歌单封面焦点（含 all）：{id:"x,y"}。 */
    private String savePlaylistCoverFocus(String id, String fx, String fy) {
        if (id == null || id.isEmpty()) return "";
        String x = clampPct(fx), y = clampPct(fy);
        if (x.isEmpty() || y.isEmpty()) return "";
        try {
            JSONObject map = readJsonMap("playlist_cover_focus");
            map.put(id, x + "," + y);
            prefs.edit().putString("playlist_cover_focus", map.toString()).apply();
            BackupStore.scheduleWrite(this);
            return "1";
        } catch (Exception e) {
            AppLog.e("Cover", "保存歌单封面焦点失败: " + e, e);
            return "";
        }
    }

    /** 歌单封面焦点表（含 all）：{id:"x,y"} */
    private String playlistCoverFocusJson() {
        return readJsonMap("playlist_cover_focus").toString();
    }

    /** 歌手封面焦点表：{artist:{c1:"x,y",c2:"x,y"}} */
    private String artistCoverFocusJson() {
        return readJsonMap("artist_cover_focus").toString();
    }

    private JSONObject readCoverMap() {
        try {
            String s = prefs.getString("artist_covers", "{}");
            JSONObject o = new JSONObject(s == null ? "{}" : s);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void writeCoverMap(JSONObject map) {
        prefs.edit().putString("artist_covers", map.toString()).apply();
        BackupStore.scheduleWrite(this);
    }

    private void deleteCoverFile(String name) {
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("..")) return;
        try { new File(coverDir(), name).delete(); } catch (Exception ignored) {}
    }

    // ==================== 歌曲自带封面 ====================

    private static final int EMBED_CACHE_MAX = 600;

    private File embedCoverDir() { return new File(getFilesDir(), "embed_covers"); }

    /** 后台给 WebView 读一首歌的内嵌封面；有返回 data URI（圆形 webp），没有返回 ""。 */
    private String loadEmbeddedCover(String uri, String key) {
        try {
            File dir = embedCoverDir();
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "e_" + key + ".webp");
            if (f.exists() && f.length() > 0) return dataUriOf(f);
            // 之前确认过没有内嵌图，直接跳过
            File none = new File(dir, "n_" + key);
            if (none.exists()) return "";
            MediaMetadataRetriever r = null;
            Bitmap bm = null;
            try {
                r = new MediaMetadataRetriever();
                r.setDataSource(MainActivity.this, Uri.parse(uri));
                byte[] pic = r.getEmbeddedPicture();
                if (pic == null || pic.length == 0) {
                    try { none.createNewFile(); } catch (Exception ignored) {}
                    return "";
                }
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
                int sample = 1;
                if (o.outWidth > 0) {
                    while (o.outWidth / (sample * 2) >= 500 && o.outHeight / (sample * 2) >= 500) sample *= 2;
                }
                BitmapFactory.Options d = new BitmapFactory.Options();
                d.inSampleSize = sample;
                bm = BitmapFactory.decodeByteArray(pic, 0, pic.length, d);
                if (bm == null) return "";
            } catch (Exception e) {
                AppLog.w("Cover", "读内嵌封面失败 " + uri + ": " + e);
                return "";
            } finally {
                if (r != null) { try { r.release(); } catch (Exception ignored) {} }
            }
            Bitmap sq = scaleCover(bm);
            if (sq != bm) bm.recycle();
            Bitmap circ = circleCover(sq);
            if (circ != sq) sq.recycle();
            File tmp = new File(dir, "t_" + key + ".webp");
            FileOutputStream out = null;
            try {
                out = new FileOutputStream(tmp);
                Bitmap.CompressFormat fmt = Build.VERSION.SDK_INT >= 30
                        ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
                circ.compress(fmt, 90, out);
                out.close(); out = null;
                if (f.exists()) f.delete();
                if (!tmp.renameTo(f)) { tmp.delete(); }
            } catch (Exception e) {
                AppLog.w("Cover", "写内嵌封面缓存失败: " + e);
                try { if (out != null) out.close(); } catch (Exception ignored) {}
                tmp.delete();
            } finally {
                try { circ.recycle(); } catch (Exception ignored) {}
            }
            if (!f.exists() || f.length() == 0) return "";
            trimEmbedCache(dir);
            return dataUriOf(f);
        } catch (Exception e) {
            AppLog.w("Cover", "内嵌封面处理失败 " + uri + ": " + e);
            return "";
        }
    }

    private String dataUriOf(File f) { return dataUriOf(f, "image/webp"); }

    private String dataUriOf(File f, String mime) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return "data:" + (mime == null ? "image/webp" : mime) + ";base64," + android.util.Base64.encodeToString(
                    bos.toByteArray(), android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
        }
    }

    private Bitmap circleCover(Bitmap src) {
        int size = Math.min(src.getWidth(), src.getHeight());
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(out);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        android.graphics.Path path = new android.graphics.Path();
        path.addCircle(size / 2f, size / 2f, size / 2f, android.graphics.Path.Direction.CW);
        c.clipPath(path);
        c.drawBitmap(src, (size - src.getWidth()) / 2f, (size - src.getHeight()) / 2f, p);
        return out;
    }

    /** 简单清理：文件数超过上限时删最久未用的缓存文件。 */
    private void trimEmbedCache(File dir) {
        try {
            File[] fs = dir.listFiles();
            if (fs == null || fs.length <= EMBED_CACHE_MAX) return;
            java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return Long.compare(a.lastModified(), b.lastModified());
                }
            });
            int remove = fs.length - EMBED_CACHE_MAX;
            for (int i = 0; i < remove; i++) fs[i].delete();
        } catch (Exception ignored) {}
    }

    /** includeData=true 时把图片转成 data URI 供 WebView 显示。 */
    private String loadArtistCoversJson(boolean includeData) {
        try {
            JSONObject relMap = readJsonMap(BackupStore.PREF_ARTIST_COVER_REL);
            JSONObject map = readCoverMap();
            java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
            java.util.Iterator<String> rit = relMap.keys();
            while (rit.hasNext()) names.add(rit.next());
            java.util.Iterator<String> it = map.keys();
            while (it.hasNext()) names.add(it.next());
            JSONObject result = new JSONObject();
            for (String artist : names) {
                JSONObject out = new JSONObject();
                JSONObject rv = relMap.optJSONObject(artist);
                JSONObject v = map.optJSONObject(artist);
                for (int slot = 1; slot <= 2; slot++) {
                    String key = "c" + slot;
                    String src = "";
                    if (rv != null) {
                        String rel = rv.optString(key, "");
                        if (!rel.isEmpty()) src = dataUriOfRel(rel, null);
                    }
                    if (src.isEmpty() && v != null) {
                        String fn = v.optString(key, "");
                        if (!fn.isEmpty()) {
                            File f = new File(coverDir(), fn);
                            if (f.exists() && f.length() > 0) src = dataUriOf(f, "image/jpeg");
                        }
                    }
                    out.put(key, src);
                }
                if (rv != null || v != null) result.put(artist, out);
            }
            return result.toString();
        } catch (Exception e) {
            AppLog.e("Cover", "读取歌手封面失败: " + e, e);
            return "{}";
        }
    }

    private Bitmap scaleCover(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        int side = Math.min(w, h);
        int left = (w - side) / 2, top = (h - side) / 2;
        Bitmap sq = Bitmap.createBitmap(src, left, top, side, side);
        Bitmap out = Bitmap.createScaledBitmap(sq, 500, 500, true);
        if (out != sq) sq.recycle();
        return out;
    }

    private void saveArtistCover(Uri uri) {
        final String artist = pendingCoverArtist;
        final int slot = pendingCoverSlot;
        pendingCoverArtist = null;
        if (artist == null) return;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            File dir = coverDir();
            if (!dir.exists()) dir.mkdirs();
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            in = getContentResolver().openInputStream(uri);
            BitmapFactory.decodeStream(in, null, opts);
            if (in != null) { in.close(); in = null; }
            int sample = 1;
            if (opts.outWidth > 0) {
                while (opts.outWidth / (sample * 2) >= 500 && opts.outHeight / (sample * 2) >= 500) sample *= 2;
            }
            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = sample;
            in = getContentResolver().openInputStream(uri);
            Bitmap bmp = BitmapFactory.decodeStream(in, null, dec);
            if (in != null) { in.close(); in = null; }
            if (bmp == null) { toast("无法读取图片"); return; }
            Bitmap small = scaleCover(bmp);
            if (small != bmp) bmp.recycle();
            String fn = "c_" + System.currentTimeMillis() + "_" + slot + ".jpg";
            File f = new File(dir, fn);
            out = new FileOutputStream(f);
            small.compress(Bitmap.CompressFormat.JPEG, 88, out);
            out.close(); out = null;
            small.recycle();
            JSONObject map = readCoverMap();
            JSONObject v = map.optJSONObject(artist);
            if (v == null) { v = new JSONObject(); map.put(artist, v); }
            deleteCoverFile(v.optString("c" + slot, ""));
            v.put("c" + slot, fn);
            writeCoverMap(map);
            AppLog.i("Cover", "已保存歌手封面 " + artist + " #" + slot);
            webView.evaluateJavascript("window.__onArtistCoversChanged && window.__onArtistCoversChanged();", null);
        } catch (Exception e) {
            AppLog.e("Cover", "保存歌手封面失败: " + e, e);
            toast("保存封面失败");
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
            try { if (out != null) out.close(); } catch (Exception ignored) {}
        }
    }

    private JSONObject readPlaylistCoverMap() {
        try {
            String s = prefs.getString("playlist_covers", "{}");
            return new JSONObject(s == null ? "{}" : s);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void writePlaylistCoverMap(JSONObject map) {
        prefs.edit().putString("playlist_covers", map.toString()).apply();
        BackupStore.scheduleWrite(this);
    }

    private void savePlaylistCover(Uri uri) {
        final String id = pendingPlaylistCoverId;
        pendingPlaylistCoverId = null;
        if (id == null || id.isEmpty()) return;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            File dir = coverDir();
            if (!dir.exists()) dir.mkdirs();
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            in = getContentResolver().openInputStream(uri);
            BitmapFactory.decodeStream(in, null, opts);
            if (in != null) { in.close(); in = null; }
            int sample = 1;
            if (opts.outWidth > 0) {
                while (opts.outWidth / (sample * 2) >= 500 && opts.outHeight / (sample * 2) >= 500) sample *= 2;
            }
            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = sample;
            in = getContentResolver().openInputStream(uri);
            Bitmap bmp = BitmapFactory.decodeStream(in, null, dec);
            if (in != null) { in.close(); in = null; }
            if (bmp == null) { toast("无法读取图片"); return; }
            Bitmap small = scaleCover(bmp);
            if (small != bmp) bmp.recycle();
            String fn = "p_" + System.currentTimeMillis() + ".jpg";
            File f = new File(dir, fn);
            out = new FileOutputStream(f);
            small.compress(Bitmap.CompressFormat.JPEG, 88, out);
            out.close(); out = null;
            small.recycle();
            JSONObject map = readPlaylistCoverMap();
            deleteCoverFile(map.optString(id, ""));
            map.put(id, fn);
            writePlaylistCoverMap(map);
            AppLog.i("Cover", "已保存歌单封面 " + id);
            webView.evaluateJavascript("window.__onPlaylistCoversChanged && window.__onPlaylistCoversChanged();", null);
        } catch (Exception e) {
            AppLog.e("Cover", "保存歌单封面失败: " + e, e);
            toast("保存封面失败");
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
            try { if (out != null) out.close(); } catch (Exception ignored) {}
        }
    }

    private String readArtist(String uri) {
        if (uri == null || uri.isEmpty()) return "未知歌手";
        MediaMetadataRetriever r = null;
        try {
            r = new MediaMetadataRetriever();
            r.setDataSource(MainActivity.this, Uri.parse(uri));
            String a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
            if (a == null || a.trim().isEmpty()) {
                a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST);
            }
            if (a != null) {
                a = a.trim();
                if (!a.isEmpty()) return a;
            }
        } catch (Exception e) {
            AppLog.w("Artist", "读歌手标签失败 " + uri + ": " + e);
        } finally {
            if (r != null) {
                try { r.release(); } catch (Exception ignored) {}
            }
        }
        return "未知歌手";
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_COVER && resultCode == RESULT_OK && data != null && data.getData() != null) {
            saveArtistCover(data.getData());
            return;
        }
        if (requestCode == REQ_PICK_PLCOVER && resultCode == RESULT_OK && data != null && data.getData() != null) {
            savePlaylistCover(data.getData());
            return;
        }
        if (requestCode == REQ_PICK_DIR && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            final int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            try {
                getContentResolver().takePersistableUriPermission(uri, flags);
            } catch (Exception ignored) {}
            String name = "已选文件夹";
            try {
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(uri,
                        DocumentsContract.getTreeDocumentId(uri));
                Cursor c = getContentResolver().query(doc,
                        new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) name = c.getString(0);
                if (c != null) c.close();
            } catch (Exception ignored) {}
            prefs.edit().putString("dir_uri", uri.toString())
                    .putString("dir_name", name).apply();
            webView.evaluateJavascript("window.__onDirChosen(" + jsQuote(name) + ");", null);
        }
    }

    @Override
    public void onBackPressed() {
        webView.evaluateJavascript(
                "(function(){var m=document.getElementById('modalAbout');" +
                "if(m&&m.className.indexOf('show')>=0){closeAbout();return '1';}" +
                "if(window.__handleBack&&window.__handleBack()){return '1';}" +
                "return '0';})()",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if ("\"1\"".equals(value)) return;
                        if (webView.canGoBack()) webView.goBack();
                        else MainActivity.super.onBackPressed();
                    }
                });
    }
}
