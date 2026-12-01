package ua.docviewer;

import org.xmlpull.v1.XmlPullParser;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipFile;

/** Перетворює .xlsx у HTML: вкладки аркушів, об'єднані клітинки, ширина стовпців, числа та дати. */
final class XlsxConverter {
    static final int MAX_ROWS = 3000;
    static final int MAX_COLS = 150;

    private static final class Cell {
        final String text; final boolean num;
        String raw = "", f; boolean sharedDep;
        Cell(String text, boolean num) { this.text = text; this.num = num; }
    }

    private final ZipFile zip;
    private final String wbPath;
    private final List<String> shared = new ArrayList<>();
    private final List<Integer> xfNumFmt = new ArrayList<>();
    private final Map<Integer, String> customFmt = new HashMap<>();
    private StringBuilder curModel;
    private boolean firstCell;

    XlsxConverter(ZipFile zip, String wbPath) {
        this.zip = zip;
        this.wbPath = wbPath;
    }

    String convert() throws Exception {
        Map<String, Ooxml.Rel> rels = Ooxml.readRels(zip, wbPath);
        String dir = Ooxml.dir(wbPath);
        readShared(Ooxml.findByType(rels, "/sharedStrings", dir + "sharedStrings.xml"));
        readStyles(Ooxml.findByType(rels, "/styles", dir + "styles.xml"));

        // Список аркушів
        List<String[]> sheets = new ArrayList<>(); // {назва, шлях}
        XmlPullParser p = Ooxml.parser(zip, wbPath);
        if (p == null) throw new IllegalStateException("Пошкоджена книга Excel");
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && Ooxml.local(p).equals("sheet")) {
                String state = Ooxml.attr(p, "state");
                if ("hidden".equals(state) || "veryHidden".equals(state)) continue;
                Ooxml.Rel rel = rels.get(Ooxml.attr(p, "r:id"));
                if (rel != null && zip.getEntry(rel.target) != null)
                    sheets.add(new String[]{Ooxml.attr(p, "name"), rel.target});
            }
        }

        StringBuilder body = new StringBuilder();
        if (sheets.size() > 1) {
            body.append("<div class=\"tabs\">");
            for (int i = 0; i < sheets.size(); i++)
                body.append("<button id=\"b").append(i).append("\" onclick=\"show(").append(i).append(")\"")
                        .append(i == 0 ? " class=\"on\"" : "").append(">")
                        .append(Ooxml.esc(sheets.get(i)[0])).append("</button>");
            body.append("</div>");
        }
        StringBuilder model = new StringBuilder("window.XL=[");
        for (int i = 0; i < sheets.size(); i++) {
            if (i > 0) model.append(',');
            model.append("{\"path\":").append(Json.quote(sheets.get(i)[1])).append(",\"cells\":{");
            curModel = model;
            firstCell = true;
            body.append("<div class=\"sheet\" data-s=\"").append(i).append("\" id=\"s").append(i).append("\"")
                    .append(i == 0 ? "" : " style=\"display:none\"").append(">");
            renderSheet(sheets.get(i)[1], body);
            body.append("</div>");
            model.append("}}");
        }
        model.append("];");
        if (sheets.isEmpty()) body.append("<p class=\"msg\">У книзі немає аркушів</p>");

        String js = "function show(i){var s=document.querySelectorAll('.sheet');"
                + "for(var k=0;k<s.length;k++){s[k].style.display=k==i?'block':'none';"
                + "var b=document.getElementById('b'+k);if(b)b.className=k==i?'on':'';}}";
        return Ooxml.page(CSS, body.toString(), js + model, "/asset/xlsx_edit.js");
    }

    private static final String CSS =
            "body{margin:0;font-family:Roboto,Arial,sans-serif;font-size:13px;background:#fff}"
            + ".tabs{position:sticky;top:0;z-index:5;display:flex;overflow-x:auto;background:#f1f3f4;border-bottom:1px solid #ccc}"
            + ".tabs button{flex:none;border:0;background:none;padding:10px 14px;font-size:14px;color:#444}"
            + ".tabs button.on{color:#107c41;font-weight:bold;border-bottom:3px solid #107c41;background:#fff}"
            + ".sheet{overflow:auto}"
            + "table{border-collapse:collapse;table-layout:fixed}"
            + "td,th{border:1px solid #d4d4d4;padding:2px 4px;white-space:pre-wrap;overflow-wrap:break-word;vertical-align:bottom}"
            + "th{background:#f3f3f3;color:#666;font-weight:normal;text-align:center;position:sticky;top:0}"
            + "th.r{position:sticky;left:0;z-index:1}"
            + "th.c{z-index:2;left:0}"
            + "td.n{text-align:right}"
            + ".msg{padding:16px;color:#666}";

    // ---------- допоміжні таблиці ----------

    private void readShared(String path) throws Exception {
        XmlPullParser p = Ooxml.parser(zip, path);
        if (p == null) return;
        StringBuilder sb = null;
        boolean inT = false;
        int rph = 0;
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String n = Ooxml.local(p);
                if (n.equals("si")) sb = new StringBuilder();
                else if (n.equals("rPh")) rph++;
                else if (n.equals("t")) inT = true;
            } else if (ev == XmlPullParser.END_TAG) {
                String n = Ooxml.local(p);
                if (n.equals("si")) { shared.add(sb == null ? "" : sb.toString()); sb = null; }
                else if (n.equals("rPh")) rph--;
                else if (n.equals("t")) inT = false;
            } else if (ev == XmlPullParser.TEXT && inT && rph == 0 && sb != null) {
                sb.append(p.getText());
            }
        }
    }

    private void readStyles(String path) throws Exception {
        XmlPullParser p = Ooxml.parser(zip, path);
        if (p == null) return;
        boolean inXfs = false;
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String n = Ooxml.local(p);
                if (n.equals("cellXfs")) inXfs = true;
                else if (n.equals("numFmt")) {
                    try { customFmt.put(Integer.parseInt(Ooxml.attr(p, "numFmtId")), Ooxml.attr(p, "formatCode")); }
                    catch (Exception ignored) {}
                } else if (inXfs && n.equals("xf")) {
                    int id = 0;
                    try { id = Integer.parseInt(Ooxml.attr(p, "numFmtId")); } catch (Exception ignored) {}
                    xfNumFmt.add(id);
                }
            } else if (ev == XmlPullParser.END_TAG && Ooxml.local(p).equals("cellXfs")) {
                inXfs = false;
            }
        }
    }

    // ---------- аркуш ----------

    private void renderSheet(String path, StringBuilder out) throws Exception {
        TreeMap<Integer, TreeMap<Integer, Cell>> rows = new TreeMap<>();
        Map<Integer, Integer> widths = new HashMap<>();
        List<int[]> merges = new ArrayList<>();
        int maxR = 0, maxC = 0;
        boolean truncated = false;

        XmlPullParser p = Ooxml.parser(zip, path);
        int curRow = 0, curCol = 0;
        String ref = null, t = null, s = null;
        StringBuilder v = null, inl = null, fb = null;
        boolean inV = false, inIsT = false, inIs = false, inF = false, fShared = false;
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String n = Ooxml.local(p);
                switch (n) {
                    case "row": {
                        String r = Ooxml.attr(p, "r");
                        curRow = r != null ? parseInt(r, curRow + 1) : curRow + 1;
                        curCol = 0;
                        break;
                    }
                    case "c":
                        ref = Ooxml.attr(p, "r"); t = Ooxml.attr(p, "t"); s = Ooxml.attr(p, "s");
                        v = new StringBuilder(); inl = new StringBuilder(); fb = null; fShared = false;
                        break;
                    case "f":
                        inF = true; fb = new StringBuilder();
                        fShared = "shared".equals(Ooxml.attr(p, "t"));
                        break;
                    case "v": inV = true; break;
                    case "is": inIs = true; break;
                    case "t": if (inIs) inIsT = true; break;
                    case "col": {
                        int min = parseInt(Ooxml.attr(p, "min"), 0), max = parseInt(Ooxml.attr(p, "max"), 0);
                        double w;
                        try { w = Double.parseDouble(Ooxml.attr(p, "width")); } catch (Exception e) { w = 0; }
                        boolean hidden = "1".equals(Ooxml.attr(p, "hidden"));
                        int px = hidden ? 0 : (int) Math.round(w * 7 + 5);
                        if (w > 0 || hidden)
                            for (int c = min; c <= Math.min(max, MAX_COLS); c++) widths.put(c, px);
                        break;
                    }
                    case "mergeCell": {
                        int[] m = parseRange(Ooxml.attr(p, "ref"));
                        if (m != null) merges.add(m);
                        break;
                    }
                }
            } else if (ev == XmlPullParser.END_TAG) {
                String n = Ooxml.local(p);
                switch (n) {
                    case "v": inV = false; break;
                    case "f": inF = false; break;
                    case "is": inIs = false; break;
                    case "t": inIsT = false; break;
                    case "c": {
                        int row = curRow, col;
                        if (ref != null) {
                            int[] rc = parseRef(ref);
                            if (rc != null) { row = rc[0]; col = rc[1]; } else col = curCol + 1;
                        } else col = curCol + 1;
                        curCol = col;
                        Cell cell = format(t, s, v.toString(), inl.toString());
                        if (fb != null) {
                            if (cell == null) cell = new Cell("", false);
                            if (fb.length() > 0) cell.f = fb.toString();
                            else if (fShared) cell.sharedDep = true;
                        }
                        if (cell != null) cell.raw = "s".equals(t) || "inlineStr".equals(t) ? cell.text : v.toString();
                        if (cell != null && (!cell.text.isEmpty() || cell.f != null || cell.sharedDep)) {
                            if (row > MAX_ROWS || col > MAX_COLS) truncated = true;
                            else {
                                rows.computeIfAbsent(row, k -> new TreeMap<>()).put(col, cell);
                                if (curModel != null) {
                                    if (!firstCell) curModel.append(',');
                                    firstCell = false;
                                    curModel.append(Json.quote(colName(col) + row)).append(":[")
                                            .append(Json.quote(cell.text)).append(',').append(Json.quote(cell.raw)).append(',')
                                            .append(cell.f == null ? "null" : Json.quote(cell.f)).append(',')
                                            .append(cell.sharedDep ? 1 : 0).append(',').append(cell.num ? 1 : 0).append(']');
                                }
                                maxR = Math.max(maxR, row);
                                maxC = Math.max(maxC, col);
                            }
                        }
                        ref = null;
                        break;
                    }
                }
            } else if (ev == XmlPullParser.TEXT) {
                if (inF && fb != null) fb.append(p.getText());
                else if (inV && v != null) v.append(p.getText());
                else if (inIsT && inl != null) inl.append(p.getText());
            }
        }

        // об'єднані клітинки
        Map<Long, int[]> spans = new HashMap<>();
        Set<Long> covered = new HashSet<>();
        for (int[] m : merges) {
            int r1 = m[0], c1 = m[1], r2 = Math.min(m[2], MAX_ROWS), c2 = Math.min(m[3], MAX_COLS);
            if (r1 > MAX_ROWS || c1 > MAX_COLS) continue;
            spans.put(key(r1, c1), new int[]{r2 - r1 + 1, c2 - c1 + 1});
            for (int r = r1; r <= r2; r++)
                for (int c = c1; c <= c2; c++)
                    if (r != r1 || c != c1) covered.add(key(r, c));
            if (rows.containsKey(r1) && rows.get(r1).containsKey(c1)) {
                maxR = Math.max(maxR, r2);
                maxC = Math.max(maxC, c2);
            }
        }

        // запас порожніх рядків/стовпців для введення нових даних
        maxR = Math.min(MAX_ROWS, Math.max(maxR + 20, 30));
        maxC = Math.min(MAX_COLS, Math.max(maxC + 3, 8));

        out.append("<table><colgroup><col style=\"width:42px\">");
        for (int c = 1; c <= maxC; c++) {
            Integer w = widths.get(c);
            out.append("<col style=\"width:").append(w != null ? w : 69).append("px\">");
        }
        out.append("</colgroup><tr><th class=\"c\"></th>");
        for (int c = 1; c <= maxC; c++) out.append("<th>").append(colName(c)).append("</th>");
        out.append("</tr>");
        for (int r = 1; r <= maxR; r++) {
            TreeMap<Integer, Cell> row = rows.get(r);
            out.append("<tr><th class=\"r\">").append(r).append("</th>");
            for (int c = 1; c <= maxC; c++) {
                long k = key(r, c);
                if (covered.contains(k)) continue;
                Cell cell = row == null ? null : row.get(c);
                out.append("<td data-r=\"").append(colName(c)).append(r).append('"');
                int[] sp = spans.get(k);
                if (sp != null) {
                    if (sp[0] > 1) out.append(" rowspan=\"").append(Math.min(sp[0], maxR - r + 1)).append('"');
                    if (sp[1] > 1) out.append(" colspan=\"").append(Math.min(sp[1], maxC - c + 1)).append('"');
                }
                if (cell != null && cell.num) out.append(" class=\"n\"");
                out.append('>');
                if (cell != null) out.append(Ooxml.esc(cell.text));
                out.append("</td>");
            }
            out.append("</tr>");
        }
        out.append("</table>");
        if (truncated)
            out.append("<p class=\"msg\">Показано лише перші ").append(MAX_ROWS)
                    .append(" рядків і ").append(MAX_COLS).append(" стовпців.</p>");
    }

    private static long key(int r, int c) { return ((long) r << 20) | c; }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    /** "B12" -> {12, 2} */
    static int[] parseRef(String ref) {
        int i = 0, col = 0;
        while (i < ref.length() && Character.isLetter(ref.charAt(i))) {
            col = col * 26 + (Character.toUpperCase(ref.charAt(i)) - 'A' + 1);
            i++;
        }
        if (i == 0 || i == ref.length()) return null;
        try { return new int[]{Integer.parseInt(ref.substring(i).replace("$", "")), col}; }
        catch (Exception e) { return null; }
    }

    private static int[] parseRange(String range) {
        if (range == null) return null;
        String[] ab = range.split(":");
        int[] a = parseRef(ab[0]);
        int[] b = ab.length > 1 ? parseRef(ab[1]) : a;
        if (a == null || b == null) return null;
        return new int[]{Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[0], b[0]), Math.max(a[1], b[1])};
    }

    static String colName(int c) {
        StringBuilder b = new StringBuilder();
        while (c > 0) { int m = (c - 1) % 26; b.insert(0, (char) ('A' + m)); c = (c - 1) / 26; }
        return b.toString();
    }

    // ---------- значення клітинок ----------

    private Cell format(String t, String s, String v, String inline) {
        if (t == null) t = "n";
        switch (t) {
            case "s": {
                int i = parseInt(v.trim(), -1);
                return new Cell(i >= 0 && i < shared.size() ? shared.get(i) : "", false);
            }
            case "inlineStr": return new Cell(inline, false);
            case "b": return new Cell("1".equals(v.trim()) ? "TRUE" : "FALSE", false);
            case "str": case "e": return new Cell(v, false);
            case "d": return new Cell(v.replace('T', ' '), false);
            default: {
                if (v.isEmpty()) return null;
                double d;
                try { d = Double.parseDouble(v); } catch (Exception e) { return new Cell(v, false); }
                int xf = parseInt(s, 0);
                int fmtId = xf >= 0 && xf < xfNumFmt.size() ? xfNumFmt.get(xf) : 0;
                String code = formatCode(fmtId);
                if (isDate(fmtId, code)) return new Cell(formatDate(d, fmtId, code), true);
                return new Cell(formatNumber(v, code), true);
            }
        }
    }

    private String formatCode(int id) {
        String c = customFmt.get(id);
        if (c != null) return c;
        switch (id) {
            case 1: return "0";
            case 2: return "0.00";
            case 3: return "#,##0";
            case 4: return "#,##0.00";
            case 9: return "0%";
            case 10: return "0.00%";
            default: return "General";
        }
    }

    private static String stripCode(String code) {
        // прибираємо текст у лапках, [кольори]/[$...] та екрановані символи
        return code.replaceAll("\"[^\"]*\"", "").replaceAll("\\[[^\\]]*\\]", "").replaceAll("\\\\.", "");
    }

    private static boolean isDate(int id, String code) {
        if ((id >= 14 && id <= 22) || (id >= 45 && id <= 47)) return true;
        if (code == null || code.equalsIgnoreCase("General")) return false;
        String c = stripCode(code).toLowerCase(Locale.ROOT);
        return c.matches(".*[dmyhs].*") && !c.contains("0") && !c.contains("#");
    }

    private static String formatDate(double serial, int id, String code) {
        String c = id >= 18 && id <= 21 || id >= 45 && id <= 47 ? "h:mm" : stripCode(code).toLowerCase(Locale.ROOT);
        boolean hasDate = c.contains("d") || c.contains("y") || (c.contains("m") && !c.contains("h") && !c.contains("s"));
        boolean hasTime = c.contains("h") || c.contains("s");
        if (id == 22) { hasDate = true; hasTime = true; }
        LocalDateTime dt = LocalDateTime.of(1899, 12, 30, 0, 0).plusSeconds(Math.round(serial * 86400));
        String pat = (hasDate ? "dd.MM.yyyy" : "") + (hasDate && hasTime ? " " : "") + (hasTime ? (c.contains("s") ? "HH:mm:ss" : "HH:mm") : "");
        if (pat.isEmpty()) pat = "dd.MM.yyyy";
        return dt.format(DateTimeFormatter.ofPattern(pat));
    }

    private static String formatNumber(String raw, String code) {
        BigDecimal bd;
        try { bd = new BigDecimal(raw.trim()); } catch (Exception e) { return raw; }
        String c = code == null ? "General" : stripCode(code.split(";")[0]);
        boolean percent = c.contains("%");
        if (percent) bd = bd.movePointRight(2);
        boolean group = c.contains("#,##") || c.contains("0,0");
        int dot = c.indexOf('.');
        if (!c.equalsIgnoreCase("General") && (c.contains("0") || c.contains("#")) && !c.toUpperCase(Locale.ROOT).contains("E")) {
            int dec = 0;
            if (dot >= 0) for (int i = dot + 1; i < c.length() && (c.charAt(i) == '0' || c.charAt(i) == '#'); i++) dec++;
            bd = bd.setScale(dec, RoundingMode.HALF_UP);
        } else {
            bd = bd.round(new MathContext(15)).stripTrailingZeros();
            if (bd.scale() < 0) bd = bd.setScale(0);
        }
        String str = bd.toPlainString();
        boolean neg = str.startsWith("-");
        if (neg) str = str.substring(1);
        String ip = str, fp = "";
        int d = str.indexOf('.');
        if (d >= 0) { ip = str.substring(0, d); fp = str.substring(d + 1); }
        if (group && ip.length() > 3) {
            StringBuilder g = new StringBuilder();
            for (int i = 0; i < ip.length(); i++) {
                if (i > 0 && (ip.length() - i) % 3 == 0) g.append(' ');
                g.append(ip.charAt(i));
            }
            ip = g.toString();
        }
        return (neg ? "-" : "") + ip + (fp.isEmpty() ? "" : "," + fp) + (percent ? "%" : "");
    }
}
