package ua.docviewer;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Вбудовує позначки (ручка, маркер, текст) у вміст сторінок PDF інкрементальним оновленням:
 * оригінальні байти не змінюються, нові об'єкти дописуються в кінець файлу. Позначки стають частиною
 * сторінки, тому їх показує будь-яка програма (вбудований рендерер Android анотацій не малює).
 */
final class PdfAnnotator {

    // ---------- модель об'єктів PDF ----------
    static final class Name { final String raw; Name(String r) { raw = r; } }
    static final class Ref { final int num, gen; Ref(int n, int g) { num = n; gen = g; } }
    static final class Raw { final byte[] b; Raw(byte[] b) { this.b = b; } Raw(String s) { this(s.getBytes(StandardCharsets.ISO_8859_1)); } }
    static final class Num { final String s; Num(String s) { this.s = s; } double v() { return Double.parseDouble(s); } }
    static final class Stream { final Map<String, Object> dict; final byte[] data; Stream(Map<String, Object> d, byte[] b) { dict = d; data = b; } }

    /** Анотація, підготовлена в редакторі. Координати нормовані (0..1) відносно показаної сторінки. */
    static final class Annot {
        boolean stamp;
        int rgb; float alpha = 1f; double width; boolean multiply;
        List<double[]> points = new ArrayList<>();     // для ink: x,y
        double x, y, w, h;                              // для штампа
        int imgW, imgH; byte[] imgRgb, imgAlpha;        // піксельні дані штампа
        String text;
    }

    static final class PageInfo { Ref ref; Map<String, Object> dict; double[] box; int rotate; Object resources; }

    private final byte[] pdf;
    private final Map<Integer, long[]> xref = new HashMap<>(); // num -> {type, a, b}
    private Map<String, Object> trailer;
    private boolean lastIsStream;
    private long lastStartXref;
    private final Map<Integer, Object> objCache = new HashMap<>();

    private PdfAnnotator(byte[] pdf) { this.pdf = pdf; }

    // ---------- лексер ----------
    private static final class Lexer {
        final byte[] b; int p;
        Lexer(byte[] b, int p) { this.b = b; this.p = p; }

        static boolean ws(int c) { return c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32; }
        static boolean delim(int c) { return "()<>[]{}/%".indexOf(c) >= 0; }

        void skip() {
            while (p < b.length) {
                int c = b[p] & 0xFF;
                if (ws(c)) p++;
                else if (c == '%') { while (p < b.length && b[p] != 10 && b[p] != 13) p++; }
                else break;
            }
        }

        String token() {
            skip();
            int s = p;
            while (p < b.length && !ws(b[p] & 0xFF) && !delim(b[p] & 0xFF)) p++;
            return new String(b, s, p - s, StandardCharsets.ISO_8859_1);
        }

        boolean startsWith(String kw) {
            skip();
            if (p + kw.length() > b.length) return false;
            for (int i = 0; i < kw.length(); i++) if (b[p + i] != kw.charAt(i)) return false;
            return true;
        }

