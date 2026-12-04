package fr.aymeric.sillon;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.FileProvider;

import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Écran unique de l'appli : une WebView (mini navigateur) qui affiche assets/index.html.
 * La classe interne Bridge (le « pont ») expose au JavaScript les fonctions natives :
 * scanner un code-barres, lire du texte sur une photo (OCR) et appeler l'API Discogs.
 */
public class MainActivity extends Activity {
    private static final int REQ_PHOTO = 1;   // code de requête : photo prise avec l'appareil
    private static final int REQ_PICK = 2;    // code de requête : image choisie dans la galerie

    private WebView web;
    private Uri photoUri;                      // où l'appli Photo doit enregistrer l'image
    private final ExecutorService pool = Executors.newFixedThreadPool(3); // threads pour le réseau
    private final Handler main = new Handler(Looper.getMainLooper());     // pour revenir au thread principal

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null && state.getString("photoUri") != null) photoUri = Uri.parse(state.getString("photoUri"));
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true); // active localStorage (sauvegarde du jeton et de la collection)
        web.addJavascriptInterface(new Bridge(), "Android"); // accessible en JS via window.Android
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme())) return false;
                openExternal(u.toString()); // les liens web s'ouvrent dans le vrai navigateur
                return true;
            }
        });
        setContentView(web);
        if (state != null) web.restoreState(state);
        else web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
        if (photoUri != null) out.putString("photoUri", photoUri.toString());
    }

    @Override
    public void onBackPressed() {
        // On demande d'abord au JavaScript s'il peut revenir en arrière (ex : fiche disque -> résultats)
        web.evaluateJavascript("window.goBack ? goBack() : 0", r -> { if (!"1".equals(r)) finish(); });
    }

    /** Appelle une fonction JavaScript globale avec des arguments déjà encodés. */
    private void js(String fn, String... args) {
        String call = fn + "(" + String.join(",", args) + ")";
        main.post(() -> web.evaluateJavascript("window." + fn + " && " + call, null));
    }

    private void openExternal(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) {}
    }

    // ---------- Résultat de l'appli Photo / de la galerie ----------
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK) { js("onText", "null"); return; }
        Uri uri = (req == REQ_PHOTO) ? photoUri : (data != null ? data.getData() : null);
        if (uri == null) { js("onText", "null"); return; }
        recognize(uri);
    }

    /** OCR : lit tout le texte de l'image et renvoie la liste des lignes au JavaScript. */
    private void recognize(Uri uri) {
        try {
            InputImage img = InputImage.fromFilePath(this, uri); // gère aussi la rotation de la photo
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                .process(img)
                .addOnSuccessListener(t -> {
                    JSONArray lines = new JSONArray();
                    for (Text.TextBlock b : t.getTextBlocks())
                        for (Text.Line l : b.getLines()) lines.put(l.getText());
                    js("onText", JSONObject.quote(lines.toString()));
                })
                .addOnFailureListener(e -> js("onScanError", JSONObject.quote("Lecture impossible : " + e.getMessage())));
        } catch (Exception e) {
            js("onScanError", JSONObject.quote("Image illisible : " + e.getMessage()));
        }
    }

    /** Tout ce qui est marqué @JavascriptInterface peut être appelé depuis le JS : Android.nomDeLaMethode() */
    private class Bridge {

        @JavascriptInterface
        public void scanBarcode() {
            main.post(() -> {
                GmsBarcodeScannerOptions opts = new GmsBarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_EAN_13, Barcode.FORMAT_UPC_A,
                                       Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_E)
                    .enableAutoZoom()
                    .build();
                GmsBarcodeScanner scanner = GmsBarcodeScanning.getClient(MainActivity.this, opts);
                scanner.startScan()
                    .addOnSuccessListener(b -> js("onBarcode", JSONObject.quote(b.getRawValue() == null ? "" : b.getRawValue())))
                    .addOnCanceledListener(() -> js("onBarcode", "\"\""))
                    .addOnFailureListener(e -> js("onScanError", JSONObject.quote("Scanner indisponible : " + e.getMessage())));
            });
        }

        @JavascriptInterface
        public void photoText() {
            main.post(() -> {
                try {
                    File dir = new File(getCacheDir(), "photos");
                    dir.mkdirs();
                    File f = new File(dir, "scan.jpg");
                    photoUri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f);
                    Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                    i.putExtra(MediaStore.EXTRA_OUTPUT, photoUri);
                    i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivityForResult(i, REQ_PHOTO);
                } catch (ActivityNotFoundException e) {
                    js("onScanError", JSONObject.quote("Aucune appli appareil photo trouvée"));
                }
            });
        }

        @JavascriptInterface
        public void pickText() {
            main.post(() -> {
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.setType("image/*");
                try { startActivityForResult(i, REQ_PICK); }
                catch (ActivityNotFoundException e) { js("onScanError", JSONObject.quote("Galerie introuvable")); }
            });
        }

        @JavascriptInterface
        public void openUrl(String url) { main.post(() -> openExternal(url)); }

        /**
         * Requête HTTP GET faite en natif (pas de souci de CORS comme dans un navigateur).
         * La réponse revient en JS par onHttp(id, statut, texte).
         */
        @JavascriptInterface
        public void http(String id, String url, String token) {
            pool.execute(() -> {
                int code = 0;
                String body;
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(20000);
                    c.setRequestProperty("User-Agent", "Sillon/1.0 +https://github.com/D4kent/sillon"); // Discogs l'exige
                    c.setRequestProperty("Accept", "application/json");
                    if (token != null && !token.isEmpty())
                        c.setRequestProperty("Authorization", "Discogs token=" + token);
                    code = c.getResponseCode();
                    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    body = in == null ? "" : readAll(in);
                    c.disconnect();
                } catch (Exception e) {
                    body = "{\"message\":" + JSONObject.quote("Pas de connexion : " + e.getMessage()) + "}";
                }
                js("onHttp", JSONObject.quote(id), String.valueOf(code), JSONObject.quote(body));
            });
        }
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }
}
