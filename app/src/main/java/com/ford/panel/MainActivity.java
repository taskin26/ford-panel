package com.ford.panel;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.speech.RecognizerIntent;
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
import android.speech.RecognitionListener;
import android.speech.SpeechRecognizer;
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

import java.util.ArrayList;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import android.app.ProgressDialog;
import android.content.pm.PackageInfo;
import androidx.core.content.FileProvider;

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
    static final String FORD_PASS = "fordconnect";

    private WebView web;
    private TextView durum;
    private Button wifiBtn, btBtn, homeBtn;
    private BtKontrol bt;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback agGeri;

    private volatile boolean piCanli = false;   // panel su an Pi'den mi yuklu
    private volatile boolean btModu = false;     // kullanici BT sectiyse: WiFi'ye otomatik gecme
    static final int SPEECH_REQUEST = 7777;
    static final String NTFY_KONU = "ford_telsiz_6897863910";

    // --- OTOMATIK GUNCELLEME (GitHub Releases) ---
    static final String GITHUB_API = "https://api.github.com/repos/taskin26/ford-panel/releases/latest";
    static final String GITHUB_APK = "https://github.com/taskin26/ford-panel/releases/latest/download/ford-panel.apk";

    // Android'in KENDI ses motoru (navigasyon sesi gibi) - teypin WebView'i
    // speechSynthesis sesini CIKARMIYOR, bu yuzden sesi buradan verecegiz.
    private TextToSpeech tts;
    private volatile boolean ttsHazir = false;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler ana = new Handler(Looper.getMainLooper());
    private SpeechRecognizer sr;
    private volatile boolean srDinliyor = false;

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

        // Guncelleme kontrolu HEMEN yap (FORD agina bind olmadan, internet varken)
        guncellemeDenetle();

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
        web.addJavascriptInterface(new SesKopru(), "AndroidTTS");
        web.setWebViewClient(new WebViewClient() {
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
        // sesli mesaj artik SpeechRecognizer ile yapiliyor (ayri activity yok)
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
        // method (GET/POST...), yol (/api/...), govde (istek body; GET'te bos).
        // Doner: "statuskodu\u0001yanitgovdesi" (shim ayristirir), bagli degilse null.
        @JavascriptInterface public String btIstek(String method, String yol, String govde) {
            if (bt == null || !bt.bagliMi() || yol == null) return null;
            if (method == null || method.isEmpty()) method = "GET";
            String c = bt.istek(method, yol, govde);
            if (c == null) ana.post(() -> durumYaz("Bluetooth bagli degil / yanit yok"));
            return c;
        }
        /** Panel 🎤 basili tutunca dinlemeye baslar. */
        @JavascriptInterface public void sesliBasla() {
            ana.post(() -> {
                if (srDinliyor) return;
                try {
                    if (sr == null) sr = SpeechRecognizer.createSpeechRecognizer(MainActivity.this);
                    sr.setRecognitionListener(new RecognitionListener() {
                        public void onResults(android.os.Bundle b) {
                            srDinliyor = false;
                            ArrayList<String> s = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                            if (s != null && !s.isEmpty()) {
                                String metin = s.get(0);
                                // ntfy'ye gonder
                                exec.execute(() -> {
                                    try {
                                        HttpURLConnection c = (HttpURLConnection)
                                            new URL("https://ntfy.sh/" + NTFY_KONU).openConnection();
                                        c.setRequestMethod("POST"); c.setDoOutput(true);
                                        c.setConnectTimeout(5000); c.setReadTimeout(5000);
                                        OutputStream os = c.getOutputStream();
                                        os.write(metin.getBytes("UTF-8")); os.flush(); os.close();
                                        c.getResponseCode(); c.disconnect();
                                    } catch (Exception e) {}
                                });
                                // Pi'ye de gonder
                                exec.execute(() -> {
                                    try {
                                        HttpURLConnection c = (HttpURLConnection)
                                            new URL(piBase + "/api/mesaj").openConnection();
                                        c.setRequestMethod("POST"); c.setDoOutput(true);
                                        c.setConnectTimeout(2000); c.setReadTimeout(2000);
                                        c.setRequestProperty("Content-Type", "application/json");
                                        String j = "{\"metin\":\"" + metin.replace("\"","\\\"") + "\"}";
                                        OutputStream os = c.getOutputStream();
                                        os.write(j.getBytes("UTF-8")); os.flush(); os.close();
                                        c.getResponseCode(); c.disconnect();
                                    } catch (Exception e) {}
                                });
                                ana.post(() -> {
                                    Toast.makeText(MainActivity.this, "Gonderildi: " + metin, Toast.LENGTH_SHORT).show();
                                    web.evaluateJavascript("(function(){var d=document.getElementById('istTelsizDurum');" +
                                        "var m=document.getElementById('istTelsizMetin');" +
                                        "if(d){d.textContent='Gonderildi!';d.style.color='#00cc66';}" +
                                        "if(m)m.textContent='" + metin.replace("'","\\'") + "';" +
                                        "setTimeout(function(){if(d){d.textContent='Basili tut ve konus';d.style.color='#8eafc0';}},3000);" +
                                        "})();", null);
                                });
                            }
                        }
                        public void onError(int e) { srDinliyor = false; ana.post(() -> web.evaluateJavascript(
                            "(function(){var d=document.getElementById('istTelsizDurum');if(d){d.textContent='Tekrar deneyin';d.style.color='#ff3333';" +
                            "setTimeout(function(){d.textContent='Basili tut ve konus';d.style.color='#8eafc0';},2000);}})();", null)); }
                        public void onReadyForSpeech(android.os.Bundle b) {}
                        public void onBeginningOfSpeech() {}
                        public void onRmsChanged(float v) {}
                        public void onBufferReceived(byte[] buf) {}
                        public void onEndOfSpeech() { srDinliyor = false; ana.post(() -> web.evaluateJavascript(
                            "(function(){var d=document.getElementById('istTelsizDurum');if(d){d.textContent='Gonderiliyor...';d.style.color='var(--acc)';}"+
                            "var b=document.getElementById('istTelsizBtn');if(b){b.style.background='var(--surf)';b.style.color='var(--acc)';b.style.borderColor='var(--acc)';}})();", null)); }
                        public void onPartialResults(android.os.Bundle b) {
                            ArrayList<String> p = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                            if (p != null && !p.isEmpty()) {
                                String t = p.get(0);
                                ana.post(() -> web.evaluateJavascript("(function(){var m=document.getElementById('istTelsizMetin');if(m)m.textContent='" + t.replace("'","\\'") + "';})();", null));
                            }
                        }
                        public void onEvent(int t, android.os.Bundle b) {}
                    });
                    Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR");
                    i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
                    sr.startListening(i);
                    srDinliyor = true;
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Mikrofon hatasi", Toast.LENGTH_SHORT).show();
                }
            });
        }
        /** Panel 🎤 birakilinca dinlemeyi durdurur. */
        @JavascriptInterface public void sesliBitir() {
            ana.post(() -> {
                if (sr != null && srDinliyor) {
                    try { sr.stopListening(); } catch (Exception e) {}
                }
                srDinliyor = false;
            });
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

    // ---- WiFi (FORD agi) baglanti ----
    private void wifiBaglan() {
        btModu = false;   // kullanici WiFi'yi sardi -> BT kilidini birak
        durumYaz("FORD agina baglaniliyor...");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiNetworkSpecifier spec = new WifiNetworkSpecifier.Builder()
                    .setSsid(FORD_SSID).setWpa2Passphrase(FORD_PASS).build();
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
                    ana.post(() -> durumYaz("FORD'a baglanilamadi - tekrar dene"));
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
    private void anaEkranaDon() {
        if (web != null) web.evaluateJavascript(
                "(function(){try{if(window.goHome){goHome();return 'ok';}" +
                "var o=document.querySelector('.app-overlay.open');" +
                "if(o){o.classList.remove('open');return 'ok';}}catch(e){}return 'yok';})();", null);
    }

    @Override public void onBackPressed() {
        if (web == null) { super.onBackPressed(); return; }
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

    // ===== OTOMATIK GUNCELLEME =====

    /** GitHub Releases'ten son surumu kontrol eder.
     *  FORD agina bindProcessToNetwork ile baglanilmissa internet yok demektir.
     *  Gecici olarak bind kaldirilir, kontrol yapilir, sonra geri konur.
     */
    private void guncellemeDenetle() {
        exec.execute(() -> {
            // FORD agina bind edilmisse gecici olarak kaldir (internete erisim icin)
            final Network[] eskiAg = {null};
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    eskiAg[0] = cm.getBoundNetworkForProcess();
                    if (eskiAg[0] != null) {
                        cm.bindProcessToNetwork(null);
                    }
                }
            } catch (Exception ignored) {}
            try {
                URL url = new URL(GITHUB_API);
                HttpURLConnection con = (HttpURLConnection) url.openConnection();
                con.setRequestProperty("Accept", "application/vnd.github.v3+json");
                con.setConnectTimeout(8000);
                con.setReadTimeout(8000);
                if (con.getResponseCode() != 200) return;

                BufferedReader br = new BufferedReader(new InputStreamReader(con.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String satir;
                while ((satir = br.readLine()) != null) sb.append(satir);
                br.close();
                con.disconnect();

                String json = sb.toString();
                // tag_name'den version code'u cek: "v5" -> 5
                String tag = jsonDeger(json, "tag_name");
                String surum = jsonDeger(json, "name");
                if (tag == null) return;

                int uzakKod;
                try {
                    uzakKod = Integer.parseInt(tag.replaceAll("[^0-9]", ""));
                } catch (NumberFormatException e) { return; }

                int mevcutKod = 0;
                try {
                    PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                    mevcutKod = pi.versionCode;
                } catch (Exception e) { return; }

                if (uzakKod > mevcutKod) {
                    String mesaj = (surum != null && !surum.isEmpty())
                            ? "Yeni sürüm var: " + surum
                            : "Yeni sürüm var (v" + uzakKod + ")";
                    ana.post(() -> guncellemeDialogu(mesaj));
                }
            } catch (Exception ignored) { }
            finally {
                // FORD agini geri bagla
                try {
                    if (eskiAg[0] != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        cm.bindProcessToNetwork(eskiAg[0]);
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    /** Kullaniciya guncelleme dialogu gosterir. */
    private void guncellemeDialogu(String mesaj) {
        new AlertDialog.Builder(this)
                .setTitle("Güncelleme")
                .setMessage(mesaj)
                .setPositiveButton("Güncelle", (d, w) -> guncelleIndir())
                .setNegativeButton("Sonra", null)
                .show();
    }

    /** APK'yi GitHub'dan indirip kurar. */
    private void guncelleIndir() {
        ProgressDialog pd = new ProgressDialog(this);
        pd.setMessage("Güncelleme indiriliyor...");
        pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        pd.setCancelable(false);
        pd.show();

        exec.execute(() -> {
            // FORD agina bind edilmisse gecici olarak kaldir
            final Network[] eskiAg2 = {null};
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    eskiAg2[0] = cm.getBoundNetworkForProcess();
                    if (eskiAg2[0] != null) cm.bindProcessToNetwork(null);
                }
            } catch (Exception ignored) {}

            File dosya = new File(getExternalFilesDir(null), "ford-panel-update.apk");
            try {
                URL url = new URL(GITHUB_APK);
                HttpURLConnection con = (HttpURLConnection) url.openConnection();
                con.setConnectTimeout(15000);
                con.setReadTimeout(30000);
                con.setInstanceFollowRedirects(true);
                con.connect();

                int toplam = con.getContentLength();
                if (toplam > 0) ana.post(() -> pd.setMax(toplam));

                InputStream is = con.getInputStream();
                FileOutputStream fos = new FileOutputStream(dosya);
                byte[] buf = new byte[8192];
                int okunan, indirilen = 0;
                while ((okunan = is.read(buf)) != -1) {
                    fos.write(buf, 0, okunan);
                    indirilen += okunan;
                    int ilerleme = indirilen;
                    ana.post(() -> pd.setProgress(ilerleme));
                }
                fos.close();
                is.close();
                con.disconnect();

                ana.post(() -> {
                    pd.dismiss();
                    apkKur(dosya);
                });
            } catch (Exception e) {
                ana.post(() -> {
                    pd.dismiss();
                    Toast.makeText(this, "Güncelleme indirilemedi: " + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                });
            } finally {
                // FORD agini geri bagla
                try {
                    if (eskiAg2[0] != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        cm.bindProcessToNetwork(eskiAg2[0]);
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    /** Indirilen APK'yi kurar. */
    private void apkKur(File dosya) {
        try {
            Uri uri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                uri = FileProvider.getUriForFile(this,
                        getPackageName() + ".fileprovider", dosya);
            } else {
                uri = Uri.fromFile(dosya);
            }
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Kurulum başlatılamadı: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Basit JSON deger okuyucu (kutuphane bagimliligi olmasin). */
    private static String jsonDeger(String json, String anahtar) {
        String ara = "\"" + anahtar + "\"";
        int i = json.indexOf(ara);
        if (i < 0) return null;
        i = json.indexOf(":", i + ara.length());
        if (i < 0) return null;
        i++;
        while (i < json.length() && json.charAt(i) == ' ') i++;
        if (i >= json.length()) return null;
        if (json.charAt(i) == '"') {
            int bas = i + 1;
            int son = json.indexOf('"', bas);
            return (son > bas) ? json.substring(bas, son) : null;
        }
        int bas = i;
        int son = i;
        while (son < json.length() && json.charAt(son) != ',' && json.charAt(son) != '}') son++;
        return json.substring(bas, son).trim();
    }

    @Override protected void onDestroy() {
        if (agGeri != null) { try { cm.unregisterNetworkCallback(agGeri); } catch (Exception ignored) {} }
        try { cm.bindProcessToNetwork(null); } catch (Exception ignored) {}
        if (bt != null) bt.kapat();
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {} }
        super.onDestroy();
    }
}