        Object object() {
            skip();
            if (p >= b.length) throw new IllegalStateException("eof");
            int c = b[p] & 0xFF;
            if (c == '/') {
                int s = ++p;
                while (p < b.length && !ws(b[p] & 0xFF) && !delim(b[p] & 0xFF)) p++;
                return new Name(new String(b, s, p - s, StandardCharsets.ISO_8859_1));
            }
            if (c == '(') {
                int s = p++, depth = 1;
                while (p < b.length && depth > 0) {
                    int ch = b[p] & 0xFF;
                    if (ch == '\\') p += 2;
                    else { if (ch == '(') depth++; else if (ch == ')') depth--; p++; }
                }
                return new Raw(java.util.Arrays.copyOfRange(b, s, p));
            }
            if (c == '<') {
                if (p + 1 < b.length && b[p + 1] == '<') {
                    p += 2;
                    Map<String, Object> d = new LinkedHashMap<>();
                    while (true) {
                        skip();
                        if (b[p] == '>' && b[p + 1] == '>') { p += 2; return d; }
                        Object k = object();
                        if (!(k instanceof Name)) throw new IllegalStateException("bad dict key");
                        d.put(((Name) k).raw, object());
                    }
                }
                int s = p;
                while (p < b.length && b[p] != '>') p++;
                p++;
                return new Raw(java.util.Arrays.copyOfRange(b, s, p));
            }
            if (c == '[') {
                p++;
                List<Object> l = new ArrayList<>();
                while (true) {
                    skip();
                    if (b[p] == ']') { p++; return l; }
                    l.add(object());
                }
            }
            String t = token();
            if (t.isEmpty()) { p++; return new Raw(new byte[]{(byte) c}); }
            if (t.matches("[+-]?\\d+")) {
                int save = p;
                skip();
                String g = token();
                if (g.matches("\\d+")) {
                    skip();
                    if (p < b.length && b[p] == 'R' && (p + 1 >= b.length || ws(b[p + 1] & 0xFF) || delim(b[p + 1] & 0xFF))) {
                        p++;
                        return new Ref(Integer.parseInt(t), Integer.parseInt(g));
                    }
                }
                p = save;
                return new Num(t);
            }
            if (t.matches("[+-]?\\d*\\.\\d*")) return new Num(t);
            return new Raw(t); // true / false / null
        }
    }

    // ---------- читання структури ----------
    private void readXref() {
        int from = Math.max(0, pdf.length - 2048);
        int pos = -1;
        byte[] kw = "startxref".getBytes(StandardCharsets.ISO_8859_1);
        for (int i = pdf.length - kw.length; i >= from; i--) {
            boolean ok = true;
            for (int j = 0; j < kw.length && ok; j++) if (pdf[i + j] != kw[j]) ok = false;
            if (ok) { pos = i; break; }
        }
        if (pos < 0) throw new IllegalStateException("startxref не знайдено");
        Lexer lx = new Lexer(pdf, pos + kw.length);
        lastStartXref = Long.parseLong(lx.token());
        Set<Long> seen = new HashSet<>();
        long off = lastStartXref;
        boolean first = true;
        while (off >= 0 && off < pdf.length && seen.add(off)) {
            Map<String, Object> tr = readSection(off, first);
            if (first) { trailer = tr; first = false; }
            Object xs = tr.get("XRefStm");
            if (xs instanceof Num) readSection((long) ((Num) xs).v(), false);
            Object prev = tr.get("Prev");
            off = prev instanceof Num ? (long) ((Num) prev).v() : -1;
        }
        if (trailer == null) throw new IllegalStateException("немає trailer");
    }

    private Map<String, Object> readSection(long off, boolean first) {
        Lexer lx = new Lexer(pdf, (int) off);
        if (lx.startsWith("xref")) {
            if (first) lastIsStream = false;
            lx.p += 4;
            while (true) {
                lx.skip();
                if (lx.startsWith("trailer")) { lx.p += 7; break; }
                int start = Integer.parseInt(lx.token());
                int count = Integer.parseInt(lx.token());
                for (int i = 0; i < count; i++) {
                    long o = Long.parseLong(lx.token());
                    int g = Integer.parseInt(lx.token());
                    String type = lx.token();
                    int num = start + i;
                    if (!xref.containsKey(num))
                        xref.put(num, "n".equals(type) ? new long[]{1, o, g} : new long[]{0, 0, 0});
                }
            }
            @SuppressWarnings("unchecked") Map<String, Object> tr = (Map<String, Object>) lx.object();
            return tr;
        }
        if (first) lastIsStream = true;
        Stream st = (Stream) parseIndirect((int) off, null);
        Map<String, Object> d = st.dict;
        byte[] data = decode(st);
        List<Object> w = arr(d.get("W"));
        int w0 = intv(w.get(0)), w1 = intv(w.get(1)), w2 = intv(w.get(2));
        List<Object> index = d.containsKey("Index") ? arr(d.get("Index")) : null;
        if (index == null) { index = new ArrayList<>(); index.add(new Num("0")); index.add(d.get("Size")); }
        int p = 0;
        for (int k = 0; k + 1 < index.size(); k += 2) {
            int start = intv(index.get(k)), count = intv(index.get(k + 1));
            for (int i = 0; i < count && p + w0 + w1 + w2 <= data.length; i++) {
                long t = w0 == 0 ? 1 : field(data, p, w0); p += w0;
                long a = field(data, p, w1); p += w1;
                long b = field(data, p, w2); p += w2;
                xref.putIfAbsent(start + i, new long[]{t, a, b});
            }
        }
        return d;
    }

