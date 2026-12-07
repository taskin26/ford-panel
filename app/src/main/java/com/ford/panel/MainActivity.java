package com.ford.panel;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.text.InputType;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import java.util.Locale;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebSettings;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * FORD Panel - TEK UYGULAMA.
 *  - Panel (ford_ekran.html) APK'nin ICINE gomulu: uygulama acilinca panel HER ZAMAN gelir.
 *  - WiFi (FORD) ile Pi'ye ulasilabiliyorsa panel Pi'den CANLI yuklenir (tum ozellikler calisir).
 *  - WiFi yoksa gomulu panel gosterilir; butona basinca komut BLUETOOTH'tan gider.
 *  - Ikisi de yoksa panel yine ekranda kalir, "baglanti yok" uyarisi verir.
 *  - Ust seritte: "WiFi ile Baglan" ve "Bluetooth ile Baglan" + durum isigi.
 */
public class MainActivity extends android.app.Activity implements BtKontrol.Dinleyici {

    // Pi'ye once ford.local (ev wifi / telefon hotspot), sonra 10.42.0.1 (FORD-AP) denenir.
    static final String[] PI_ADAYLAR = {
            "http://ford.local:8080",
            "http://10.42.0.1:8080"
    };
    private volatile String piBase = "http://ford.local:8080";
    static final String YEREL_URL = "file:///android_asset/ford_ekran.html";
    static final String FORD_SSID = "FORD";
    // 21 Kasim 2026: FORD sifresi artik koda GOMULU DEGIL. Telefonda saklanir.
    // - Panelden (yonetici sifresiyle) degistirilince panel buraya bildirir.
    // - Baglanti basarisiz olursa uygulama sifreyi sorar, kaydeder.
    // Varsayilan sadece hic kayit yokken (ilk kurulum) kullanilir.
    static final String FORD_PASS_VARSAYILAN = "fordconnect";
    static final String PREF = "ford_panel";
    static final String PREF_FORD_SIFRE = "ford_sifre";

    private WebView web;
    private TextView durum;
    private Button wifiBtn, btBtn, homeBtn;
    private BtKontrol bt;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback agGeri;

    private volatile boolean piCanli = false;   // panel su an Pi'den mi yuklu
    private volatile boolean btModu = false;     // kullanici BT sectiyse: WiFi'ye otomatik gecme

    // Android'in KENDI ses motoru (navigasyon sesi gibi) - teypin WebView'i
    // speechSynthesis sesini CIKARMIYOR, bu yuzden sesi buradan verecegiz.
    private TextToSpeech tts;
    private volatile boolean ttsHazir = false;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler ana = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        bt = new BtKontrol(this);

        web    = findViewById(R.id.web);
        durum  = findViewById(R.id.durum);
        wifiBtn= findViewById(R.id.wifiBtn);
        btBtn  = findViewById(R.id.btBtn);
        homeBtn= findViewById(R.id.homeBtn);

        kurWebView();
        wifiBtn.setOnClickListener(v -> wifiBaglan());
        btBtn.setOnClickListener(v -> btBaglan());
        homeBtn.setOnClickListener(v -> anaEkranaDon());

        // Sesli komut icin mikrofon izni (bir kereye mahsus sorulur).
        mikIzinIste();

        // Android TTS motorunu baslat (ses arac/teyp kolonundan ciksin).
        ttsBaslat();

