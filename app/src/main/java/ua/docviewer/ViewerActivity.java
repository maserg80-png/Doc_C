package ua.docviewer;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.view.View;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Показує документ у WebView. Увесь вміст віддається з пам'яті через shouldInterceptRequest
 * з адреси https://appassets.androidplatform.net/ — у мережу нічого не йде (дозволу INTERNET немає).
 */
public class ViewerActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String BASE = "https://" + HOST + "/";

    private WebView web;
    private ProgressBar progress;
    private TextView error;

    private File tmp;
    private volatile byte[] html;
    private volatile boolean destroyed;

    private final Object lock = new Object();
    private ZipFile zip;
    private ParcelFileDescriptor pfd;
    private PdfRenderer pdf;
    private int renderWidth;

    /** Повідомлення, яке треба показати користувачу як є. */
    private static final class UserMessage extends Exception {
        UserMessage(String m) { super(m); }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_viewer);
        web = findViewById(R.id.web);
        progress = findViewById(R.id.progress);
        error = findViewById(R.id.error);
        if (getActionBar() != null) getActionBar().setDisplayHomeAsUpEnabled(true);
        setupWebView();

        Uri uri = getIntent() != null ? getIntent().getData() : null;
        if (uri == null) { showError("Файл не вказано"); return; }
        String name = displayName(uri);
        setTitle(name != null ? name : "Документ");

        renderWidth = Math.min(getResources().getDisplayMetrics().widthPixels * 2, 2400);
        new Thread(() -> load(uri), "doc-loader").start();
    }

    @Override
    public boolean onNavigateUp() {
        finish();
        return true;
    }

    private void setupWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);          // тільки для перемикання аркушів Excel
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportZoom(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBlockNetworkLoads(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                return serve(req.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u)); // посилання з документа — у браузер
                } catch (ActivityNotFoundException ignored) {}
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progress.setVisibility(View.GONE);
                web.setVisibility(View.VISIBLE);
            }
        });
    }

    // ---------- завантаження ----------

    private void load(Uri uri) {
        try {
            tmp = File.createTempFile("doc", ".bin", getCacheDir());
            try (InputStream in = getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(tmp)) {
                if (in == null) throw new UserMessage("Не вдалося прочитати файл");
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (destroyed) return;
                    out.write(buf, 0, n);
                }
            }

            Detector.Result type = Detector.detect(tmp);
            String page;
            switch (type.kind) {
                case PDF:
                    page = openPdf();
                    break;
                case DOCX:
                    synchronized (lock) { zip = new ZipFile(tmp); }
                    page = new DocxConverter(zip, type.mainPart).convert();
                    break;
                case XLSX:
                    synchronized (lock) { zip = new ZipFile(tmp); }
                    page = new XlsxConverter(zip, type.mainPart).convert();
                    break;
                case OLD_OFFICE:
                    throw new UserMessage("Це старий формат .doc / .xls (Office 97–2003).\n\n"
                            + "Він не підтримується. Перезбережіть файл у Word/Excel як .docx або .xlsx.");
                case PPTX:
                    throw new UserMessage("Презентації PowerPoint не підтримуються.");
                default:
                    throw new UserMessage("Невідомий формат файлу.\nПідтримуються PDF, .docx та .xlsx.");
            }
            html = page.getBytes(StandardCharsets.UTF_8);
            runOnUiThread(() -> { if (!destroyed) web.loadUrl(BASE + "index.html"); });
        } catch (UserMessage e) {
            showError(e.getMessage());
        } catch (SecurityException e) {
            showError("PDF захищений паролем — такі файли не підтримуються.");
        } catch (OutOfMemoryError e) {
            showError("Файл занадто великий для перегляду.");
        } catch (Exception e) {
            if (!destroyed) showError("Не вдалося відкрити файл.\n\n" + e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : ""));
        }
    }

    private String openPdf() throws Exception {
        StringBuilder body = new StringBuilder();
        synchronized (lock) {
            pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY);
            pdf = new PdfRenderer(pfd);
            int count = pdf.getPageCount();
            if (count == 0) throw new UserMessage("PDF не містить сторінок");
            for (int i = 0; i < count; i++) {
                if (destroyed) return "";
                int w, h;
                try (PdfRenderer.Page pg = pdf.openPage(i)) { w = pg.getWidth(); h = pg.getHeight(); }
                body.append("<img loading=\"lazy\" width=\"").append(w).append("\" height=\"").append(h)
                        .append("\" src=\"/pdf/").append(i).append(".jpg\" alt=\"\">");
            }
        }
        String css = "body{margin:0;padding:6px 0;background:#5a5e63}"
                + "img{display:block;width:calc(100% - 12px);height:auto;margin:0 auto 8px;background:#fff;"
                + "box-shadow:0 1px 4px rgba(0,0,0,.5)}";
        return Ooxml.page(css, body.toString(), null);
    }

    // ---------- віддача вмісту у WebView ----------

    private WebResourceResponse serve(Uri u) {
        if (!HOST.equals(u.getHost())) return notFound(); // нічого зовнішнього не вантажимо
        String path = u.getPath() == null ? "" : u.getPath();
        try {
            if (path.equals("/index.html") && html != null)
                return ok("text/html", html);
            if (path.startsWith("/pdf/")) {
                int idx = Integer.parseInt(path.substring(5, path.indexOf('.')));
                byte[] img = renderPdfPage(idx);
                return img != null ? ok("image/jpeg", img) : notFound();
            }
            if (path.startsWith("/zip/")) {
                String entry = path.substring(5);
                synchronized (lock) {
                    if (zip == null) return notFound();
                    ZipEntry e = zip.getEntry(entry);
                    if (e == null) return notFound();
                    try (InputStream in = zip.getInputStream(e)) {
                        return ok(mimeOf(entry), readAll(in));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return notFound();
    }

    private byte[] renderPdfPage(int idx) {
        synchronized (lock) {
            if (pdf == null || destroyed || idx < 0 || idx >= pdf.getPageCount()) return null;
            try (PdfRenderer.Page page = pdf.openPage(idx)) {
                int w = renderWidth;
                int h = (int) ((long) w * page.getHeight() / Math.max(1, page.getWidth()));
                if ((long) w * h > 12_000_000L) { // обмеження пам'яті для дуже довгих сторінок
                    double k = Math.sqrt(12_000_000.0 / ((long) w * h));
                    w = (int) (w * k); h = (int) (h * k);
                }
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bmp.eraseColor(Color.WHITE);
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                bmp.compress(Bitmap.CompressFormat.JPEG, 88, bos);
                bmp.recycle();
                return bos.toByteArray();
            }
        }
    }

    private static WebResourceResponse ok(String mime, byte[] data) {
        return new WebResourceResponse(mime, "UTF-8", 200, "OK",
                Collections.singletonMap("Cache-Control", "no-store"), new ByteArrayInputStream(data));
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
    }

    private static String mimeOf(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".bmp")) return "image/bmp";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[32 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    // ---------- інше ----------

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        return uri.getLastPathSegment();
    }

    private void showError(String msg) {
        runOnUiThread(() -> {
            if (destroyed) return;
            progress.setVisibility(View.GONE);
            web.setVisibility(View.GONE);
            error.setVisibility(View.VISIBLE);
            error.setText(msg);
        });
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        synchronized (lock) {
            try { if (pdf != null) pdf.close(); } catch (Exception ignored) {}
            try { if (pfd != null) pfd.close(); } catch (Exception ignored) {}
            try { if (zip != null) zip.close(); } catch (Exception ignored) {}
            pdf = null; pfd = null; zip = null;
        }
        if (tmp != null) //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        web.destroy();
        super.onDestroy();
    }
}