    private static long field(byte[] d, int p, int n) {
        long v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | (d[p + i] & 0xFF);
        return v;
    }

    /** Розбирає "n g obj ... endobj" за зміщенням. */
    private Object parseIndirect(int off, int[] numOut) {
        Lexer lx = new Lexer(pdf, off);
        int num = Integer.parseInt(lx.token());
        lx.token(); // gen
        lx.token(); // obj
        if (numOut != null) numOut[0] = num;
        Object o = lx.object();
        if (o instanceof Map && lx.startsWith("stream")) {
            lx.p += 6;
            if (pdf[lx.p] == '\r') lx.p++;
            if (pdf[lx.p] == '\n') lx.p++;
            @SuppressWarnings("unchecked") Map<String, Object> d = (Map<String, Object>) o;
            int len = intv(resolve(d.get("Length")));
            if (lx.p + len > pdf.length) len = pdf.length - lx.p;
            return new Stream(d, java.util.Arrays.copyOfRange(pdf, lx.p, lx.p + len));
        }
        return o;
    }

    Object get(int num) {
        if (objCache.containsKey(num)) return objCache.get(num);
        long[] e = xref.get(num);
        Object o = null;
        if (e != null && e[0] == 1) {
            o = parseIndirect((int) e[1], null);
        } else if (e != null && e[0] == 2) {
            Stream os = (Stream) get((int) e[1]);
            byte[] data = decode(os);
            int n = intv(os.dict.get("N")), first = intv(os.dict.get("First"));
            Lexer lx = new Lexer(data, 0);
            int target = -1;
            for (int i = 0; i < n; i++) {
                int on = Integer.parseInt(lx.token());
                int ooff = Integer.parseInt(lx.token());
                if (on == num) target = ooff;
            }
            if (target >= 0) o = new Lexer(data, first + target).object();
        }
        objCache.put(num, o);
        return o;
    }

    Object resolve(Object o) {
        int guard = 0;
        while (o instanceof Ref && guard++ < 32) o = get(((Ref) o).num);
        return o;
    }

    static int intv(Object o) { return o instanceof Num ? (int) ((Num) o).v() : 0; }

    @SuppressWarnings("unchecked")
    static List<Object> arr(Object o) { return o instanceof List ? (List<Object>) o : new ArrayList<>(); }

    @SuppressWarnings("unchecked")
    private Map<String, Object> dict(Object o) {
        o = resolve(o);
        return o instanceof Map ? (Map<String, Object>) o : o instanceof Stream ? ((Stream) o).dict : null;
    }

    private byte[] decode(Stream s) {
        Object f = resolve(s.dict.get("Filter"));
        String filter = f instanceof Name ? ((Name) f).raw : f instanceof List && !((List<?>) f).isEmpty()
                && ((List<?>) f).get(0) instanceof Name ? ((Name) ((List<?>) f).get(0)).raw : null;
        byte[] data = s.data;
        if (filter == null) return data;
        if (!filter.equals("FlateDecode")) throw new IllegalStateException("Непідтримуваний фільтр " + filter);
        data = inflate(data);
        Object dpo = resolve(s.dict.get("DecodeParms"));
        if (dpo instanceof List && !((List<?>) dpo).isEmpty()) dpo = resolve(((List<?>) dpo).get(0));
        Map<String, Object> dp = dpo instanceof Map ? dict(dpo) : null;
        if (dp != null && intv(dp.get("Predictor")) >= 10) {
            int cols = dp.containsKey("Columns") ? intv(dp.get("Columns")) : 1;
            int colors = dp.containsKey("Colors") ? intv(dp.get("Colors")) : 1;
            int bpc = dp.containsKey("BitsPerComponent") ? intv(dp.get("BitsPerComponent")) : 8;
            data = unpredict(data, cols, Math.max(1, colors * bpc / 8));
        }
        return data;
    }