        // Panel HEMEN (gomulu) acilir -> her zaman gorunur.
        web.loadUrl(YEREL_URL);
        durumYaz("Baglanti araniyor...");
        // Arka planda Pi'ye ulasiliyor mu diye bak; ulasiliyorsa canliya gec.
        // Ag gec oturabilir diye birkac kez tekrar dene.
        piDene(true);
        ana.postDelayed(() -> { if (!piCanli) piDene(true); }, 2500);
        ana.postDelayed(() -> { if (!piCanli) piDene(true); }, 6000);
    }

    private void kurWebView() {
        WebSettings s = web.getSettings();
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);  // panel HER acilista TAZE gelsin (eski surum takilmasin)
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        web.addJavascriptInterface(new Kopru(), "FordKopru");
        // 21 Kasim 2026: panelden "Yedeği İndir" -> dosya Android'in indirme
        // yoneticisiyle İndirilenler klasorune iner (eskiden WebView indirmeyi
        // yok sayiyordu, butona basinca hicbir sey olmuyordu).
        web.setDownloadListener((url, ua, icerik, tur, boyut) -> indir(url, icerik, tur));
        web.addJavascriptInterface(new SesKopru(), "AndroidTTS");
        web.setWebViewClient(new WebViewClient() {
            // 21 Kasim 2026: panelin "YouTube" gibi DIS baglantilari WebView'in
            // icinde aciliyordu; panel kayboluyor, ev dugmesi calismiyor,
            // uygulama acilinca yine YouTube'da kaliyordu. Artik panel disindaki
            // her adres telefonun kendi uygulamasinda/tarayicisinda acilir.
            @Override public boolean shouldOverrideUrlLoading(WebView v, android.webkit.WebResourceRequest req) {
                return disariGonder(req.getUrl() == null ? null : req.getUrl().toString());
            }
            @SuppressWarnings("deprecation")
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return disariGonder(url);
            }
            @Override public void onPageFinished(WebView v, String url) {
                // Gomulu (file://) panelde: TUM /api cagrilarini Bluetooth'a yonlendiren shim.
                if (url != null && url.startsWith("file://")) enjekteEt();
                // MP3 yukle/listele/sil araci: paneldeki MUZIK sekmesine enjekte et.
                // Hem WiFi (canli panel) hem BT (gomulu panel) icin -> her sayfada.
                enjekteMuzik();
            }
        });
        // Panel confirm()/alert()/prompt() kullaniyor ( or. "emin misiniz?" onay kutusu).
        // WebView bunlari kendiliginden gostermez -> komut sessizce iptal olur.
        // Native dialoglarla isleyelim ki onay isteyen komutlar (motor, sistem...) calissin.
        web.setWebChromeClient(new WebChromeClient() {
            // Sesli komut: panel mikrofon isteyince WebView'e izni ver.
            @Override public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    try {
                        for (String r : request.getResources()) {
                            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) {
                                request.grant(new String[]{ PermissionRequest.RESOURCE_AUDIO_CAPTURE });
                                return;
                            }
                        }
                        request.deny();
                    } catch (Exception e) { request.deny(); }
                });
            }
            @Override public boolean onJsConfirm(WebView v, String url, String mesaj, final JsResult sonuc) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(mesaj)
                        .setPositiveButton("Evet", (d, w) -> sonuc.confirm())
                        .setNegativeButton("Vazgeç", (d, w) -> sonuc.cancel())
                        .setOnCancelListener(d -> sonuc.cancel())
                        .show();
                return true;
            }
            @Override public boolean onJsAlert(WebView v, String url, String mesaj, final JsResult sonuc) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(mesaj)
                        .setPositiveButton("Tamam", (d, w) -> sonuc.confirm())
                        .setOnCancelListener(d -> sonuc.confirm())
                        .show();
                return true;
            }
            @Override public boolean onJsPrompt(WebView v, String url, String mesaj,
                                                String varsayilan, final JsPromptResult sonuc) {
                final EditText giris = new EditText(MainActivity.this);
                if (varsayilan != null) giris.setText(varsayilan);
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(mesaj)
                        .setView(giris)
                        .setPositiveButton("Tamam", (d, w) -> sonuc.confirm(giris.getText().toString()))
                        .setNegativeButton("Vazgeç", (d, w) -> sonuc.cancel())
                        .setOnCancelListener(d -> sonuc.cancel())
                        .show();
                return true;
            }
            // Dosya secici: web <input type=file accept=...> turune gore acilir.
            // MP3 icin accept="audio/*" gelir -> ses filtresi. .ino / baska dosya
            // yuklerken accept MIME degilse (or. ".ino" ya da bos) TUM dosyalar
            // gosterilir ki .ino SECILEBILSIN. (Eskiden sabit "audio/*" idi ve
            // .ino hic gorunmuyordu.)
            @Override public boolean onShowFileChooser(WebView v,
                    ValueCallback<Uri[]> geriCagri, FileChooserParams parametreler) {
                if (dosyaSecGeri != null) { dosyaSecGeri.onReceiveValue(null); }
                dosyaSecGeri = geriCagri;
                try {
                    String[] kabul = (parametreler != null)
                            ? parametreler.getAcceptTypes() : null;
                    String tip = "*/*";            // varsayilan: tum dosyalar
                    boolean mimeVar = false;
                    if (kabul != null && kabul.length >= 1 && kabul[0] != null
                            && kabul[0].contains("/")) {   // gercek MIME (audio/*)
                        tip = kabul[0].trim();
                        mimeVar = true;
                    }
                    Intent niyet = new Intent(Intent.ACTION_GET_CONTENT);
                    niyet.addCategory(Intent.CATEGORY_OPENABLE);
                    niyet.setType(tip);
                    if (mimeVar) niyet.putExtra(Intent.EXTRA_MIME_TYPES, kabul);
                    niyet.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);  // COKLU secim
                    startActivityForResult(
                            Intent.createChooser(niyet, "Dosya seç"), DOSYA_SEC_KODU);
                } catch (Exception e) {
                    dosyaSecGeri = null;
                    durumYaz("Dosya secici acilamadi");
                    return false;
                }
                return true;
            }
        });
    }

    // ---- Dosya secici (MP3 yukleme) ----
    private static final int DOSYA_SEC_KODU = 4711;
    private ValueCallback<Uri[]> dosyaSecGeri;

    @Override protected void onActivityResult(int kod, int sonucKodu, Intent veri) {
        super.onActivityResult(kod, sonucKodu, veri);
        if (kod == DOSYA_SEC_KODU) {
            if (dosyaSecGeri == null) return;
            Uri[] sonuc = null;
            if (sonucKodu == RESULT_OK && veri != null) {
                if (veri.getClipData() != null) {           // COKLU secim
                    int n = veri.getClipData().getItemCount();
                    sonuc = new Uri[n];
                    for (int i = 0; i < n; i++)
                        sonuc[i] = veri.getClipData().getItemAt(i).getUri();
                } else if (veri.getData() != null) {         // tek dosya
                    sonuc = new Uri[]{ veri.getData() };
                }
            }
            dosyaSecGeri.onReceiveValue(sonuc);   // null ise iptal edilmis sayilir
            dosyaSecGeri = null;
        }
    }

    /**
     * Gomulu panelde HER '/api/' cagrisini (GET/POST + govde) Bluetooth uzerinden Pi'ye tasir.
     * Boylece BT modunda panelin TAMAMI calisir: komut, durum, muzik, medya, ayarlar...
     * (Muzik SESI Pi'den/arac hoparloru'nden cikar; buradan yalnizca kontrol gider.)
     */
    private void enjekteEt() {
        String js =
            "(function(){if(window.__fordShim)return;window.__fordShim=1;var of=window.fetch;" +
            "window.fetch=function(u,o){try{" +
            "var url=(typeof u==='string')?u:(u&&u.url)||'';" +
            "if(url.indexOf('/api/')>=0){" +
            "var yol=url.substring(url.indexOf('/api/'));" +
            "var m=((o&&o.method)||'GET').toUpperCase();" +
            "var body=(o&&o.body!=null)?String(o.body):'';" +
            "var r=FordKopru.btIstek(m,yol,body);" +
            "var st=200,bd='{}';" +
            "if(r){var p=r.indexOf('\\u0001');if(p>=0){st=parseInt(r.substring(0,p))||200;bd=r.substring(p+1);}else{bd=r;}}" +
            "else{st=200;bd='{}';}" +   /* baglanti yoksa SESSIZCE bos don - 'Bluetooth yok' mesajini her yere sizdirma */
            "return Promise.resolve(new Response(bd,{status:st,headers:{'Content-Type':'application/json'}}));" +
            "}}catch(e){}" +
            "return of.apply(this,arguments);};})();";
        web.evaluateJavascript(js, null);
    }

    /** Panelden gelen indirmeyi (yedek .tar.gz) indirme yoneticisine verir.
     *  Android 10+ : İndirilenler klasorune, bildirimli.
     *  Daha eski   : depolama izni gerekmesin diye tarayiciya devredilir. */
    private void indir(String url, String icerik, String tur) {
        String ad = android.webkit.URLUtil.guessFileName(url, icerik, tur);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                android.app.DownloadManager.Request r =
                        new android.app.DownloadManager.Request(Uri.parse(url));
                r.setTitle(ad);
                r.setDescription("FORD yedeği indiriliyor");
                r.setMimeType(tur);
                r.setNotificationVisibility(
                        android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalPublicDir(
                        android.os.Environment.DIRECTORY_DOWNLOADS, ad);
                android.app.DownloadManager dm =
                        (android.app.DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                dm.enqueue(r);
                Toast.makeText(this, "İndiriliyor: " + ad, Toast.LENGTH_LONG).show();
                return;
            } catch (Exception e) { /* tarayiciya dus */ }
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            durumYaz("İndirme başlatılamadı");
        }
    }

    /** MP3 yukle/listele/sil aracini (assets/mp3_arac.js) panele enjekte eder. */
    private String mp3AracJs = null;
    private void enjekteMuzik() {
        if (mp3AracJs == null) mp3AracJs = assetOku("mp3_arac.js");
        if (mp3AracJs != null && !mp3AracJs.isEmpty()) web.evaluateJavascript(mp3AracJs, null);
    }

    /** assets/ altindaki bir metin dosyasini okur (yoksa null). */
    private String assetOku(String ad) {
        try (java.io.InputStream is = getAssets().open(ad);
             java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream()) {
            byte[] tmp = new byte[8192]; int n;
            while ((n = is.read(tmp)) > 0) bo.write(tmp, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Exception e) { return null; }
    }

    // ---- Android TTS (konusma) ----
    /** Motoru baslatir, Turkce dili yukler. Teyp Google/baska TTS motoru kullanir. */
    private void ttsBaslat() {
        try {
            tts = new TextToSpeech(getApplicationContext(), status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    int r = TextToSpeech.LANG_MISSING_DATA;
                    try { r = tts.setLanguage(new Locale("tr", "TR")); } catch (Exception ignored) {}
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        // Turkce ses verisi yoksa yine de konussun (varsayilan dil).
                        try { tts.setLanguage(Locale.getDefault()); } catch (Exception ignored) {}
                    }
                    try { tts.setSpeechRate(1.0f); } catch (Exception ignored) {}
                    ttsHazir = true;
                }
            });
        } catch (Exception e) { ttsHazir = false; }
    }

    /** JS'ten cagrilir: panel sesli yanit vermek isteyince buraya gelir -> arac kolonu. */
    private class SesKopru {
        @JavascriptInterface public boolean konus(String metin) {
            if (!ttsHazir || tts == null || metin == null || metin.trim().isEmpty()) return false;
            try {
                // QUEUE_FLUSH: yeni cumle gelince eskiyi kes (us uste binmesin).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    tts.speak(metin, TextToSpeech.QUEUE_FLUSH, null, "ford" + System.currentTimeMillis());
                } else {
                    tts.speak(metin, TextToSpeech.QUEUE_FLUSH, null);
                }
                return true;
            } catch (Exception e) { return false; }
        }
        /** Panel, native ses motoru var mi diye kontrol eder. */
        @JavascriptInterface public boolean hazirMi() { return ttsHazir; }
    }

    /** JS'ten cagrilir: paneldeki HER /api istegi bu kopru uzerinden Bluetooth'a gider. */
    private class Kopru {
        /** Panel FORD agi sifresini degistirince/gosterince bunu cagirir:
         *  uygulama yeni sifreyi saklar, bir sonraki baglantida kullanir. */
        @JavascriptInterface public boolean fordSifreKaydet(String s) {
            return fordSifreYaz(s);
        }

        /** Bu telefonun SABIT kimligi. Panel her istege X-Ford-Dev olarak
         *  ekler. Tarayici localStorage'i adrese bagli (ford.local, 10.42.0.1,
         *  hotspot IP'si her biri ayri) oldugu icin eskiden her baglantida
         *  yeni bir "Panel-XXXX" kullanicisi aciliyordu. Bu kimlik uygulamada
         *  saklanir, adres ne olursa olsun hep ayni kalir. */
        @JavascriptInterface public String cihazKimlik() {
            return cihazKimlikAl();
        }

        // method (GET/POST...), yol (/api/...), govde (istek body; GET'te bos).
        // Doner: "statuskodu\u0001yanitgovdesi" (shim ayristirir), bagli degilse null.
        @JavascriptInterface public String btIstek(String method, String yol, String govde) {
            if (bt == null || !bt.bagliMi() || yol == null) return null;
            if (method == null || method.isEmpty()) method = "GET";
            String c = bt.istek(method, yol, govde);
            if (c == null) ana.post(() -> durumYaz("Bluetooth bagli degil / yanit yok"));
            return c;
        }
    }

    /** Pi'ye HTTP ile ulasilabiliyor mu? Ulasiliyorsa paneli Pi'den canli yukle. */
    private volatile boolean taraniyor = false;

    private void piDene(final boolean sessiz) {
        if (taraniyor) return;
        taraniyor = true;
        new Thread(() -> {
            // 1) Hizli adaylar: ford.local (ev wifi) ve 10.42.0.1 (FORD-AP)
            String base = ilkCevapVeren();
            // 2) Bulamazsa: bulundugun agi tara, paneli yaniti vereni bul
            //    (telefon hotspot gibi degisken IP'lerde de calisir)
            if (base == null) base = agiTara();
            final String b = base;
            ana.post(() -> {
                taraniyor = false;
                if (btModu) return;   // kullanici BT sardi -> WiFi'ye GECME, BT'yi ezme
                if (b != null) {
                    piBase = b;
                    if (!piCanli) {
                        piCanli = true;
                        web.loadUrl(b + "/");   // CANLI panel - her sey calisir
                    }
                    durumYaz("● Bagli");
                } else if (!sessiz) {
                    durumYaz("Araca ulasilamadi");
                }
            });
        }, "pi-tara").start();
    }

    /** Verilen adres panelin /api/durum'unu dondurebiliyor mu? */
    private boolean ulasiliyor(String base, int zaman) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/api/durum").openConnection();
            c.setConnectTimeout(zaman);
            c.setReadTimeout(zaman);
            c.setRequestMethod("GET");
            int kod = c.getResponseCode();
            return kod >= 200 && kod < 500;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private String ilkCevapVeren() {
        for (String aday : PI_ADAYLAR) {
            if (ulasiliyor(aday, 1500)) return aday;
        }
        return null;
    }

    /** Telefonun bagli oldugu her /24 agini tarar, paneli yaniti vereni bulur. */
    private String agiTara() {
        for (String onek : yerelOnekler()) {
            String bulunan = onekTara(onek);
            if (bulunan != null) return bulunan;
        }
        return null;
    }

    private java.util.List<String> yerelOnekler() {
        java.util.List<String> l = new java.util.ArrayList<>();
        try {
            for (java.net.NetworkInterface ni :
                    java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    java.net.InetAddress a = ia.getAddress();
                    if (a instanceof java.net.Inet4Address) {
                        String ip = a.getHostAddress();
                        int p = ip.lastIndexOf('.');
                        if (p > 0) {
                            String onek = ip.substring(0, p);
                            if (!l.contains(onek)) l.add(onek);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return l;
    }

    private String onekTara(final String onek) {
        final java.util.concurrent.atomic.AtomicReference<String> sonuc =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        java.util.concurrent.ExecutorService havuz =
                java.util.concurrent.Executors.newFixedThreadPool(40);
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(254);
        for (int i = 1; i <= 254; i++) {
            final String ip = onek + "." + i;
            havuz.execute(() -> {
                if (sonuc.get() == null) {
                    String base = "http://" + ip + ":8080";
                    if (ulasiliyor(base, 350)) sonuc.compareAndSet(null, base);
                }
                latch.countDown();
            });
        }
        try { latch.await(8, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception ignored) {}
        havuz.shutdownNow();
        return sonuc.get();
    }

    // ---- FORD agi sifresi (telefonda saklanir) ----
    private String fordSifre() {
        try {
            return getSharedPreferences(PREF, MODE_PRIVATE)
                    .getString(PREF_FORD_SIFRE, FORD_PASS_VARSAYILAN);
        } catch (Exception e) { return FORD_PASS_VARSAYILAN; }
    }

    private static boolean sifreGecerli(String s) {
        if (s == null || s.length() < 8 || s.length() > 63) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 || c > 126) return false;
        }
        return true;
    }

    private static final String PREF_CIHAZ = "cihaz_kimlik";

    private String cihazKimlikAl() {
        try {
            SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
            String k = sp.getString(PREF_CIHAZ, "");
            if (k == null || k.length() < 8) {
                k = java.util.UUID.randomUUID().toString()
                        .replace("-", "").substring(0, 16).toUpperCase(Locale.ROOT);
                sp.edit().putString(PREF_CIHAZ, k).apply();
            }
            return "A" + k;
        } catch (Exception e) { return ""; }
    }

    private boolean fordSifreYaz(String s) {
        if (!sifreGecerli(s)) return false;
        try {
            getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putString(PREF_FORD_SIFRE, s).apply();
            return true;
        } catch (Exception e) { return false; }
    }

    /** Baglanti basarisiz olunca: "FORD agi sifresi degismis olabilir" diye sorar. */
    private boolean sifreSoruldu = false;
    private void fordSifreSor() {
        if (sifreSoruldu || isFinishing()) return;
        sifreSoruldu = true;
        final EditText giris = new EditText(this);
        giris.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        giris.setHint("FORD ağı şifresi");
        new AlertDialog.Builder(this)
                .setTitle("FORD ağına bağlanılamadı")
                .setMessage("Şifre değişmiş olabilir. FORD ağının şifresini gir.")
                .setView(giris)
                .setPositiveButton("Kaydet ve bağlan", (d, w) -> {
                    sifreSoruldu = false;
                    String y = giris.getText().toString();
                    if (fordSifreYaz(y)) wifiBaglan();
                    else durumYaz("Şifre en az 8 karakter olmalı (Türkçe harf olmadan)");
                })
                .setNegativeButton("Vazgeç", (d, w) -> sifreSoruldu = false)
                .setOnCancelListener(d -> sifreSoruldu = false)
                .show();
    }

    // ---- WiFi (FORD agi) baglanti ----
    private void wifiBaglan() {
        btModu = false;   // kullanici WiFi'yi sardi -> BT kilidini birak
        durumYaz("FORD agina baglaniliyor...");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiNetworkSpecifier spec = new WifiNetworkSpecifier.Builder()
                    .setSsid(FORD_SSID).setWpa2Passphrase(fordSifre()).build();
            NetworkRequest istek = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(spec).build();
            if (agGeri != null) { try { cm.unregisterNetworkCallback(agGeri); } catch (Exception ignored) {} }
            agGeri = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    cm.bindProcessToNetwork(network);
                    ana.post(() -> { Toast.makeText(MainActivity.this, "FORD'a baglandi", Toast.LENGTH_SHORT).show();
                                     piDene(false); });
                }
                @Override public void onUnavailable() {
                    ana.post(() -> {
                        durumYaz("FORD'a baglanilamadi - tekrar dene");
                        fordSifreSor();   // sifre degismis olabilir
                    });
                }
            };
            cm.requestNetwork(istek, agGeri);
        } else {
            durumYaz("WiFi ayarlarindan FORD agina baglan");
            try { startActivity(new android.content.Intent(
                    android.provider.Settings.ACTION_WIFI_SETTINGS)); } catch (Exception ignored) {}
        }
    }

    // ---- Bluetooth baglanti ----
    private void btBaglan() {
        if (!btIzinVar()) { btIzinIste(); return; }
        btModu = true;   // kullanici BT sardi -> arka plandan donunce WiFi'ye otomatik gecme
        // Komutlarin BT'ye gitmesi icin gomulu panele gec (koprü orada aktif).
        if (piCanli) { piCanli = false; web.loadUrl(YEREL_URL); }
        durumYaz("Bluetooth baglaniliyor...");
        bt.baglan();
    }

    @Override public void durum(String mesaj, boolean bagli) { durumYaz((bagli ? "BT: " : "") + mesaj); }
    @Override public void cevap(String satir) { Toast.makeText(this, satir, Toast.LENGTH_SHORT).show(); }

    private void durumYaz(String m) { if (durum != null) durum.setText(m); }

    // ---- izinler ----
    private static final int IZIN_BT = 42;
    private static final int IZIN_MIK = 43;
    private void mikIzinIste() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                       != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{ Manifest.permission.RECORD_AUDIO }, IZIN_MIK);
            }
        } catch (Exception e) { /* yoksay */ }
    }
    private boolean btIzinVar() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }
    private void btIzinIste() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN}, IZIN_BT);
    }
    @Override public void onRequestPermissionsResult(int kod, String[] izinler, int[] sonuc) {
        super.onRequestPermissionsResult(kod, izinler, sonuc);
        if (kod == IZIN_BT && sonuc.length > 0 && sonuc[0] == PackageManager.PERMISSION_GRANTED) btBaglan();
        else if (kod == IZIN_BT) durumYaz("Bluetooth izni verilmedi");
    }

    @Override protected void onResume() {
        super.onResume(); tamEkran();
        paneleGeriDon();   // panel disinda kaldiysa geri getir
        // BT modundaysak arka plandan donunce WiFi'ye GECME (baglanti sabit kalsin).
        if (!piCanli && !btModu) piDene(true);
    }

    private void tamEkran() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    /** Paneldeki acik ekrani (muzik/medya/nav/ayarlar) kapatip ana ekrana dondurur. */
    /** Panelin kendi adresi mi? (gomulu file://, Pi'nin adresi, ford.local, 10.42.0.1) */
    private boolean panelAdresi(String url) {
        if (url == null) return true;
        if (url.startsWith("file://") || url.startsWith("about:")
                || url.startsWith("javascript:") || url.startsWith("blob:")
                || url.startsWith("data:")) return true;
        try {
            Uri u = Uri.parse(url);
            String h = u.getHost();
            if (h == null) return true;
            if (h.equals("ford.local") || h.equals("10.42.0.1")) return true;
            String pb = Uri.parse(piBase).getHost();
            if (pb != null && h.equals(pb)) return true;
            // Yerel ag (hotspot IP'si degisebilir) ve 8080 portu = Pi paneli
            if (u.getPort() == 8080 || u.getPort() == 8000) return true;
        } catch (Exception ignored) {}
        return false;
    }

    /** Panel disi adres -> telefonun uygulamasinda ac, WebView'de KALMA. */
    private boolean disariGonder(String url) {
        if (panelAdresi(url)) return false;          // panel: WebView'de ac
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            ana.post(() -> durumYaz("Bu baglanti acilamadi"));
        }
        return true;                                  // WebView'de ACMA
    }

    /** WebView panel disinda bir yerde kaldiysa (eski surumden) panele geri don. */
    private void paneleGeriDon() {
        if (web == null) return;
        String su = web.getUrl();
        if (su != null && !panelAdresi(su)) {
            web.loadUrl(piCanli ? piBase + "/" : YEREL_URL);
        }
    }

    private void anaEkranaDon() {
        if (web != null && web.getUrl() != null && !panelAdresi(web.getUrl())) {
            paneleGeriDon();
            return;
        }
        if (web != null) web.evaluateJavascript(
                "(function(){try{if(window.goHome){goHome();return 'ok';}" +
                "var o=document.querySelector('.app-overlay.open');" +
                "if(o){o.classList.remove('open');return 'ok';}}catch(e){}return 'yok';})();", null);
    }

    @Override public void onBackPressed() {
        if (web == null) { super.onBackPressed(); return; }
        if (web.getUrl() != null && !panelAdresi(web.getUrl())) { paneleGeriDon(); return; }
        // Panelde bir alt ekran acıksa once onu kapat (uygulamadan cikma).
        web.evaluateJavascript(
                "(function(){try{var o=document.querySelector('.app-overlay.open');" +
                "if(o){if(window.goHome){goHome();}else{o.classList.remove('open');}return 'kapandi';}}" +
                "catch(e){}return 'ana';})();",
                deger -> {
                    if (deger != null && deger.contains("ana")) {
                        // Zaten ana ekran: uygulamayi kapatmak yerine arka plana al.
                        moveTaskToBack(true);
                    }
                });
    }

    @Override protected void onDestroy() {
        if (agGeri != null) { try { cm.unregisterNetworkCallback(agGeri); } catch (Exception ignored) {} }
        try { cm.bindProcessToNetwork(null); } catch (Exception ignored) {}
        if (bt != null) bt.kapat();
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {} }
        super.onDestroy();
    }
}
