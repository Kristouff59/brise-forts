package com.briseforts.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ActivityInfo;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.net.URL;
import java.net.HttpURLConnection;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Brise-Forts : la page du jeu tourne dans une WebView.
 * Le Bluetooth de la Granboard est géré ici en natif (la WebView Android
 * n'a pas le Bluetooth web) et relayé à la page via l'objet JS « AndroidBLE ».
 */
public class MainActivity extends Activity {

    private static final UUID SERVICE = UUID.fromString("442f1570-8a00-9a28-cbe1-e1d4212d53eb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int REQ_PERMS = 42;
    private static final int REQ_MEDIA = 43;
    private PermissionRequest pendingMedia;
    private static final long SCAN_TIMEOUT_MS = 12000;

    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothDevice device;
    private BluetoothGattCharacteristic writeChar;
    private boolean scanning = false, connected = false, wantConnection = false, pendingConnect = false;
    private int failCount = 0, connectToken = 0, attempt = 0, lastCode = 0;
    private boolean discoverRetried = false;
    private final ArrayDeque<byte[]> writeQueue = new ArrayDeque<>();
    private boolean writeBusy = false;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // garde la trace du dernier plantage pour l'afficher au prochain lancement
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter(); ex.printStackTrace(new java.io.PrintWriter(sw));
                String tr = sw.toString(); if (tr.length() > 1500) tr = tr.substring(0, 1500);
                getSharedPreferences("diag", MODE_PRIVATE).edit().putString("crash", "Android " + Build.VERSION.SDK_INT + " · " + Build.MODEL + "\n" + tr).commit();
            } catch (Throwable ignored) { }
            if (prev != null) prev.uncaughtException(t, ex);
        });
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);

        web = new WebView(this);
        web.setBackgroundColor(0xFF0E1014);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setTextZoom(100); // ignore la taille de police du système : sinon l'interface déborde
        // micro et caméra pour la voix et la vidéo en ligne : on demande l'autorisation Android puis on l'accorde à la page
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    java.util.List<String> need = new java.util.ArrayList<>();
                    for (String r : request.getResources()) {
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) need.add(Manifest.permission.RECORD_AUDIO);
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) need.add(Manifest.permission.CAMERA);
                    }
                    java.util.List<String> missing = new java.util.ArrayList<>();
                    if (Build.VERSION.SDK_INT >= 23) for (String p : need) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
                    if (missing.isEmpty()) { request.grant(request.getResources()); return; }
                    if (pendingMedia != null) { try { pendingMedia.deny(); } catch (Exception ignored) { } }
                    pendingMedia = request;
                    requestPermissions(missing.toArray(new String[0]), REQ_MEDIA);
                });
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail d) {
                try { getSharedPreferences("diag", MODE_PRIVATE).edit().putString("crash", "Moteur de la page arrêté (" + (Build.VERSION.SDK_INT >= 26 && d.didCrash() ? "plantage" : "mémoire") + ") · Android " + Build.VERSION.SDK_INT + " · " + Build.MODEL).commit(); } catch (Throwable ignored) { }
                recreate();
                return true;
            }
            @Override
            public void onPageFinished(WebView view, String url) {
                String c = getSharedPreferences("diag", MODE_PRIVATE).getString("crash", null);
                if (c != null) {
                    getSharedPreferences("diag", MODE_PRIVATE).edit().remove("crash").apply();
                    String safe = c.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n");
                    view.evaluateJavascript("window.__lastCrash&&window.__lastCrash('" + safe + "')", null);
                }
            }
        });
        takeLink(getIntent());
        web.addJavascriptInterface(new Bridge(), "AndroidBLE");
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.loadUrl("file:///android_asset/index.html");
        // conteneur noir : on décale le jeu hors de l'encoche de l'appareil photo (affichage bord à bord d'Android 15+)
        final android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        root.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
            root.setOnApplyWindowInsetsListener((v, ins) -> {
                android.view.DisplayCutout dc = ins.getDisplayCutout();
                if (dc != null) v.setPadding(dc.getSafeInsetLeft(), dc.getSafeInsetTop(), dc.getSafeInsetRight(), dc.getSafeInsetBottom());
                else v.setPadding(0, 0, 0, 0);
                return ins;
            });
        }
        setContentView(root);
        // bouton retour : Android 13+ (obligatoire en ciblant Android 16, onBackPressed n'y est plus appelé)
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        web.requestFocus();
        hideSystemBars();

        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(android.view.WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                return;
            }
        }
        web.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    protected void onResume() { super.onResume(); web.onResume(); }

    @Override
    protected void onPause() { web.onPause(); super.onPause(); }

    @Override
    protected void onDestroy() {
        wantConnection = false;
        stopScan();
        closeGatt();
        web.destroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        String k = null;
        switch (e.getKeyCode()) {
            case android.view.KeyEvent.KEYCODE_DPAD_UP: k = "up"; break;
            case android.view.KeyEvent.KEYCODE_DPAD_DOWN: k = "down"; break;
            case android.view.KeyEvent.KEYCODE_DPAD_LEFT: k = "left"; break;
            case android.view.KeyEvent.KEYCODE_DPAD_RIGHT: k = "right"; break;
            case android.view.KeyEvent.KEYCODE_DPAD_CENTER:
            case android.view.KeyEvent.KEYCODE_ENTER:
            case android.view.KeyEvent.KEYCODE_NUMPAD_ENTER:
            case android.view.KeyEvent.KEYCODE_BUTTON_A:
            case android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: k = "ok"; break;
            case android.view.KeyEvent.KEYCODE_MENU: k = "menu"; break;
        }
        if (k != null && web != null) {
            if (e.getAction() == android.view.KeyEvent.ACTION_DOWN && e.getRepeatCount() % 3 == 0)
                web.evaluateJavascript("window.__key&&window.__key('" + k + "')", null);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() { handleBack(); }

    private void handleBack() {
        web.evaluateJavascript("window.__back ? window.__back() : 'exit'", value -> {
            if (value != null && value.contains("exit")) finish();
        });
    }

    /* ------------------------------------------------------------------ */
    /* Pont JavaScript                                                     */
    /* ------------------------------------------------------------------ */

    // lien d'invitation au mode en ligne : dartsarcade://join/CODE
    private String pendingLink = null;
    private void takeLink(Intent it) {
        try { if (it != null && it.getData() != null && "dartsarcade".equals(it.getData().getScheme())) pendingLink = it.getData().toString(); } catch (Throwable ignored) { }
    }
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        takeLink(intent);
        if (pendingLink != null && web != null) {
            final String l = pendingLink.replace("\\", "").replace("'", "");
            pendingLink = null;
            web.evaluateJavascript("window.__link&&window.__link('" + l + "')", null);
        }
    }

    private class Bridge {
        // partage du texte d'invitation (mode en ligne)
        @JavascriptInterface
        public void copy(final String text) { ui.post(() -> { try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Darts Arcade", text));
        } catch (Throwable ignored) { } }); }

        @JavascriptInterface
        public void share(final String text) { ui.post(() -> { try {
            Intent i = new Intent(Intent.ACTION_SEND); i.setType("text/plain"); i.putExtra(Intent.EXTRA_TEXT, text);
            startActivity(Intent.createChooser(i, "Inviter"));
        } catch (Throwable ignored) { } }); }
        @JavascriptInterface
        public String launchLink() { String l = pendingLink; pendingLink = null; return l == null ? "" : l; }
        // Philips Hue : requêtes HTTPS vers le pont du réseau local (certificat auto-signé accepté uniquement pour une adresse locale)
        @JavascriptInterface
        public void hueHttp(final int id, final String method, final String url, final String body, final String key) {
            new Thread(() -> {
                int code = 0; String out = "";
                try {
                    URL u = new URL(url);
                    HttpURLConnection c = (HttpURLConnection) u.openConnection();
                    String h = u.getHost();
                    boolean local = h.startsWith("192.168.") || h.startsWith("10.") || h.matches("^172\\.(1[6-9]|2[0-9]|3[01])\\..*");
                    if (c instanceof HttpsURLConnection && local) {
                        SSLContext ctx = SSLContext.getInstance("TLS");
                        ctx.init(null, new TrustManager[]{ new X509TrustManager() {
                            public void checkClientTrusted(java.security.cert.X509Certificate[] a, String b) {}
                            public void checkServerTrusted(java.security.cert.X509Certificate[] a, String b) {}
                            public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
                        }}, new java.security.SecureRandom());
                        ((HttpsURLConnection) c).setSSLSocketFactory(ctx.getSocketFactory());
                        ((HttpsURLConnection) c).setHostnameVerifier((hn, ss) -> true);
                    }
                    c.setConnectTimeout(4000); c.setReadTimeout(6000);
                    c.setRequestMethod(method);
                    if (key != null && key.length() > 0) c.setRequestProperty("hue-application-key", key);
                    if (body != null && body.length() > 0) {
                        c.setDoOutput(true); c.setRequestProperty("Content-Type", "application/json");
                        OutputStream os = c.getOutputStream(); os.write(body.getBytes("UTF-8")); os.close();
                    }
                    code = c.getResponseCode();
                    InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    if (is != null) { ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] buf = new byte[4096]; int n; while ((n = is.read(buf)) > 0) bo.write(buf, 0, n); is.close(); out = bo.toString("UTF-8"); }
                    c.disconnect();
                } catch (Exception e) { code = -1; out = String.valueOf(e.getMessage()); }
                String b64 = Base64.encodeToString(out.getBytes(java.nio.charset.StandardCharsets.UTF_8), Base64.NO_WRAP);
                js("window.__hue&&window.__hue(" + id + "," + code + ",'" + b64 + "')");
            }).start();
        }

        @JavascriptInterface
        public void setLandscape(boolean on) { ui.post(() -> setRequestedOrientation(on ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_FULL_USER)); }

        @JavascriptInterface
        public void connect() { ui.post(() -> { try {
            if (connected) return;
            // relance manuelle : on repart de zéro, en visant directement la dernière cible connue (évite les recherches répétées que Android bride)
            stopScan(); failCount = 0; attempt = 0; lastCode = 0; closeGatt(); device = null;
            String addr = getSharedPreferences("ble", MODE_PRIVATE).getString("addr", null);
            if (addr != null && adapter != null) { try { device = adapter.getRemoteDevice(addr); } catch (Exception ignored) { device = null; } }
            startConnect();
        } catch (Throwable ex) { scanning = false; status("error", "Erreur Bluetooth : " + ex.getClass().getSimpleName() + (ex.getMessage() != null ? " · " + ex.getMessage() : "")); } }); }

        @JavascriptInterface
        public void disconnect() { ui.post(() -> { wantConnection = false; stopScan(); closeGatt(); status("disconnected", ""); }); }

        @JavascriptInterface
        public boolean isConnected() { return connected; }

        @JavascriptInterface
        public void write(String base64) {
            try {
                byte[] data = Base64.decode(base64, Base64.DEFAULT);
                ui.post(() -> enqueueWrite(data));
            } catch (IllegalArgumentException ignored) { }
        }
    }

    private void js(final String code) {
        ui.post(() -> web.evaluateJavascript(code, null));
    }

    private void status(String st, String msg) {
        String safe = msg == null ? "" : msg.replace("\\", "\\\\").replace("'", "\\'");
        js("window.__nativeBle && window.__nativeBle.onStatus('" + st + "','" + safe + "')");
    }

    /* ------------------------------------------------------------------ */
    /* Permissions                                                         */
    /* ------------------------------------------------------------------ */

    private String[] neededPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean hasPermissions() {
        if (Build.VERSION.SDK_INT < 23) return true;
        for (String p : neededPermissions()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_MEDIA) {
            PermissionRequest r = pendingMedia; pendingMedia = null;
            if (r == null) return;
            java.util.List<String> ok = new java.util.ArrayList<>();
            for (String res : r.getResources()) {
                String p = PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res) ? Manifest.permission.RECORD_AUDIO : PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res) ? Manifest.permission.CAMERA : null;
                if (p != null && checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) ok.add(res);
            }
            if (ok.isEmpty()) r.deny(); else r.grant(ok.toArray(new String[0]));
            return;
        }
        if (requestCode != REQ_PERMS) return;
        if (hasPermissions()) {
            if (pendingConnect) { pendingConnect = false; startConnect(); }
        } else {
            pendingConnect = false;
            status("error", "Autorisation Bluetooth refusée. Active-la dans les réglages de l'appli.");
        }
    }

    /* ------------------------------------------------------------------ */
    /* Recherche et connexion                                              */
    /* ------------------------------------------------------------------ */

    @SuppressLint("MissingPermission")
    private void startConnect() {
        if (adapter == null) { status("error", "Ce téléphone n'a pas de Bluetooth."); return; }
        if (!hasPermissions()) {
            pendingConnect = true;
            if (Build.VERSION.SDK_INT >= 23) requestPermissions(neededPermissions(), REQ_PERMS);
            return;
        }
        if (!adapter.isEnabled()) {
            status("error", "Active le Bluetooth puis réessaie.");
            try { startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); } catch (Exception ignored) { }
            return;
        }
        if (Build.VERSION.SDK_INT < 31 && !locationEnabled()) {
            status("error", "Active la localisation : Android en a besoin pour trouver la Granboard.");
            return;
        }
        if (connected || scanning) return;
        wantConnection = true;
        if (device != null) { connectGatt(device); return; }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { status("error", "Bluetooth indisponible."); return; }
        ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        scanning = true;
        status("scanning", "");
        try { scanner.startScan(null, settings, scanCallback); }
        catch (Throwable ex) { scanning = false; status("error", "Recherche Bluetooth impossible : " + ex.getClass().getSimpleName()); return; }
        ui.postDelayed(() -> {
            if (scanning) {
                stopScan();
                status("error", "Granboard introuvable. Allume la cible et réessaie.");
            }
        }, SCAN_TIMEOUT_MS);
    }

    private boolean locationEnabled() {
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return true;
        if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
        return lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (!scanning) return;
            BluetoothDevice d = result.getDevice();
            String name = null;
            try { name = d.getName(); } catch (SecurityException ignored) { }
            ScanRecord rec = result.getScanRecord();
            if (name == null && rec != null) name = rec.getDeviceName();
            boolean match = name != null && name.toUpperCase().startsWith("GRAN");
            if (!match && rec != null && rec.getServiceUuids() != null) {
                for (ParcelUuid u : rec.getServiceUuids()) if (SERVICE.equals(u.getUuid())) { match = true; break; }
            }
            if (match) {
                stopScan();
                device = d;
                status("connecting", "");
                ui.postDelayed(() -> { if (wantConnection && !connected && device == d) connectGatt(d); }, 500);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            status("error", "Recherche Bluetooth impossible (code " + errorCode + ").");
        }
    };

    @SuppressLint("MissingPermission")
    private void stopScan() {
        if (!scanning) return;
        scanning = false;
        try { if (scanner != null) scanner.stopScan(scanCallback); } catch (Exception ignored) { }
    }

    @SuppressLint("MissingPermission")
    private void connectGatt(BluetoothDevice d) {
        closeGatt();
        attempt++; discoverRetried = false;
        status("connecting", attempt > 1 ? "essai " + attempt + (lastCode != 0 ? " · code " + lastCode : "") : "");
        boolean auto = attempt % 2 == 0;   // un essai sur deux en mode « auto » : il attend que la cible accepte, sans délai d'expiration court
        try {
            if (Build.VERSION.SDK_INT >= 26) gatt = d.connectGatt(this, auto, gattCallback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, ui);
            else if (Build.VERSION.SDK_INT >= 23) gatt = d.connectGatt(this, auto, gattCallback, BluetoothDevice.TRANSPORT_LE);
            else gatt = d.connectGatt(this, auto, gattCallback);
        } catch (Throwable ex) {
            gatt = null;
            status("error", "Connexion impossible : " + ex.getClass().getSimpleName());
            return;
        }
        final int tok = ++connectToken;
        ui.postDelayed(() -> { if (tok == connectToken && !connected && gatt != null) { lastCode = -1; refreshCache(gatt); closeGatt(); onLinkFailed(false); } }, 25000);
        // si la cible tarde à répondre : on lance une recherche Bluetooth comme le fait l'écran Bluetooth d'Android, ce qui débloque souvent la connexion
        ui.postDelayed(() -> kickDiscovery(tok), 3000);
        ui.postDelayed(() -> kickDiscovery(tok), 14000);
    }

    @SuppressLint("MissingPermission")
    private void kickDiscovery(int tok) {
        if (tok != connectToken || connected || adapter == null || !wantConnection) return;
        try {
            if (!adapter.isDiscovering()) adapter.startDiscovery();
            ui.postDelayed(this::stopDiscovery, 9000);
        } catch (Throwable ignored) { }
    }

    @SuppressLint("MissingPermission")
    private void stopDiscovery() {
        try { if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery(); } catch (Throwable ignored) { }
    }

    private void refreshCache(BluetoothGatt g) {
        try { if (g != null) g.getClass().getMethod("refresh").invoke(g); } catch (Exception ignored) { }
    }

    /* Échec ou perte de liaison : on réessaie, puis on relance une vraie recherche si l'appareil mémorisé ne répond plus */
    private void onLinkFailed(boolean was) {
        status("disconnected", "");
        if (!wantConnection) return;
        if (!was) failCount++;
        if (failCount >= 4 || device == null) {
            failCount = 0; device = null;
            ui.postDelayed(() -> { if (wantConnection && !connected && !scanning) startConnect(); }, 2500);
        } else {
            final BluetoothDevice d = device;
            ui.postDelayed(() -> { if (wantConnection && !connected && d != null) connectGatt(d); }, was ? 1500 : 1200);
        }
    }

    @SuppressLint("MissingPermission")
    private void closeGatt() {
        connected = false;
        writeChar = null;
        writeQueue.clear();
        writeBusy = false;
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int st, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                ui.postDelayed(() -> { if (gatt != null && g == gatt) gatt.discoverServices(); }, 600);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                ui.post(() -> {
                    if (g != gatt) return;
                    boolean was = connected;
                    lastCode = st;
                    connectToken++;
                    if (!was) refreshCache(g);
                    closeGatt();
                    onLinkFailed(was);
                });
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onServicesDiscovered(BluetoothGatt g, int st) {
            ui.post(() -> {
                if (gatt == null || g != gatt) return;
                BluetoothGattService svc = gatt.getService(SERVICE);
                if (svc == null || st != BluetoothGatt.GATT_SUCCESS) {
                    if (!discoverRetried) { discoverRetried = true; refreshCache(gatt); ui.postDelayed(() -> { if (gatt != null) gatt.discoverServices(); }, 800); return; }
                    lastCode = st; connectToken++; closeGatt(); onLinkFailed(false); return;
                }
                BluetoothGattCharacteristic notifyChar = null, w = null, wFallback = null;
                List<BluetoothGattCharacteristic> chars = new ArrayList<>(svc.getCharacteristics());
                for (BluetoothGattCharacteristic c : chars) {
                    int p = c.getProperties();
                    if (notifyChar == null && (p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) notifyChar = c;
                    if (w == null && (p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) w = c;
                    if (wFallback == null && (p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) wFallback = c;
                }
                writeChar = w != null ? w : wFallback;
                if (notifyChar == null) { status("error", "Granboard : caractéristique introuvable."); return; }
                gatt.setCharacteristicNotification(notifyChar, true);
                BluetoothGattDescriptor desc = notifyChar.getDescriptor(CCCD);
                if (desc == null) { markConnected(); return; }
                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                } else {
                    writeDescriptorLegacy(desc);
                }
                ui.postDelayed(MainActivity.this::markConnected, 2000);
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int st) {
            ui.post(MainActivity.this::markConnected);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            onHit(value);
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < 33) onHit(c.getValue());
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
            ui.post(() -> { writeBusy = false; pumpWrites(); });
        }
    };

    @SuppressWarnings("deprecation")
    @SuppressLint("MissingPermission")
    private void writeDescriptorLegacy(BluetoothGattDescriptor desc) {
        desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        gatt.writeDescriptor(desc);
    }

    private void markConnected() {
        if (connected) return;
        connected = true; failCount = 0; attempt = 0; lastCode = 0; connectToken++;
        stopDiscovery();
        try { if (gatt != null) getSharedPreferences("ble", MODE_PRIVATE).edit().putString("addr", gatt.getDevice().getAddress()).apply(); } catch (Exception ignored) { }
        status("connected", "");
        pumpWrites();
    }

    private void onHit(byte[] value) {
        if (value == null || value.length == 0) return;
        final String b64 = Base64.encodeToString(value, Base64.NO_WRAP);
        js("window.__nativeBle && window.__nativeBle.onData('" + b64 + "')");
    }

    /* ------------------------------------------------------------------ */
    /* Écriture (LED de la cible), une opération à la fois                 */
    /* ------------------------------------------------------------------ */

    private void enqueueWrite(byte[] data) {
        if (!connected || writeChar == null) return;
        if (writeQueue.size() > 20) writeQueue.pollFirst();
        writeQueue.addLast(data);
        pumpWrites();
    }

    @SuppressWarnings("deprecation")
    @SuppressLint("MissingPermission")
    private void pumpWrites() {
        if (writeBusy || gatt == null || writeChar == null || writeQueue.isEmpty()) return;
        byte[] data = writeQueue.pollFirst();
        int type = (writeChar.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        writeBusy = true;
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = gatt.writeCharacteristic(writeChar, data, type) == 0;
        } else {
            writeChar.setWriteType(type);
            writeChar.setValue(data);
            ok = gatt.writeCharacteristic(writeChar);
        }
        final boolean sent = ok;
        // Sécurité : si le rappel n'arrive pas, on libère la file.
        ui.postDelayed(() -> { if (writeBusy) { writeBusy = false; pumpWrites(); } }, sent ? 250 : 60);
    }
}
