package ua.docviewer;

import org.xmlpull.v1.XmlPullParser;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Перетворює .docx у HTML: абзаци, заголовки, жирний/курсив/підкреслення, кольори, списки, таблиці, зображення, посилання. */
final class DocxConverter {

    private static class Box { final StringBuilder buf = new StringBuilder(); }
    private static final class Para extends Box { String style, align, numId; int ilvl, pi, runCount; }
    private static final class Run extends Box { boolean b, i, u, s, obj; String color, highlight, vert; int sz, ri = -1; }
    private static final class Td { final StringBuilder buf; final int pos; Td(StringBuilder b, int p) { buf = b; pos = p; } }

    private final ZipFile zip;
    private final String docPath;
    private Map<String, Ooxml.Rel> rels;

    private final Map<String, Integer> headingByStyle = new HashMap<>();
    private final Map<String, String> numByStyle = new HashMap<>();
    private final Map<String, Integer> ilvlByStyle = new HashMap<>();
    private final Map<String, String> numToAbstract = new HashMap<>();
    private final Map<String, String[]> absFmt = new HashMap<>();
    private final Map<String, String[]> absText = new HashMap<>();
    private final Map<String, int[]> absStart = new HashMap<>();
    private final Map<String, int[]> counters = new HashMap<>();

    private final StringBuilder out = new StringBuilder();
    private final Deque<Box> boxes = new ArrayDeque<>();
    private final Deque<Td> tds = new ArrayDeque<>();
    private int paraIdx, tcIdx, tblIdx;

    DocxConverter(ZipFile zip, String docPath) {
        this.zip = zip;
        this.docPath = docPath;
    }

    String convert() throws Exception {
        rels = Ooxml.readRels(zip, docPath);
        String dir = Ooxml.dir(docPath);
        readStyles(Ooxml.findByType(rels, "/styles", dir + "styles.xml"));
        readNumbering(Ooxml.findByType(rels, "/numbering", dir + "numbering.xml"));
        parseBody();
        return Ooxml.page(CSS, "<div class=\"doc\" id=\"doc\">" + out + "</div>",
                null, "/asset/docx_edit.js");
    }

    private static final String CSS =
            "body{margin:0;background:#e9e9e9;font-family:'Times New Roman',serif;font-size:12pt;color:#000;}"
            + ".doc{background:#fff;margin:8px;padding:16px 14px;box-shadow:0 1px 3px rgba(0,0,0,.3);"
            + "overflow-wrap:break-word;line-height:1.3}"
            + ".p{margin:0 0 .35em 0;min-height:1em}"
            + ".h1{font-size:1.6em;font-weight:bold;margin:.6em 0 .3em}"
            + ".h2{font-size:1.35em;font-weight:bold;margin:.5em 0 .3em}"
            + ".h3{font-size:1.2em;font-weight:bold;margin:.4em 0 .2em}"
            + ".h4,.h5,.h6{font-weight:bold;margin:.3em 0 .2em}"
            + ".tw{overflow-x:auto;margin:.4em 0}"
            + "table{border-collapse:collapse}"
            + "td{border:1px solid #888;padding:3px 5px;vertical-align:top;min-width:2em}"
            + "td .p{margin:0}"
            + "img{max-width:100%;height:auto}"
            + "a{color:#1a5fd0}";

    // ---------- стилі та нумерація ----------

    private static final Pattern HEADING = Pattern.compile("^heading\\s*(\\d)$");

