package ua.docviewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Перегляд і редагування документа у WebView. Увесь вміст віддається з пам'яті через shouldInterceptRequest
 * з адреси https://appassets.androidplatform.net/ — у мережу нічого не йде (дозволу INTERNET немає).
 */
public class ViewerActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String BASE = "https://" + HOST + "/";
    private static final int REQ_SAVE_AS = 7;
    private static final int M_SEARCH = 1, M_EDIT = 2, M_SAVE = 3, M_SAVE_AS = 4;

    private WebView web;
    private ProgressBar progress;
    private TextView error;
    private View searchBar;
    private EditText searchText;
    private TextView searchCount;

    private File tmp;
    private volatile byte[] html;
    private volatile boolean destroyed;
    private Uri docUri;
    private String docName = "Документ";
    private Detector.Result docType;
    private boolean loaded, editMode, dirty, saving, saveAsCopy, closeAfterSave;
    private File pendingOut;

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
        searchBar = findViewById(R.id.searchBar);
        searchText = findViewById(R.id.searchText);
        searchCount = findViewById(R.id.searchCount);
        if (getActionBar() != null) getActionBar().setDisplayHomeAsUpEnabled(true);
        setupWebView();
        setupSearch();

        docUri = getIntent() != null ? getIntent().getData() : null;
        if (docUri == null) { showError("Файл не вказано"); return; }
        String name = displayName(docUri);
        if (name != null) docName = name;
        setTitle(docName);

        renderWidth = Math.min(getResources().getDisplayMetrics().widthPixels * 2, 2400);
        new Thread(this::copyAndRender, "doc-loader").start();
    }

    // ---------- меню ----------

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, M_SEARCH, 0, "Пошук").setIcon(android.R.drawable.ic_menu_search)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        menu.add(0, M_EDIT, 1, "Редагувати").setIcon(android.R.drawable.ic_menu_edit)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS | MenuItem.SHOW_AS_ACTION_WITH_TEXT);
        menu.add(0, M_SAVE, 2, "Зберегти").setIcon(android.R.drawable.ic_menu_save)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        menu.add(0, M_SAVE_AS, 3, "Зберегти як копію…").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        boolean editable = loaded && docType != null && docType.kind != Detector.Kind.UNKNOWN;
        menu.findItem(M_SEARCH).setVisible(loaded);
        MenuItem edit = menu.findItem(M_EDIT);
        edit.setVisible(editable);
        edit.setTitle(editMode ? "Готово" : "Редагувати");
        edit.setIcon(editMode ? android.R.drawable.ic_menu_view : android.R.drawable.ic_menu_edit);
        menu.findItem(M_SAVE).setVisible(editable && (editMode || dirty));
        menu.findItem(M_SAVE_AS).setVisible(editable);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        switch (item.getItemId()) {
            case android.R.id.home: onBackPressed(); return true;
            case M_SEARCH: toggleSearch(searchBar.getVisibility() != View.VISIBLE); return true;
            case M_EDIT: setEditMode(!editMode); return true;
            case M_SAVE: startSave(false); return true;
            case M_SAVE_AS: startSave(true); return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void setEditMode(boolean on) {
        editMode = on;
        web.evaluateJavascript("window.setEdit&&setEdit(" + on + ")", null);
        if (on) {
            String hint = docType.kind == Detector.Kind.PDF ? "Малюйте пальцем. ✋ — прокрутка сторінок"
                    : docType.kind == Detector.Kind.XLSX ? "Торкніться клітинки, введіть значення або =формулу"
                    : "Торкніться тексту, щоб редагувати";
            Toast.makeText(this, hint, Toast.LENGTH_SHORT).show();
        }
        invalidateOptionsMenu();
    }

    @Override
    public void onBackPressed() {
        if (searchBar.getVisibility() == View.VISIBLE) { toggleSearch(false); return; }
        if (dirty && !saving) {
            new AlertDialog.Builder(this)
                    .setTitle("Зберегти зміни?")
                    .setMessage("У документі є незбережені зміни.")
                    .setPositiveButton("Зберегти", (d, w) -> { closeAfterSave = true; startSave(false); })
                    .setNegativeButton("Не зберігати", (d, w) -> finish())
                    .setNeutralButton("Скасувати", null)
                    .show();
            return;
        }
        super.onBackPressed();
    }

    // ---------- WebView ----------

    private void setupWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportZoom(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBlockNetworkLoads(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebChromeClient(new WebChromeClient()); // стандартні діалоги prompt() для тексту на PDF
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                return serve(req.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost())) return false;
                if (editMode) return true; // під час редагування посилання не відкриваємо
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u)); // посилання з документа — у браузер
                } catch (ActivityNotFoundException ignored) {}
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progress.setVisibility(View.GONE);
                web.setVisibility(View.VISIBLE);
                if (editMode) web.evaluateJavascript("window.setEdit&&setEdit(true)", null);
            }
        });
    }

    /** Міст для скриптів редактора. Викликається не з UI-потоку. */
    private final class Bridge {
        @JavascriptInterface
        public void setDirty(boolean d) {
            runOnUiThread(() -> {
                if (dirty != d) { dirty = d; invalidateOptionsMenu(); }
            });
        }

        @JavascriptInterface
        public void toast(String msg) {
            runOnUiThread(() -> {
                saving = false;
                progress.setVisibility(View.GONE);
                Toast.makeText(ViewerActivity.this, msg, Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void onSave(String json) {
            new Thread(() -> buildSaved(json), "doc-save").start();
        }
    }

    // ---------- пошук ----------

    private void setupSearch() {
        searchText.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable e) {
                if (e.length() == 0) { web.clearMatches(); searchCount.setText(""); }
                else web.findAllAsync(e.toString());
            }
        });
        searchText.setOnEditorActionListener((v, id, ev) -> {
            if (id == EditorInfo.IME_ACTION_SEARCH || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                web.findNext(true);
                return true;
            }
            return false;
        });
        web.setFindListener((active, count, done) -> {
            if (done) searchCount.setText(count == 0 ? "0" : (active + 1) + "/" + count);
        });
        findViewById(R.id.searchNext).setOnClickListener(v -> web.findNext(true));
        findViewById(R.id.searchPrev).setOnClickListener(v -> web.findNext(false));
        findViewById(R.id.searchClose).setOnClickListener(v -> toggleSearch(false));
    }

    private void toggleSearch(boolean show) {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (show) {
            searchBar.setVisibility(View.VISIBLE);
            searchText.requestFocus();
            imm.showSoftInput(searchText, InputMethodManager.SHOW_IMPLICIT);
        } else {
            searchBar.setVisibility(View.GONE);
            web.clearMatches();
            imm.hideSoftInputFromWindow(searchText.getWindowToken(), 0);
        }
    }

    // ---------- завантаження ----------

    private void copyAndRender() {
        try {
            tmp = File.createTempFile("doc", ".bin", getCacheDir());
            try (InputStream in = getContentResolver().openInputStream(docUri);
                 OutputStream out = new FileOutputStream(tmp)) {
                if (in == null) throw new UserMessage("Не вдалося прочитати файл");
                copy(in, out);
            }
            render();
        } catch (Exception e) {
            handleLoadError(e);
        } catch (OutOfMemoryError e) {
            showError("Файл занадто великий для перегляду.");
        }
    }

    private void handleLoadError(Exception e) {
        if (destroyed) return;
        if (e instanceof UserMessage) showError(e.getMessage());
        else if (e instanceof SecurityException) showError("PDF захищений паролем — такі файли не підтримуються.");
        else showError("Не вдалося відкрити файл.\n\n" + e.getClass().getSimpleName()
                + (e.getMessage() != null ? ": " + e.getMessage() : ""));
    }

    /** Перетворює поточний tmp у HTML і показує. Викликається у фоновому потоці. */
    private void render() throws Exception {
        closeDoc();
        docType = Detector.detect(tmp);
        String page;
        switch (docType.kind) {
            case PDF:
                page = openPdf();
                break;
            case DOCX:
                synchronized (lock) { zip = new ZipFile(tmp); }
                page = new DocxConverter(zip, docType.mainPart).convert();
                break;
            case XLSX:
                synchronized (lock) { zip = new ZipFile(tmp); }
                page = new XlsxConverter(zip, docType.mainPart).convert();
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
        runOnUiThread(() -> {
            if (destroyed) return;
            loaded = true;
            invalidateOptionsMenu();
            web.loadUrl(BASE + "index.html?t=" + System.nanoTime());
        });
    }

    private String openPdf() throws Exception {
        StringBuilder body = new StringBuilder();
        synchronized (lock) {
            pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY);
            pdf = new PdfRenderer(pfd);
            int count = pdf.getPageCount();
            if (count == 0) throw new UserMessage("PDF не містить сторінок");
            long stamp = System.nanoTime();
            for (int i = 0; i < count; i++) {
                if (destroyed) return "";
                int w, h;
                try (PdfRenderer.Page pg = pdf.openPage(i)) { w = pg.getWidth(); h = pg.getHeight(); }
                body.append("<div class=\"pg\" data-i=\"").append(i).append("\"><img loading=\"lazy\" width=\"").append(w)
                        .append("\" height=\"").append(h).append("\" src=\"/pdf/").append(i).append(".jpg?v=").append(stamp)
                        .append("\" alt=\"\"><canvas></canvas></div>");
            }
        }
        String css = "body{margin:0;padding:6px 0;background:#5a5e63}";
        return Ooxml.page(css, body.toString(), null, "/asset/pdf_edit.js");
    }

    private void closeDoc() {
        synchronized (lock) {
            try { if (pdf != null) pdf.close(); } catch (Exception ignored) {}
            try { if (pfd != null) pfd.close(); } catch (Exception ignored) {}
            try { if (zip != null) zip.close(); } catch (Exception ignored) {}
            pdf = null; pfd = null; zip = null;
        }
    }

    // ---------- збереження ----------

    private void startSave(boolean asCopy) {
        if (saving || !loaded) return;
        saving = true;
        saveAsCopy = asCopy;
        progress.setVisibility(View.VISIBLE);
        web.evaluateJavascript("window.doSave?doSave():Android.toast('Редагування недоступне')", null);
    }

    /** Фоновий потік: будує новий файл зі змінами. */
    private void buildSaved(String json) {
        File out = new File(getCacheDir(), "saved_" + System.nanoTime() + ".bin");
        try {
            switch (docType.kind) {
                case DOCX: DocxEditor.apply(tmp, docType.mainPart, json, out); break;
                case XLSX: XlsxEditor.apply(tmp, docType.mainPart, json, out); break;
                case PDF: {
                    Map<Integer, List<PdfAnnotator.Annot>> ann = PdfAnnotator.fromJson(json, ViewerActivity::decodePng);
                    byte[] bytes = PdfAnnotator.apply(readFile(tmp), ann);
                    try (FileOutputStream fo = new FileOutputStream(out)) { fo.write(bytes); }
                    break;
                }
                default: throw new IllegalStateException("Формат не підтримує редагування");
            }
        } catch (Throwable e) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            runOnUiThread(() -> failSave("Не вдалося зберегти: " + e.getMessage()));
            return;
        }
        runOnUiThread(() -> {
            if (saveAsCopy) askSaveAs(out);
            else writeTo(docUri, out, true);
        });
    }

    private void askSaveAs(File out) {
        pendingOut = out;
        String name = docName;
        if (saveAsCopy) {
            int dot = name.lastIndexOf('.');
            name = dot > 0 ? name.substring(0, dot) + " (копія)" + name.substring(dot) : name + " (копія)";
        }
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(mimeOfDoc());
        i.putExtra(Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_SAVE_AS);
        } catch (ActivityNotFoundException e) {
            failSave("Немає програми для вибору місця збереження");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_SAVE_AS) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null || pendingOut == null) {
            if (pendingOut != null) //noinspection ResultOfMethodCallIgnored
                pendingOut.delete();
            pendingOut = null;
            failSave(null);
            return;
        }
        File out = pendingOut;
        pendingOut = null;
        writeTo(data.getData(), out, false);
    }

    /** Записує готовий файл за адресою. Якщо в оригінал писати не можна — пропонує зберегти копію. */
    private void writeTo(Uri target, File out, boolean original) {
        new Thread(() -> {
            boolean ok = false;
            String err = null;
            for (String mode : new String[]{"wt", "w"}) {
                try (OutputStream os = getContentResolver().openOutputStream(target, mode);
                     InputStream in = new FileInputStream(out)) {
                    if (os == null) continue;
                    copy(in, os);
                    ok = true;
                    break;
                } catch (Exception e) {
                    err = e.getMessage();
                }
            }
            final boolean success = ok;
            final String error = err;
            runOnUiThread(() -> {
                if (success) {
                    if (!original) {
                        docUri = target;
                        String n = displayName(target);
                        if (n != null) { docName = n; setTitle(n); }
                    }
                    finishSave(out);
                } else if (original) {
                    Toast.makeText(this, "Цей файл відкрито лише для читання — збережіть копію", Toast.LENGTH_LONG).show();
                    saveAsCopy = false;
                    askSaveAs(out);
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    out.delete();
                    failSave("Не вдалося записати файл" + (error != null ? ": " + error : ""));
                }
            });
        }, "doc-write").start();
    }

    private void finishSave(File out) {
        new Thread(() -> {
            try {
                closeDoc();
                try (InputStream in = new FileInputStream(out); OutputStream o = new FileOutputStream(tmp)) { copy(in, o); }
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                runOnUiThread(() -> {
                    saving = false;
                    dirty = false;
                    invalidateOptionsMenu();
                    Toast.makeText(this, "Збережено ✓", Toast.LENGTH_SHORT).show();
                    if (closeAfterSave) finish();
                });
                if (!closeAfterSave) render(); // перечитуємо збережений файл
            } catch (Exception e) {
                runOnUiThread(() -> failSave("Збережено, але не вдалося оновити перегляд"));
            }
        }, "doc-reload").start();
    }

    private void failSave(String msg) {
        saving = false;
        closeAfterSave = false;
        progress.setVisibility(View.GONE);
        if (msg != null) Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private String mimeOfDoc() {
        switch (docType.kind) {
            case PDF: return "application/pdf";
            case DOCX: return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case XLSX: return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            default: return "application/octet-stream";
        }
    }

    /** PNG (data URL) з редактора PDF -> пікселі RGB + альфа. */
    private static boolean decodePng(String dataUrl, PdfAnnotator.Annot a) {
        if (dataUrl == null) return false;
        int comma = dataUrl.indexOf(',');
        byte[] png = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
        Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
        if (bmp == null) return false;
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        bmp.recycle();
        a.imgW = w; a.imgH = h;
        a.imgRgb = new byte[w * h * 3];
        a.imgAlpha = new byte[w * h];
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            a.imgRgb[i * 3] = (byte) (p >> 16);
            a.imgRgb[i * 3 + 1] = (byte) (p >> 8);
            a.imgRgb[i * 3 + 2] = (byte) p;
            a.imgAlpha[i] = (byte) (p >>> 24);
        }
        return true;
    }

    // ---------- віддача вмісту у WebView ----------

    private WebResourceResponse serve(Uri u) {
        if (!HOST.equals(u.getHost())) return notFound(); // нічого зовнішнього не вантажимо
        String path = u.getPath() == null ? "" : u.getPath();
        try {
            if (path.equals("/index.html") && html != null)
                return ok("text/html", html);
            if (path.startsWith("/asset/")) {
                try (InputStream in = getAssets().open(path.substring(7))) {
                    return ok("application/javascript", readAll(in));
                }
            }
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

    private static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        copy(in, bos);
        return bos.toByteArray();
    }

    private static byte[] readFile(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) { return readAll(in); }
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
        closeDoc();
        if (tmp != null) //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        web.destroy();
        super.onDestroy();
    }
}
