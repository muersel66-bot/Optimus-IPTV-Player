package tr.optimus.iptv;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.app.UiModeManager;
import android.content.res.Configuration;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.os.Environment;
import android.os.StatFs;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * OPTİMUS İptv Player PRO: oynatıcı sayfasını (assets/index.html) bir WebView içinde çalıştırır.
 * Sayfa, ağ isteklerini "Native" köprüsü üzerinden yapabilir; böylece CORS ve Cookie başlığı sınırı olmaz.
 */
public class MainActivity extends Activity {

    private static final int REQ_FILE = 11;
    private static final int REQ_CAM = 12;
    private static final int CHUNK = 400000;
    private static final int MAX_BODY = 80 * 1024 * 1024;
    private static final String BG = "#0D1014";

    static MainActivity self;

    private WebView web;
    private FrameLayout root;
    private View customView;
    private WebChromeClient.CustomViewCallback customCb;
    private ValueCallback<Uri[]> fileCb;
    private PermissionRequest camReq;

    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final ConcurrentHashMap<Integer, String> bodies = new ConcurrentHashMap<Integer, String>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        self = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.parseColor(BG));
        getWindow().setNavigationBarColor(Color.parseColor(BG));

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor(BG));
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor(BG));
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.requestFocus();
        web.addJavascriptInterface(new Net(), "Native");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("file".equals(u.getScheme())) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (ActivityNotFoundException e) {
                    // açacak uygulama yok
                }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView = view;
                customCb = callback;
                web.setVisibility(View.GONE);
                root.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                immersive(true);
            }

            @Override
            public void onHideCustomView() {
                hideCustom();
            }

            /** QR tarama için kamera izni (yalnızca video yakalama istekleri). */
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        boolean video = false;
                        for (String r : request.getResources()) {
                            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) {
                                video = true;
                            }
                        }
                        if (!video) {
                            request.deny();
                            return;
                        }
                        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                            request.grant(new String[] {PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                        } else {
                            camReq = request;
                            requestPermissions(new String[] {Manifest.permission.CAMERA}, REQ_CAM);
                        }
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCb != null) {
                    fileCb.onReceiveValue(null);
                }
                fileCb = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "Dosya seç"), REQ_FILE);
                } catch (ActivityNotFoundException e) {
                    fileCb = null;
                    cb.onReceiveValue(null);
                }
                return true;
            }
        });

        web.loadUrl("file:///android_asset/index.html");
    }

    private DownloadManager dm() {
        return (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
    }

    /** Başka bir ekrandan sayfaya JavaScript gönderir. */
    static void js(final String code) {
        final MainActivity m = self;
        if (m == null || m.web == null) {
            return;
        }
        m.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                m.web.evaluateJavascript(code, null);
            }
        });
    }

    /** Yayını MX Player Pro'da (yoksa MX Player'da) açar; ikisi de yoksa Play Store'u açar. */
    private void openInMx(String url, String name) {
        String[] pkgs = {"com.mxtech.videoplayer.pro", "com.mxtech.videoplayer.ad"};
        for (int i = 0; i < pkgs.length; i++) {
            try {
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setDataAndType(Uri.parse(url), "video/*");
                it.setPackage(pkgs[i]);
                it.putExtra("title", name == null ? "" : name);
                it.putExtra("return_result", false);
                startActivity(it);
                return;
            } catch (ActivityNotFoundException e) {
                // sıradaki paketi dene
            }
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.mxtech.videoplayer.pro")));
        } catch (ActivityNotFoundException e) {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=com.mxtech.videoplayer.pro")));
        }
        js("window.__mxMissing&&window.__mxMissing()");
    }

    /** Yayını mpv (mpv-android) ile açar; kurulu değilse Play Store'u açar. */
    private void openInMpv(String url, String name) {
        try {
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(Uri.parse(url), "video/*");
            it.setPackage("is.xyz.mpv");
            it.putExtra("title", name == null ? "" : name);
            startActivity(it);
            return;
        } catch (ActivityNotFoundException e) {
            // kurulu değil
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=is.xyz.mpv")));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=is.xyz.mpv")));
            } catch (ActivityNotFoundException e2) {
                // tarayıcı da yok
            }
        }
        js("window.__mpvMissing&&window.__mpvMissing()");
    }

    /** Yayını XPlayer (InShot, com.inshot.xplayer) ile açar; kurulu değilse Play Store'u açar. */
    private void openInXp(String url, String name) {
        try {
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(Uri.parse(url), "video/*");
            it.setPackage("com.inshot.xplayer");
            it.putExtra("title", name == null ? "" : name);
            startActivity(it);
            return;
        } catch (ActivityNotFoundException e) {
            // kurulu değil
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.inshot.xplayer")));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.inshot.xplayer")));
            } catch (ActivityNotFoundException e2) {
                // tarayıcı da yok
            }
        }
        js("window.__xpMissing&&window.__xpMissing()");
    }

    /** Kurulu GoodPlayer paketini döndürür (ücretsiz veya Pro); yoksa null. */
    private String goodPlayerPkg() {
        String[] pk = {"com.hustmobile.goodplayer", "com.hustmobile.goodplayerpro"};
        for (String p : pk) {
            try {
                getPackageManager().getPackageInfo(p, 0);
                return p;
            } catch (Exception e) {
                // kurulu değil
            }
        }
        return null;
    }

    /** Yayını GoodPlayer (Hustmobile) ile açar; kurulu değilse Play Store'u açar. */
    private void openInGp(String url, String name) {
        String pkg = goodPlayerPkg();
        if (pkg != null) {
            try {
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setDataAndType(Uri.parse(url), "video/*");
                it.setPackage(pkg);
                it.putExtra("title", name == null ? "" : name);
                startActivity(it);
                return;
            } catch (ActivityNotFoundException e) {
                // açılamadı
            }
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.hustmobile.goodplayer")));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.hustmobile.goodplayer")));
            } catch (ActivityNotFoundException e2) {
                // tarayıcı da yok
            }
        }
        js("window.__gpMissing&&window.__gpMissing()");
    }

    /**
     * XMTV Player'ın paket adı doğrulanamadığından, videoyu açabilen uygulamalar arasından görünen adı "xmtv" içeren
     * uygulamanın paketini bulur; yoksa null.
     */
    private String xmtvPkg() {
        try {
            Intent probe = new Intent(Intent.ACTION_VIEW);
            probe.setDataAndType(Uri.parse("http://example.com/video.mp4"), "video/*");
            java.util.List<android.content.pm.ResolveInfo> l = getPackageManager().queryIntentActivities(probe, 0);
            for (android.content.pm.ResolveInfo ri : l) {
                CharSequence lb = ri.loadLabel(getPackageManager());
                String pk = ri.activityInfo.packageName;
                if ((lb != null && lb.toString().toLowerCase(java.util.Locale.ROOT).contains("xmtv")) || pk.toLowerCase(java.util.Locale.ROOT).contains("xmtv")) {
                    return pk;
                }
            }
        } catch (Throwable t) {
            // bulunamadı
        }
        return null;
    }

    /** Yayını XMTV Player ile açar; kurulu değilse Play Store'da "XMTV Player" araması açar. */
    private void openInXm(String url, String name) {
        String pkg = xmtvPkg();
        if (pkg != null) {
            try {
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setDataAndType(Uri.parse(url), "video/*");
                it.setPackage(pkg);
                it.putExtra("title", name == null ? "" : name);
                startActivity(it);
                return;
            } catch (ActivityNotFoundException e) {
                // açılamadı
            }
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=XMTV%20Player&c=apps")));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/search?q=XMTV%20Player&c=apps")));
            } catch (ActivityNotFoundException e2) {
                // tarayıcı da yok
            }
        }
        js("window.__xmMissing&&window.__xmMissing()");
    }

    private static final String[] BS_PKGS = {"com.bsplayer.bspandroid.free", "com.bsplayer.bspandroid.full"};

    /** Kurulu BSPlayer paketini döndürür (ücretsiz veya tam sürüm); yoksa null. */
    private String bsPlayerPkg() {
        for (String p : BS_PKGS) {
            try {
                getPackageManager().getPackageInfo(p, 0);
                return p;
            } catch (Exception e) {
                // kurulu değil
            }
        }
        return null;
    }

    /** Yayını BSPlayer ile açar; kurulu değilse Play Store'u açar. */
    private void openInBs(String url, String name) {
        String pkg = bsPlayerPkg();
        if (pkg != null) {
            try {
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setDataAndType(Uri.parse(url), "video/*");
                it.setPackage(pkg);
                it.putExtra("title", name == null ? "" : name);
                startActivity(it);
                return;
            } catch (ActivityNotFoundException e) {
                // açılamadı
            }
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.bsplayer.bspandroid.free")));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.bsplayer.bspandroid.free")));
            } catch (ActivityNotFoundException e2) {
                // tarayıcı da yok
            }
        }
        js("window.__bsMissing&&window.__bsMissing()");
    }

    private static final String[] VP_PKGS = {"com.videoplayer.playvideo.vplayer", "com.appwibe.newvideoplayer"};

    /** Kurulu VPlayer paketini döndürür; "VPlayer" adıyla birden çok uygulama olduğundan bilinen adaylar sırayla aranır. */
    private String vPlayerPkg() {
        for (String p : VP_PKGS) {
            try {
                getPackageManager().getPackageInfo(p, 0);
                return p;
            } catch (Exception e) {
                // kurulu değil
            }
        }
        return null;
    }

    /** Yayını VPlayer ile açar; kurulu değilse Play Store'da "VPlayer" araması açar. */
    private void openInVp(String url, String name) {
        String pkg = vPlayerPkg();
        if (pkg != null) {
            try {
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setDataAndType(Uri.parse(url), "video/*");
                it.setPackage(pkg);
                it.putExtra("title", name == null ? "" : name);
                startActivity(it);
                return;
            } catch (ActivityNotFoundException e) {
                // açılamadı
            }
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=VPlayer&c=apps")));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/search?q=VPlayer&c=apps")));
            } catch (ActivityNotFoundException e2) {
                // tarayıcı da yok
            }
        }
        js("window.__vpMissing&&window.__vpMissing()");
    }

    private void immersive(boolean on) {
        View d = getWindow().getDecorView();
        if (on) {
            d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } else {
            d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    private void hideCustom() {
        if (customView == null) {
            return;
        }
        root.removeView(customView);
        customView = null;
        web.setVisibility(View.VISIBLE);
        immersive(false);
        if (customCb != null) {
            customCb.onCustomViewHidden();
            customCb = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_CAM && camReq != null) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                camReq.grant(new String[] {PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            } else {
                camReq.deny();
            }
            camReq = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && fileCb != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
            fileCb.onReceiveValue(result);
            fileCb = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (customView != null) {
            hideCustom();
            return;
        }
        // Sayfa önce kendi geri adımını dener (pencere, sezon, arama); yoksa uygulamadan çıkar
        web.evaluateJavascript("(function(){return !!(window.__back&&window.__back());})()", new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String v) {
                if (!"true".equals(v)) {
                    MainActivity.super.onBackPressed();
                }
            }
        });
    }

    /** TV kumandası: renkli tuşlar, menü, bilgi, rehber ve son kanal tuşları sayfaya iletilir. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0 && customView == null) {
            String a = null;
            switch (e.getKeyCode()) {
                case KeyEvent.KEYCODE_PROG_RED:
                    a = "red";
                    break;
                case KeyEvent.KEYCODE_PROG_GREEN:
                    a = "green";
                    break;
                case KeyEvent.KEYCODE_PROG_YELLOW:
                    a = "yellow";
                    break;
                case KeyEvent.KEYCODE_PROG_BLUE:
                    a = "blue";
                    break;
                case KeyEvent.KEYCODE_MENU:
                    a = "menu";
                    break;
                case KeyEvent.KEYCODE_INFO:
                    a = "info";
                    break;
                case KeyEvent.KEYCODE_GUIDE:
                    a = "cats";
                    break;
                case KeyEvent.KEYCODE_LAST_CHANNEL:
                    a = "last";
                    break;
                case KeyEvent.KEYCODE_BOOKMARK:
                    a = "fav";
                    break;
                default:
                    break;
            }
            if (a != null) {
                web.evaluateJavascript("window.__rc&&window.__rc('" + a + "')", null);
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // Kumanda/Android TV: geri tuşu tam ekrandan çıkarır
        if (keyCode == KeyEvent.KEYCODE_BACK && customView != null) {
            hideCustom();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        self = null;
        pool.shutdownNow();
        root.removeAllViews();
        web.destroy();
        super.onDestroy();
    }

    /** Sayfadaki window.<fn>(arg) işlevini çağırır. */
    private void jsCall(final String fn, final String arg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript("window." + fn + "&&window." + fn + "(" + JSONObject.quote(arg) + ")", null);
            }
        });
    }

    /** Sayfanın çağırdığı yerel ağ köprüsü. */
    public class Net {

        @JavascriptInterface
        public void request(final int id, final String url, final String headersJson, final boolean probe) {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    doRequest(id, url, headersJson, probe);
                }
            });
        }

        @JavascriptInterface
        public boolean hasDownloads() {
            // Bazı TV kutularında indirme yöneticisi yoktur veya kapalıdır
            try {
                if (dm() == null) {
                    return false;
                }
                int st = getPackageManager().getApplicationEnabledSetting("com.android.providers.downloads");
                return st != android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                        && st != android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
            } catch (Exception e) {
                return true;
            }
        }

        /** Sistem indirme yöneticisine bir indirme ekler; indirme numarasını döndürür, hata olursa -1. */
        @JavascriptInterface
        public double startDownload(String url, String filename, String title, boolean wifiOnly) {
            try {
                DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                r.setTitle(title == null ? filename : title);
                r.setDescription("OPTİMUS İptv Player PRO");
                r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalFilesDir(MainActivity.this, Environment.DIRECTORY_MOVIES, filename);
                r.addRequestHeader("User-Agent", "Mozilla/5.0 (Linux; Android) OPTIMUS-IPTV");
                if (wifiOnly) {
                    r.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI);
                }
                r.setAllowedOverMetered(!wifiOnly);
                r.setAllowedOverRoaming(!wifiOnly);
                return (double) dm().enqueue(r);
            } catch (Exception e) {
                return -1;
            }
        }

        /** Verilen indirme numaralarının durumunu JSON olarak döndürür. */
        @JavascriptInterface
        public String downloads(String idsJson) {
            Cursor c = null;
            try {
                JSONArray ids = new JSONArray(idsJson);
                long[] arr = new long[ids.length()];
                for (int i = 0; i < arr.length; i++) {
                    arr[i] = ids.getLong(i);
                }
                c = dm().query(new DownloadManager.Query().setFilterById(arr));
                JSONArray out = new JSONArray();
                if (c != null) {
                    while (c.moveToNext()) {
                        JSONObject o = new JSONObject();
                        o.put("id", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)));
                        o.put("status", c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)));
                        o.put("bytes", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)));
                        o.put("total", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)));
                        o.put("reason", c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)));
                        String uri = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI));
                        o.put("uri", uri == null ? "" : uri);
                        out.put(o);
                    }
                }
                return out.toString();
            } catch (Exception e) {
                return "[]";
            } finally {
                if (c != null) {
                    c.close();
                }
            }
        }

        /** İndirmeyi durdurur ve dosyasını siler. */
        @JavascriptInterface
        public void removeDownload(double id) {
            try {
                dm().remove((long) id);
            } catch (Exception e) {
                // zaten silinmiş
            }
        }

        @JavascriptInterface
        public double freeBytes() {
            try {
                File d = getExternalFilesDir(Environment.DIRECTORY_MOVIES);
                if (d == null) {
                    d = getFilesDir();
                }
                return (double) new StatFs(d.getAbsolutePath()).getAvailableBytes();
            } catch (Exception e) {
                return 0;
            }
        }

        /** Sunucu/liste bilgilerini kalıcı yerel belleğe yazar (boş değer = sil). */
        @JavascriptInterface
        public void saveKV(String k, String v) {
            try {
                android.content.SharedPreferences.Editor ed = getSharedPreferences("optimus_kv", Context.MODE_PRIVATE).edit();
                if (v == null || v.length() == 0) ed.remove(k); else ed.putString(k, v);
                ed.apply();
            } catch (Throwable e) { }
        }

        /** Kalıcı yerel bellekteki tüm kayıtları JSON olarak döndürür. */
        @JavascriptInterface
        public String loadKV() {
            try {
                JSONObject o = new JSONObject();
                for (java.util.Map.Entry<String, ?> en : getSharedPreferences("optimus_kv", Context.MODE_PRIVATE).getAll().entrySet()) {
                    if (en.getValue() instanceof String) o.put(en.getKey(), en.getValue());
                }
                return o.toString();
            } catch (Throwable e) {
                return "{}";
            }
        }

        /** Ekranın desteklediği HDR türleri (virgülle ayrılmış). */
        @JavascriptInterface
        public String hdrTypes() {
            try {
                if (android.os.Build.VERSION.SDK_INT < 24) return "";
                android.view.Display d = getWindowManager().getDefaultDisplay();
                android.view.Display.HdrCapabilities hc = d.getHdrCapabilities();
                if (hc == null) return "";
                StringBuilder sb = new StringBuilder();
                for (int ty : hc.getSupportedHdrTypes()) {
                    String n = ty == 1 ? "Dolby Vision" : ty == 2 ? "HDR10" : ty == 3 ? "HLG" : ty == 4 ? "HDR10+" : null;
                    if (n != null) { if (sb.length() > 0) sb.append(","); sb.append(n); }
                }
                return sb.toString();
            } catch (Throwable e) {
                return "";
            }
        }

        /** "sürümAdı|sürümKodu" döndürür. */
        @JavascriptInterface
        public String appVersion() {
            try {
                android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                return pi.versionName + "|" + pi.versionCode;
            } catch (Exception e) {
                return "";
            }
        }

        /** Yeni APK'yı indirme yöneticisiyle indirir; indirme numarasını döndürür, hata olursa -1. */
        @JavascriptInterface
        public double startApkDownload(String url) {
            try {
                if (!url.startsWith("https://")) {
                    return -1;
                }
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir != null) {
                    File old = new File(dir, "optimus-update.apk");
                    if (old.exists()) {
                        old.delete();
                    }
                }
                DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                r.setTitle("OPTİMUS güncellemesi");
                r.setDescription("OPTİMUS İptv Player PRO");
                r.setMimeType("application/vnd.android.package-archive");
                r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalFilesDir(MainActivity.this, Environment.DIRECTORY_DOWNLOADS, "optimus-update.apk");
                return (double) dm().enqueue(r);
            } catch (Exception e) {
                return -1;
            }
        }

        /** İndirilen APK için sistem kurulum ekranını açar. Dönüş: ok, perm (izin gerekli), nofile, err. */
        @JavascriptInterface
        public String installApk(double id) {
            try {
                if (!getPackageManager().canRequestPackageInstalls()) {
                    Intent s = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + getPackageName()));
                    s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(s);
                    return "perm";
                }
                Uri u = dm().getUriForDownloadedFile((long) id);
                if (u == null) {
                    return "nofile";
                }
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(u, "application/vnd.android.package-archive");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return "ok";
            } catch (Exception e) {
                return "err";
            }
        }

        @JavascriptInterface
        public boolean isTv() {
            try {
                UiModeManager um = (UiModeManager) getSystemService(Context.UI_MODE_SERVICE);
                if (um != null && um.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION) {
                    return true;
                }
            } catch (Exception ignored) {
                // algılanamazsa telefon varsay
            }
            return !getPackageManager().hasSystemFeature("android.hardware.touchscreen");
        }

        /** Telefon kamerasıyla QR tarar (Google kod tarayıcısı). Sonuç sayfaya __qrResult / __qrFail / __qrCancel ile gelir. */
        @JavascriptInterface
        public void scanQr() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions opts =
                                new com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                                        .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE)
                                        .build();
                        com.google.mlkit.vision.codescanner.GmsBarcodeScanner sc =
                                com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(MainActivity.this, opts);
                        sc.startScan()
                                .addOnSuccessListener(new com.google.android.gms.tasks.OnSuccessListener<com.google.mlkit.vision.barcode.common.Barcode>() {
                                    @Override
                                    public void onSuccess(com.google.mlkit.vision.barcode.common.Barcode b) {
                                        String v = b.getRawValue();
                                        jsCall("__qrResult", v == null ? "" : v);
                                    }
                                })
                                .addOnCanceledListener(new com.google.android.gms.tasks.OnCanceledListener() {
                                    @Override
                                    public void onCanceled() {
                                        jsCall("__qrCancel", "");
                                    }
                                })
                                .addOnFailureListener(new com.google.android.gms.tasks.OnFailureListener() {
                                    @Override
                                    public void onFailure(Exception e) {
                                        jsCall("__qrFail", e.getMessage() == null ? "" : e.getMessage());
                                    }
                                });
                    } catch (Throwable e) {
                        jsCall("__qrFail", "Kod tarayıcı kullanılamıyor");
                    }
                }
            });
        }

        private RemoteServer remote;

        /** Uzaktan erişim sunucusunu başlatır; telefonda açılacak adresi döndürür ("" = başarısız). */
        @JavascriptInterface
        public String remoteStart() {
            try {
                if (remote == null) {
                    String page = "";
                    java.io.InputStream in = getAssets().open("remote.html");
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                    in.close();
                    page = new String(bo.toByteArray(), "UTF-8");
                    remote = new RemoteServer(page, new RemoteServer.Handler() {
                        @Override
                        public void onMessage(final String json) {
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    web.evaluateJavascript("window.__remote&&window.__remote(" + JSONObject.quote(json) + ")", null);
                                }
                            });
                        }
                    });
                }
                return remote.start();
            } catch (Throwable e) {
                return "";
            }
        }

        @JavascriptInterface
        public void remoteStop() {
            try { if (remote != null) remote.stop(); } catch (Throwable e) { }
        }

        @JavascriptInterface
        public boolean remoteRunning() {
            return remote != null && remote.isRunning();
        }

        @JavascriptInterface
        public String remoteUrl() {
            return remote != null && remote.isRunning() ? remote.url() : "";
        }

        @JavascriptInterface
        public void exitApp() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    finishAffinity();
                }
            });
        }

        @JavascriptInterface
        public boolean hasVlc() {
            return true;
        }

        @JavascriptInterface
        public boolean hasExo() {
            return true;
        }

        /** Sayfa, tam ekran oynatıcıdaki sol kanal listesi için canlı kanalları gönderir ([[ad,url],...]; boş = liste yok). */
        @JavascriptInterface
        public void setChannels(String json, String currentUrl) {
            ChannelPanel.set(json, currentUrl);
        }

        /** Yedek dosyasını kaydeder (Android 10+: İndirilenler/OPTIMUS, eski sürümler: uygulama klasörü). Konumu döndürür, olmadıysa boş. */
        @JavascriptInterface
        public String saveFile(String name, String text) {
            try {
                byte[] data = (text == null ? "" : text).getBytes("UTF-8");
                String safe = name == null ? "optimus-yedek.json" : name.replaceAll("[^A-Za-z0-9._-]", "_");
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentResolver cr = getContentResolver();
                    Uri col = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                    try {
                        cr.delete(col, MediaStore.Downloads.DISPLAY_NAME + "=? AND " + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                                new String[]{safe, "Download/OPTIMUS%"});
                    } catch (Throwable ignore) {
                        // eski kayıt silinemedi
                    }
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.DISPLAY_NAME, safe);
                    v.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                    v.put(MediaStore.Downloads.RELATIVE_PATH, "Download/OPTIMUS");
                    Uri u = cr.insert(col, v);
                    if (u == null) return "";
                    OutputStream os = cr.openOutputStream(u);
                    if (os == null) return "";
                    try {
                        os.write(data);
                    } finally {
                        os.close();
                    }
                    return "İndirilenler/OPTIMUS/" + safe;
                }
                File dir = new File(getExternalFilesDir(null), "yedek");
                if (!dir.exists() && !dir.mkdirs()) return "";
                File f = new File(dir, safe);
                FileOutputStream fo = new FileOutputStream(f);
                try {
                    fo.write(data);
                } finally {
                    fo.close();
                }
                return f.getAbsolutePath();
            } catch (Throwable e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean hasMx() {
            return installed("com.mxtech.videoplayer.pro") || installed("com.mxtech.videoplayer.ad");
        }

        @JavascriptInterface
        public boolean hasMpv() {
            return installed("is.xyz.mpv");
        }

        @JavascriptInterface
        public boolean hasXm() {
            return xmtvPkg() != null;
        }

        @JavascriptInterface
        public boolean hasBs() {
            return bsPlayerPkg() != null;
        }

        @JavascriptInterface
        public boolean hasVp() {
            return vPlayerPkg() != null;
        }

        @JavascriptInterface
        public boolean hasGp() {
            return goodPlayerPkg() != null;
        }

        @JavascriptInterface
        public boolean hasXp() {
            return installed("com.inshot.xplayer");
        }

        private boolean installed(String pkg) {
            try {
                getPackageManager().getPackageInfo(pkg, 0);
                return true;
            } catch (Throwable e) {
                return false;
            }
        }

        /** ExoPlayer (Media3) ile oynatır. */
        @JavascriptInterface
        public void playExo(final String url, final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    ExoActivity p = ExoActivity.instance;
                    if (p != null) {
                        p.load(url, name);
                        if (p.isInPictureInPictureMode()) {
                            Intent f = new Intent(MainActivity.this, ExoActivity.class);
                            f.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            startActivity(f);
                        }
                    } else {
                        Intent i = new Intent(MainActivity.this, ExoActivity.class);
                        i.putExtra("url", url);
                        i.putExtra("name", name);
                        startActivity(i);
                    }
                }
            });
        }

        @JavascriptInterface
        public void playNative(final String url, final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    PlayerActivity p = PlayerActivity.instance;
                    if (p != null) {
                        p.load(url, name);
                        if (p.isInPictureInPictureMode()) {
                            Intent f = new Intent(MainActivity.this, PlayerActivity.class);
                            f.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            startActivity(f);
                        }
                    } else {
                        Intent i = new Intent(MainActivity.this, PlayerActivity.class);
                        i.putExtra("url", url);
                        i.putExtra("name", name);
                        startActivity(i);
                    }
                }
            });
        }

        @JavascriptInterface
        public void playMx(final String url, final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openInMx(url, name);
                }
            });
        }

        /** mpv (mpv-android) ile oynatır. */
        @JavascriptInterface
        public void playMpv(final String url, final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openInMpv(url, name);
                }
            });
        }

        /** XMTV Player ile oynatır. */
        @JavascriptInterface
        public void playXm(final String url, final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openInXm(url, name);
                }
            });
        }

        /** BSPlayer ile oynatır. */
        @JavascriptInterface
        public void playBs(final String url, final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openInBs(url, name);
                }
            });
        }

        /** VPlayer ile oynatır. */
        @JavascriptInterface
        public void playVp(final String url, final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openInVp(url, name);
                }
            });
        }

        /** GoodPlayer ile oynatır. */
        @JavascriptInterface
        public void playGp(final String url, final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openInGp(url, name);
                }
            });
        }

        /** XPlayer ile oynatır. */
        @JavascriptInterface
        public void playXp(final String url, final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openInXp(url, name);
                }
            });
        }

        @JavascriptInterface
        public String chunk(int id, int index) {
            String b = bodies.get(id);
            if (b == null) {
                return "";
            }
            int start = index * CHUNK;
            if (start >= b.length()) {
                return "";
            }
            return b.substring(start, Math.min(b.length(), start + CHUNK));
        }

        @JavascriptInterface
        public void release(int id) {
            bodies.remove(id);
        }
    }

    private void doRequest(int id, String url, String headersJson, boolean probe) {
        int status = -1;
        String ctype = "";
        int chunks = 0;
        String err = "";
        HttpURLConnection c = null;
        try {
            JSONObject hs = (headersJson == null || headersJson.length() == 0)
                    ? new JSONObject() : new JSONObject(headersJson);
            String cur = url;
            for (int hop = 0; hop < 6; hop++) {
                c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) OPTIMUS-IPTV");
                Iterator<String> it = hs.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    c.setRequestProperty(k, hs.getString(k));
                }
                status = c.getResponseCode();
                if (status >= 300 && status < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc != null) {
                        cur = new URL(new URL(cur), loc).toString();
                        c.disconnect();
                        c = null;
                        continue;
                    }
                }
                break;
            }
            if (c == null) {
                throw new IOException("Çok fazla yönlendirme");
            }
            String ct = c.getContentType();
            ctype = ct == null ? "" : ct;
            if (!probe) {
                InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                String body = "";
                if (in != null) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    int total = 0;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > MAX_BODY) {
                            throw new IOException("Yanıt çok büyük");
                        }
                        out.write(buf, 0, n);
                    }
                    in.close();
                    body = new String(out.toByteArray(), "UTF-8");
                }
                bodies.put(id, body);
                chunks = (body.length() + CHUNK - 1) / CHUNK;
            }
        } catch (Exception e) {
            status = -1;
            err = String.valueOf(e.getMessage());
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
        final String js = "window.__nat&&window.__nat(" + id + "," + status + ","
                + JSONObject.quote(ctype) + "," + chunks + "," + JSONObject.quote(err) + ")";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null) {
                    web.evaluateJavascript(js, null);
                }
            }
        });
    }
}