    private void readStyles(String path) throws Exception {
        XmlPullParser p = Ooxml.parser(zip, path);
        if (p == null) return;
        String id = null;
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev != XmlPullParser.START_TAG) continue;
            String n = p.getName();
            if (n.equals("w:style")) {
                id = Ooxml.attr(p, "w:styleId");
            } else if (id != null && n.equals("w:name")) {
                String name = String.valueOf(Ooxml.attr(p, "w:val")).toLowerCase(Locale.ROOT);
                Matcher m = HEADING.matcher(name);
                if (m.matches()) headingByStyle.put(id, Integer.parseInt(m.group(1)));
                else if (name.equals("title")) headingByStyle.put(id, 1);
            } else if (id != null && n.equals("w:numId")) {
                numByStyle.put(id, Ooxml.attr(p, "w:val"));
            } else if (id != null && n.equals("w:ilvl")) {
                ilvlByStyle.put(id, parseInt(Ooxml.attr(p, "w:val"), 0));
            } else if (id != null && n.equals("w:outlineLvl") && !headingByStyle.containsKey(id)) {
                try { headingByStyle.put(id, Integer.parseInt(Ooxml.attr(p, "w:val")) + 1); } catch (Exception ignored) {}
            }
        }
    }

    private void readNumbering(String path) throws Exception {
        XmlPullParser p = Ooxml.parser(zip, path);
        if (p == null) return;
        String abs = null, num = null;
        int lvl = 0;
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.END_TAG) {
                if (p.getName().equals("w:abstractNum")) abs = null;
                else if (p.getName().equals("w:num")) num = null;
                continue;
            }
            if (ev != XmlPullParser.START_TAG) continue;
            String n = p.getName();
            String val = Ooxml.attr(p, "w:val");
            switch (n) {
                case "w:abstractNum":
                    abs = Ooxml.attr(p, "w:abstractNumId");
                    absFmt.put(abs, new String[9]);
                    absText.put(abs, new String[9]);
                    int[] st = new int[9];
                    java.util.Arrays.fill(st, 1);
                    absStart.put(abs, st);
                    break;
                case "w:lvl":
                    lvl = parseInt(Ooxml.attr(p, "w:ilvl"), 0);
                    if (lvl < 0 || lvl > 8) lvl = 0;
                    break;
                case "w:start":
                    if (abs != null) absStart.get(abs)[lvl] = parseInt(val, 1);
                    break;
                case "w:numFmt":
                    if (abs != null) absFmt.get(abs)[lvl] = val;
                    break;
                case "w:lvlText":
                    if (abs != null) absText.get(abs)[lvl] = val;
                    break;
                case "w:num":
                    num = Ooxml.attr(p, "w:numId");
                    break;
                case "w:abstractNumId":
                    if (num != null) numToAbstract.put(num, val);
                    break;
            }
        }
    }

    private String listLabel(String numId, int ilvl) {
        if (ilvl < 0 || ilvl > 8) ilvl = 0;
        String abs = numToAbstract.get(numId);
        int[] c = counters.computeIfAbsent(numId, k -> new int[9]);
        c[ilvl]++;
        for (int j = ilvl + 1; j < 9; j++) c[j] = 0;
        if (abs == null || absFmt.get(abs) == null) return "•";
        String fmt = absFmt.get(abs)[ilvl];
        if (fmt == null || fmt.equals("bullet") || fmt.equals("none")) return "•";
        String text = absText.get(abs)[ilvl];
        if (text == null) text = "%" + (ilvl + 1) + ".";
        int[] start = absStart.get(abs);
        String[] fmts = absFmt.get(abs);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '%' && i + 1 < text.length() && Character.isDigit(text.charAt(i + 1))) {
                int k = text.charAt(i + 1) - '1';
                if (k >= 0 && k < 9) {
                    int v = start[k] + Math.max(c[k], 1) - 1;
                    sb.append(formatNum(v, fmts[k]));
                }
                i++;
            } else sb.append(ch);
        }
        return sb.toString();
    }

    private static String formatNum(int v, String fmt) {
        if (fmt == null) return String.valueOf(v);
        switch (fmt) {
            case "lowerLetter": return letters(v).toLowerCase(Locale.ROOT);
            case "upperLetter": return letters(v);
            case "lowerRoman": return roman(v).toLowerCase(Locale.ROOT);
            case "upperRoman": return roman(v);
            case "decimalZero": return v < 10 ? "0" + v : String.valueOf(v);
            default: return String.valueOf(v);
        }
    }

    private static String letters(int v) {
        if (v <= 0) return String.valueOf(v);
        char c = (char) ('A' + (v - 1) % 26);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i <= (v - 1) / 26; i++) b.append(c); // String.repeat немає на Android 10
        return b.toString();
    }

    private static String roman(int v) {
        if (v <= 0 || v >= 4000) return String.valueOf(v);
        int[] n = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
        String[] s = {"M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I"};
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n.length; i++) while (v >= n[i]) { b.append(s[i]); v -= n[i]; }
        return b.toString();
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    // ---------- тіло документа ----------

    private StringBuilder cur() {
        return boxes.isEmpty() ? out : boxes.peek().buf;
    }

    private void append(String html) {
        cur().append(html);
    }

    private static boolean on(String val) {
        return val == null || !(val.equals("0") || val.equals("false") || val.equals("off") || val.equals("none"));
    }

    private void parseBody() throws Exception {
        XmlPullParser p = Ooxml.parser(zip, docPath);
        if (p == null) throw new IllegalStateException("Пошкоджений документ Word");
        List<String> stack = new ArrayList<>();
        int skip = 0;
        long extentCx = 0;
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String n = p.getName();
                if (skip > 0) { skip++; continue; }
                // mc:Fallback дублює вміст mc:Choice; instrText/delText — службовий та видалений текст
                if (n.equals("w:instrText") && boxes.peek() instanceof Run) ((Run) boxes.peek()).obj = true;
                if (n.equals("mc:Fallback") || n.equals("w:instrText") || n.equals("w:delText")) { skip = 1; continue; }
                stack.add(n);
                int sz = stack.size();
                String parent = sz > 1 ? stack.get(sz - 2) : "";
                String grand = sz > 2 ? stack.get(sz - 3) : "";
                String val = Ooxml.attr(p, "w:val");
                Box top = boxes.peek();

                if (parent.equals("w:pPr") && top instanceof Para) {
                    Para pa = (Para) top;
                    if (n.equals("w:pStyle")) pa.style = val;
                    else if (n.equals("w:jc")) pa.align = val;
                } else if (parent.equals("w:numPr") && top instanceof Para) {
                    Para pa = (Para) top;
                    if (n.equals("w:ilvl")) pa.ilvl = parseInt(val, 0);
                    else if (n.equals("w:numId")) pa.numId = val;
                } else if (parent.equals("w:rPr") && grand.equals("w:r") && top instanceof Run) {
                    Run r = (Run) top;
                    switch (n) {
                        case "w:b": r.b = on(val); break;
                        case "w:i": r.i = on(val); break;
                        case "w:u": r.u = on(val); break;
                        case "w:strike": case "w:dstrike": r.s = on(val); break;
                        case "w:color": if (val != null && !val.equals("auto") && val.matches("[0-9A-Fa-f]{6}")) r.color = val; break;
                        case "w:sz": r.sz = parseInt(val, 0); break;
                        case "w:highlight": r.highlight = val; break;
                        case "w:vertAlign": r.vert = val; break;
                    }
                } else if (parent.equals("w:tcPr") && !tds.isEmpty()) {
                    Td td = tds.peek();
                    if (n.equals("w:gridSpan") && parseInt(val, 1) > 1)
                        td.buf.insert(td.pos, " colspan=\"" + parseInt(val, 1) + "\"");
                    else if (n.equals("w:shd")) {
                        String fill = Ooxml.attr(p, "w:fill");
                        if (fill != null && fill.matches("[0-9A-Fa-f]{6}"))
                            td.buf.insert(td.pos, " style=\"background:#" + fill + "\"");
                    }
                } else {
                    switch (n) {
                        case "w:p": { Para pa = new Para(); pa.pi = paraIdx++; boxes.push(pa); break; }
                        case "w:r": {
                            Run r = new Run();
                            for (Box bx : boxes) if (bx instanceof Para) { r.ri = ((Para) bx).runCount++; break; }
                            boxes.push(r);
                            break;
                        }
                        case "w:drawing": case "w:pict": case "w:object": case "mc:AlternateContent":
                        case "w:fldChar": case "w:footnoteReference": case "w:endnoteReference":
                        case "w:commentReference": case "w:sym": case "w:ptab": case "w:separator":
                            if (parent.equals("w:r") && top instanceof Run) ((Run) top).obj = true;
                            break;
                        case "w:tab": if (parent.equals("w:r")) append("&emsp;"); break;
                        case "w:br": case "w:cr": if (parent.equals("w:r")) append("<br>"); break;
                        case "w:noBreakHyphen": append("-"); break;
                        case "w:hyperlink": {
                            Ooxml.Rel rel = rels.get(Ooxml.attr(p, "r:id"));
                            if (rel != null && rel.external) append("<a href=\"" + Ooxml.esc(rel.target) + "\" data-rid=\""
                                    + Ooxml.esc(rel.id) + "\">");
                            else append("<a>");
                            break;
                        }
                        case "wp:extent": {
                            try { extentCx = Long.parseLong(Ooxml.attr(p, "cx")); } catch (Exception e) { extentCx = 0; }
                            break;
                        }
                        case "a:blip": image(Ooxml.attr(p, "r:embed"), extentCx); break;
                        case "v:imagedata": image(Ooxml.attr(p, "r:id"), 0); break;
                        case "w:tbl": append("<div class=\"tw\" data-ti=\"" + (tblIdx++) + "\"><table>"); break;
                        case "w:tr": append("<tr>"); break;
                        case "w:tc": {
                            StringBuilder b = cur();
                            b.append("<td data-tci=\"").append(tcIdx++).append('"');
                            tds.push(new Td(b, b.length()));
                            b.append(">");
                            break;
                        }
                    }
                }
            } else if (ev == XmlPullParser.END_TAG) {
                if (skip > 0) { skip--; continue; }
                if (stack.isEmpty()) continue;
                String n = stack.remove(stack.size() - 1);
                switch (n) {
                    case "w:r":
                        if (boxes.peek() instanceof Run) { Run r = (Run) boxes.pop(); append(renderRun(r)); }
                        break;
                    case "w:p":
                        if (boxes.peek() instanceof Para) { Para pa = (Para) boxes.pop(); append(renderPara(pa)); }
                        break;
                    case "w:hyperlink": append("</a>"); break;
                    case "w:tbl": append("</table></div>"); break;
                    case "w:tr": append("</tr>"); break;
                    case "w:tc": if (!tds.isEmpty()) tds.pop(); append("</td>"); break;
                    case "wp:inline": case "wp:anchor": extentCx = 0; break;
                }
            } else if (ev == XmlPullParser.TEXT && skip == 0 && !stack.isEmpty()
                    && stack.get(stack.size() - 1).equals("w:t")) {
                append(Ooxml.esc(p.getText()));
            }
        }
    }

    private void image(String relId, long cx) {
        if (relId == null) return;
        Ooxml.Rel rel = rels.get(relId);
        if (rel == null || rel.external) return;
        String lower = rel.target.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".emf") || lower.endsWith(".wmf")) {
            append("<span style=\"color:#888\">[зображення]</span>");
            return;
        }
        String w = cx > 0 ? " style=\"width:" + Math.max(8, cx / 9525) + "px\"" : "";
        append("<img src=\"" + Ooxml.zipUrl(rel.target) + "\"" + w + ">");
    }

    /** Точні кольори виділення Word (потрібні, щоб при збереженні повернути назву кольору). */
    static final String[][] HIGHLIGHTS = {
            {"yellow", "FFFF00"}, {"green", "00FF00"}, {"cyan", "00FFFF"}, {"magenta", "FF00FF"},
            {"blue", "0000FF"}, {"red", "FF0000"}, {"darkBlue", "000080"}, {"darkCyan", "008080"},
            {"darkGreen", "008000"}, {"darkMagenta", "800080"}, {"darkRed", "800000"}, {"darkYellow", "808000"},
            {"darkGray", "808080"}, {"lightGray", "C0C0C0"}, {"black", "000000"}, {"white", "FFFFFF"}};

    private static String highlightCss(String h) {
        if (h == null || h.equals("none")) return null;
        for (String[] e : HIGHLIGHTS) if (e[0].equals(h)) return "#" + e[1];
        return null;
    }

    private static String renderRun(Run r) {
        if (r.obj) // малюнок/фігура: при редагуванні переноситься як є
            return "<span data-keep=\"" + r.ri + "\" contenteditable=\"false\">" + r.buf + "</span>";
        if (r.buf.length() == 0) return "";
        StringBuilder st = new StringBuilder();
        if (r.b) st.append("font-weight:bold;");
        if (r.i) st.append("font-style:italic;");
        if (r.u || r.s) st.append("text-decoration:").append(r.u ? "underline " : "").append(r.s ? "line-through" : "").append(';');
        if (r.color != null) st.append("color:#").append(r.color).append(';');
        if (r.sz > 0) st.append("font-size:").append(r.sz / 2.0).append("pt;");
        String hl = highlightCss(r.highlight);
        if (hl != null) st.append("background:").append(hl).append(';');
        String inner = r.buf.toString();
        if ("superscript".equals(r.vert)) inner = "<sup>" + inner + "</sup>";
        else if ("subscript".equals(r.vert)) inner = "<sub>" + inner + "</sub>";
        return st.length() == 0 ? inner : "<span style=\"" + st + "\">" + inner + "</span>";
    }

    private String renderPara(Para pa) {
        Integer h = pa.style == null ? null : headingByStyle.get(pa.style);
        String cls = h != null && h > 0 ? "p h" + Math.min(h, 6) : "p";
        StringBuilder st = new StringBuilder();
        if (pa.align != null) {
            switch (pa.align) {
                case "center": st.append("text-align:center;"); break;
                case "right": case "end": st.append("text-align:right;"); break;
                case "both": case "distribute": st.append("text-align:justify;"); break;
            }
        }
        String label = "";
        if (pa.numId == null && pa.style != null && numByStyle.containsKey(pa.style)) {
            pa.numId = numByStyle.get(pa.style);
            Integer lv = ilvlByStyle.get(pa.style);
            if (lv != null) pa.ilvl = lv;
        }
        if (pa.numId != null && !pa.numId.equals("0")) {
            label = "<span class=\"n\" contenteditable=\"false\">" + Ooxml.esc(listLabel(pa.numId, pa.ilvl)) + "&ensp;</span>";
            double pad = 1.6 + Math.max(0, pa.ilvl) * 1.4;
            st.append("padding-left:").append(pad).append("em;text-indent:-1.3em;");
        }
        String content = pa.buf.length() == 0 ? label + "<br>" : label + pa.buf;
        return "<div class=\"" + cls + "\" data-pi=\"" + pa.pi + "\"" + (st.length() > 0 ? " style=\"" + st + "\"" : "")
                + ">" + content + "</div>";
    }
}