    private static byte[] inflate(byte[] in) {
        Inflater inf = new Inflater();
        inf.setInput(in);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length * 3);
        byte[] buf = new byte[16384];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                out.write(buf, 0, n);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Пошкоджений потік PDF");
        } finally {
            inf.end();
        }
        return out.toByteArray();
    }

    private static byte[] unpredict(byte[] d, int cols, int bpp) {
        int rowLen = cols * bpp;
        int rows = d.length / (rowLen + 1);
        byte[] out = new byte[rows * rowLen];
        byte[] prev = new byte[rowLen];
        for (int r = 0; r < rows; r++) {
            int type = d[r * (rowLen + 1)] & 0xFF;
            int base = r * (rowLen + 1) + 1;
            for (int i = 0; i < rowLen; i++) {
                int x = d[base + i] & 0xFF;
                int a = i >= bpp ? out[r * rowLen + i - bpp] & 0xFF : 0;
                int b = prev[i] & 0xFF;
                int c = i >= bpp ? prev[i - bpp] & 0xFF : 0;
                int v;
                switch (type) {
                    case 1: v = x + a; break;
                    case 2: v = x + b; break;
                    case 3: v = x + ((a + b) >> 1); break;
                    case 4: {
                        int pp = a + b - c, pa = Math.abs(pp - a), pb = Math.abs(pp - b), pc = Math.abs(pp - c);
                        v = x + (pa <= pb && pa <= pc ? a : pb <= pc ? b : c);
                        break;
                    }
                    default: v = x;
                }
                out[r * rowLen + i] = (byte) v;
            }
            System.arraycopy(out, r * rowLen, prev, 0, rowLen);
        }
        return out;
    }

    List<PageInfo> pages() {
        List<PageInfo> list = new ArrayList<>();
        Map<String, Object> root = dict(trailer.get("Root"));
        if (root == null) throw new IllegalStateException("немає каталогу");
        walkPages(root.get("Pages"), null, null, null, 0, list, new HashSet<>());
        return list;
    }

    private void walkPages(Object nodeRef, Object media, Object crop, Object resources, int rot, List<PageInfo> out, Set<Integer> seen) {
        if (nodeRef instanceof Ref && !seen.add(((Ref) nodeRef).num)) return;
        Map<String, Object> d = dict(nodeRef);
        if (d == null) return;
        if (d.containsKey("MediaBox")) media = d.get("MediaBox");
        if (d.containsKey("CropBox")) crop = d.get("CropBox");
        if (d.containsKey("Rotate")) rot = intv(resolve(d.get("Rotate")));
        if (d.containsKey("Resources")) resources = d.get("Resources");
        Object type = d.get("Type");
        boolean isPages = d.containsKey("Kids") && !(type instanceof Name && ((Name) type).raw.equals("Page"));
        if (isPages) {
            for (Object k : arr(resolve(d.get("Kids")))) walkPages(k, media, crop, resources, rot, out, seen);
        } else if (nodeRef instanceof Ref) {
            PageInfo pi = new PageInfo();
            pi.ref = (Ref) nodeRef;
            pi.dict = d;
            double[] mb = box(media, new double[]{0, 0, 612, 792});
            double[] cb = box(crop, mb);
            // CropBox обрізається MediaBox
            pi.box = new double[]{Math.max(mb[0], cb[0]), Math.max(mb[1], cb[1]), Math.min(mb[2], cb[2]), Math.min(mb[3], cb[3])};
            if (pi.box[2] <= pi.box[0] || pi.box[3] <= pi.box[1]) pi.box = mb;
            pi.rotate = ((rot % 360) + 360) % 360;
            pi.resources = resources;
            out.add(pi);
        }
    }

    private double[] box(Object o, double[] def) {
        List<Object> l = arr(resolve(o));
        if (l.size() != 4) return def;
        double[] b = new double[4];
        for (int i = 0; i < 4; i++) {
            Object v = resolve(l.get(i));
            if (!(v instanceof Num)) return def;
            b[i] = ((Num) v).v();
        }
        return new double[]{Math.min(b[0], b[2]), Math.min(b[1], b[3]), Math.max(b[0], b[2]), Math.max(b[1], b[3])};
    }

    // ---------- запис ----------
    private ByteArrayOutputStream out;
    private final TreeMap<Integer, long[]> newEntries = new TreeMap<>(); // num -> {offset, gen}
    private int nextNum;

    private void w(String s) {
        byte[] b = s.getBytes(StandardCharsets.ISO_8859_1);
        out.write(b, 0, b.length);
    }

    private void serialize(Object o, StringBuilder sb, ByteArrayOutputStream raw) {
        // Raw-рядки можуть містити довільні байти — пишемо їх напряму
        if (o instanceof Name) sb.append('/').append(((Name) o).raw);
        else if (o instanceof Ref) sb.append(((Ref) o).num).append(' ').append(((Ref) o).gen).append(" R");
        else if (o instanceof Num) sb.append(((Num) o).s);
        else if (o instanceof Raw) sb.append(new String(((Raw) o).b, StandardCharsets.ISO_8859_1));
        else if (o instanceof List) {
            sb.append('[');
            for (Object x : (List<?>) o) { serialize(x, sb, raw); sb.append(' '); }
            sb.append(']');
        } else if (o instanceof Map) {
            sb.append("<<");
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                sb.append('/').append(e.getKey()).append(' ');
                serialize(e.getValue(), sb, raw);
                sb.append(' ');
            }
            sb.append(">>");
        } else if (o == null) sb.append("null");
        else sb.append(o);
    }

    private int writeObj(int num, int gen, Object o) {
        newEntries.put(num, new long[]{out.size(), gen});
        StringBuilder sb = new StringBuilder();
        serialize(o, sb, null);
        w(num + " " + gen + " obj\n" + sb + "\nendobj\n");
        return num;
    }

    private int writeStream(Map<String, Object> d, byte[] data) {
        int num = nextNum++;
        d.put("Length", new Num(String.valueOf(data.length)));
        newEntries.put(num, new long[]{out.size(), 0});
        StringBuilder sb = new StringBuilder();
        serialize(d, sb, null);
        w(num + " 0 obj\n" + sb + "\nstream\n");
        out.write(data, 0, data.length);
        w("\nendstream\nendobj\n");
        return num;
    }

    private static String f(double v) {
        String s = String.format(Locale.ROOT, "%.3f", v);
        s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s.equals("-0") ? "0" : s;
    }

    private static Name n(String s) { return new Name(s); }
    private static Num num(double v) { return new Num(f(v)); }

    private static List<Object> nums(double... v) {
        List<Object> l = new ArrayList<>();
        for (double x : v) l.add(num(x));
        return l;
    }

    /** Перетворення нормованих координат показаної сторінки у простір PDF з урахуванням Rotate. */
    private static double[] toPdf(PageInfo pg, double nx, double ny) {
        double x0 = pg.box[0], y0 = pg.box[1], W = pg.box[2] - pg.box[0], H = pg.box[3] - pg.box[1];
        double u, v;
        switch (pg.rotate) {
            case 90: u = ny; v = 1 - nx; break;
            case 180: u = 1 - nx; v = 1 - ny; break;
            case 270: u = 1 - ny; v = nx; break;
            default: u = nx; v = ny;
        }
        return new double[]{x0 + u * W, y0 + (1 - v) * H};
    }

    private static double displayWidth(PageInfo pg) {
        return pg.rotate == 90 || pg.rotate == 270 ? pg.box[3] - pg.box[1] : pg.box[2] - pg.box[0];
    }


    private String uniq(Map<String, Object> d, String prefix) {
        int k = 1;
        while (d.containsKey(prefix + k)) k++;
        return prefix + k;
    }

    /** Команди малювання штриха в просторі сторінки. */
    private String inkOps(PageInfo pg, Annot a, String gsName) {
        double wPdf = Math.max(0.3, a.width * displayWidth(pg));
        List<double[]> pts = new ArrayList<>();
        for (double[] p : a.points) pts.add(toPdf(pg, p[0], p[1]));
        if (pts.isEmpty()) return "";
        if (pts.size() == 1) pts.add(new double[]{pts.get(0)[0] + 0.01, pts.get(0)[1]});
        double r = ((a.rgb >> 16) & 255) / 255.0, g = ((a.rgb >> 8) & 255) / 255.0, b = (a.rgb & 255) / 255.0;
        StringBuilder c = new StringBuilder("q /").append(gsName).append(" gs ");
        c.append(f(r)).append(' ').append(f(g)).append(' ').append(f(b)).append(" RG ")
                .append(f(wPdf)).append(" w 1 J 1 j ");
        for (int i = 0; i < pts.size(); i++)
            c.append(f(pts.get(i)[0])).append(' ').append(f(pts.get(i)[1])).append(i == 0 ? " m " : " l ");
        return c.append("S Q\n").toString();
    }

    /** Записує картинку штампа (RGB + альфа-маска) і повертає команди її розміщення. */
    private String stampOps(PageInfo pg, Annot a, Map<String, Object> xobjects) {
        double[] bl = toPdf(pg, a.x, a.y + a.h), br = toPdf(pg, a.x + a.w, a.y + a.h), tl = toPdf(pg, a.x, a.y);
        Map<String, Object> smask = new LinkedHashMap<>();
        smask.put("Type", n("XObject"));
        smask.put("Subtype", n("Image"));
        smask.put("Width", num(a.imgW));
        smask.put("Height", num(a.imgH));
        smask.put("ColorSpace", n("DeviceGray"));
        smask.put("BitsPerComponent", num(8));
        smask.put("Filter", n("FlateDecode"));
        int smNum = writeStream(smask, deflate(a.imgAlpha));

        Map<String, Object> img = new LinkedHashMap<>();
        img.put("Type", n("XObject"));
        img.put("Subtype", n("Image"));
        img.put("Width", num(a.imgW));
        img.put("Height", num(a.imgH));
        img.put("ColorSpace", n("DeviceRGB"));
        img.put("BitsPerComponent", num(8));
        img.put("Filter", n("FlateDecode"));
        img.put("SMask", new Ref(smNum, 0));
        int imNum = writeStream(img, deflate(a.imgRgb));
        String name = uniq(xobjects, "DVim");
        xobjects.put(name, new Ref(imNum, 0));
        return "q " + f(br[0] - bl[0]) + " " + f(br[1] - bl[1]) + " " + f(tl[0] - bl[0]) + " " + f(tl[1] - bl[1]) + " "
                + f(bl[0]) + " " + f(bl[1]) + " cm /" + name + " Do Q\n";
    }

    private static byte[] deflate(byte[] d) {
        Deflater def = new Deflater(Deflater.BEST_COMPRESSION);
        def.setInput(d);
        def.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream(d.length / 4 + 64);
        byte[] buf = new byte[16384];
        while (!def.finished()) {
            int n = def.deflate(buf);
            o.write(buf, 0, n);
        }
        def.end();
        return o.toByteArray();
    }

    /** Головний вхід: повертає байти нового PDF. */
    static byte[] apply(byte[] pdf, Map<Integer, List<Annot>> byPage) {
        PdfAnnotator pa = new PdfAnnotator(pdf);
        pa.readXref();
        if (pa.trailer.containsKey("Encrypt"))
            throw new IllegalStateException("PDF зашифрований — додавати позначки неможливо");
        List<PageInfo> pages = pa.pages();
        pa.nextNum = Math.max(intv(pa.trailer.get("Size")), pa.xref.isEmpty() ? 1 : java.util.Collections.max(pa.xref.keySet()) + 1);

        pa.out = new ByteArrayOutputStream(pdf.length + 65536);
        pa.out.write(pdf, 0, pdf.length);
        if (pdf[pdf.length - 1] != '\n' && pdf[pdf.length - 1] != '\r') pa.w("\n");

        int qNum = -1, bigQNum = -1;
        for (Map.Entry<Integer, List<Annot>> e : byPage.entrySet()) {
            int idx = e.getKey();
            if (idx < 0 || idx >= pages.size() || e.getValue().isEmpty()) continue;
            PageInfo pg = pages.get(idx);
            if (qNum < 0) {
                // старий вміст обгортаємо в q ... Q, щоб його зміни графічного стану не впливали на наші позначки
                qNum = pa.writeStream(new LinkedHashMap<>(), "q\n".getBytes(StandardCharsets.ISO_8859_1));
                bigQNum = pa.writeStream(new LinkedHashMap<>(), "\nQ\n".getBytes(StandardCharsets.ISO_8859_1));
            }
            Map<String, Object> resOld = pa.dict(pg.resources);
            Map<String, Object> res = resOld == null ? new LinkedHashMap<>() : new LinkedHashMap<>(resOld);
            Map<String, Object> gsOld = pa.dict(res.get("ExtGState")), xoOld = pa.dict(res.get("XObject"));
            Map<String, Object> gs = gsOld == null ? new LinkedHashMap<>() : new LinkedHashMap<>(gsOld);
            Map<String, Object> xo = xoOld == null ? new LinkedHashMap<>() : new LinkedHashMap<>(xoOld);
            Map<String, String> gsCache = new HashMap<>();
            StringBuilder ops = new StringBuilder();
            for (Annot a : e.getValue()) {
                if (a.stamp) {
                    ops.append(pa.stampOps(pg, a, xo));
                } else {
                    String key = a.alpha + "/" + a.multiply;
                    String gname = gsCache.get(key);
                    if (gname == null) {
                        gname = pa.uniq(gs, "DVgs");
                        Map<String, Object> g = new LinkedHashMap<>();
                        g.put("Type", n("ExtGState"));
                        g.put("CA", num(a.alpha));
                        g.put("ca", num(a.alpha));
                        g.put("BM", n(a.multiply ? "Multiply" : "Normal"));
                        gs.put(gname, g);
                        gsCache.put(key, gname);
                    }
                    ops.append(pa.inkOps(pg, a, gname));
                }
            }
            if (!gs.isEmpty()) res.put("ExtGState", gs);
            if (!xo.isEmpty()) res.put("XObject", xo);
            Map<String, Object> cd = new LinkedHashMap<>();
            cd.put("Filter", n("FlateDecode"));
            int cNum = pa.writeStream(cd, deflate(ops.toString().getBytes(StandardCharsets.ISO_8859_1)));

            List<Object> contents = new ArrayList<>();
            contents.add(new Ref(qNum, 0));
            Object old = pg.dict.get("Contents");
            Object oldRes = pa.resolve(old);
            if (oldRes instanceof List) contents.addAll((List<?>) oldRes);
            else if (old != null) contents.add(old);
            contents.add(new Ref(bigQNum, 0));
            contents.add(new Ref(cNum, 0));

            Map<String, Object> nd = new LinkedHashMap<>(pg.dict);
            nd.put("Contents", contents);
            nd.put("Resources", res);
            pa.writeObj(pg.ref.num, pg.ref.gen, nd);
        }
        pa.writeXref();
        return pa.out.toByteArray();
    }

    private void writeXref() {
        Object root = trailer.get("Root"), info = trailer.get("Info"), id = trailer.get("ID");
        if (!lastIsStream) {
            long start = out.size();
            w("xref\n");
            List<Integer> nums = new ArrayList<>(newEntries.keySet());
            int i = 0;
            while (i < nums.size()) {
                int j = i;
                while (j + 1 < nums.size() && nums.get(j + 1) == nums.get(j) + 1) j++;
                w(nums.get(i) + " " + (j - i + 1) + "\n");
                for (int k = i; k <= j; k++) {
                    long[] en = newEntries.get(nums.get(k));
                    w(String.format(Locale.ROOT, "%010d %05d n\r\n", en[0], en[1]));
                }
                i = j + 1;
            }
            Map<String, Object> tr = new LinkedHashMap<>();
            tr.put("Size", num(nextNum));
            tr.put("Root", root);
            if (info != null) tr.put("Info", info);
            if (id != null) tr.put("ID", id);
            tr.put("Prev", new Num(String.valueOf(lastStartXref)));
            StringBuilder sb = new StringBuilder();
            serialize(tr, sb, null);
            w("trailer\n" + sb + "\nstartxref\n" + start + "\n%%EOF\n");
        } else {
            int xnum = nextNum++;
            long start = out.size();
            newEntries.put(xnum, new long[]{start, 0});
            List<Integer> nums = new ArrayList<>(newEntries.keySet());
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            List<Object> index = new ArrayList<>();
            int i = 0;
            while (i < nums.size()) {
                int j = i;
                while (j + 1 < nums.size() && nums.get(j + 1) == nums.get(j) + 1) j++;
                index.add(num(nums.get(i)));
                index.add(num(j - i + 1));
                for (int k = i; k <= j; k++) {
                    long[] en = newEntries.get(nums.get(k));
                    data.write(1);
                    for (int s = 3; s >= 0; s--) data.write((int) (en[0] >> (8 * s)) & 0xFF);
                    data.write((int) (en[1] >> 8) & 0xFF);
                    data.write((int) en[1] & 0xFF);
                }
                i = j + 1;
            }
            byte[] bytes = data.toByteArray();
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("Type", n("XRef"));
            d.put("Size", num(nextNum));
            d.put("W", nums(1, 4, 2));
            d.put("Index", index);
            d.put("Root", root);
            if (info != null) d.put("Info", info);
            if (id != null) d.put("ID", id);
            d.put("Prev", new Num(String.valueOf(lastStartXref)));
            d.put("Length", num(bytes.length));
            StringBuilder sb = new StringBuilder();
            serialize(d, sb, null);
            w(xnum + " 0 obj\n" + sb + "\nstream\n");
            out.write(bytes, 0, bytes.length);
            w("\nendstream\nendobj\nstartxref\n" + start + "\n%%EOF\n");
        }
    }

    /** Розбір JSON від редактора у список анотацій (без пікселів штампів — їх додає викликач). */
    static Map<Integer, List<Annot>> fromJson(String json, PixelDecoder dec) throws Exception {
        Map<Integer, List<Annot>> res = new TreeMap<>();
        Map<String, Object> pages = Json.obj(Json.obj(Json.parse(json)).get("pages"));
        for (Map.Entry<String, Object> e : pages.entrySet()) {
            List<Annot> list = new ArrayList<>();
            for (Object o : Json.arr(e.getValue())) {
                Map<String, Object> m = Json.obj(o);
                Annot a = new Annot();
                String type = Json.str(m.get("type"));
                if ("img".equals(type)) {
                    a.stamp = true;
                    a.x = Json.dbl(m.get("x"), 0); a.y = Json.dbl(m.get("y"), 0);
                    a.w = Json.dbl(m.get("w"), 0.1); a.h = Json.dbl(m.get("h"), 0.05);
                    a.text = Json.str(m.get("text"));
                    if (!dec.decode(Json.str(m.get("png")), a)) continue;
                } else {
                    a.rgb = Integer.parseInt(Json.str(m.get("color")).replace("#", ""), 16);
                    a.alpha = (float) Json.dbl(m.get("alpha"), 1);
                    a.width = Json.dbl(m.get("width"), 0.003);
                    a.multiply = Boolean.TRUE.equals(m.get("hl"));
                    for (Object p : Json.arr(m.get("pts"))) {
                        List<Object> xy = Json.arr(p);
                        if (xy.size() >= 2) a.points.add(new double[]{Json.dbl(xy.get(0), 0), Json.dbl(xy.get(1), 0)});
                    }
                }
                list.add(a);
            }
            res.put(Integer.parseInt(e.getKey()), list);
        }
        return res;
    }

    /** Декодує PNG (data URL) у пікселі RGB + альфа. На Android — BitmapFactory. */
    interface PixelDecoder {
        boolean decode(String dataUrl, Annot target) throws Exception;
    }
}
