package ua.docviewer;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Застосовує зміни клітинок до .xlsx, не чіпаючи стилів, форматів і решти книги. */
final class XlsxEditor {
    static final String S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";

    static void apply(File src, String wbPath, String json, File dst) throws Exception {
        Map<String, Object> edits = Json.obj(Json.obj(Json.parse(json)).get("edits"));
        Map<String, byte[]> replace = new HashMap<>();
        Set<String> remove = new HashSet<>();
        boolean formulas = false;
        try (ZipFile zip = new ZipFile(src)) {
            for (Map.Entry<String, Object> sheet : edits.entrySet()) {
                Map<String, Object> cells = Json.obj(sheet.getValue());
                if (cells.isEmpty() || zip.getEntry(sheet.getKey()) == null) continue;
                Document d = XmlDom.read(zip, sheet.getKey());
                for (Map.Entry<String, Object> c : cells.entrySet()) {
                    Map<String, Object> e = Json.obj(c.getValue());
                    if ("f".equals(e.get("k"))) formulas = true;
                    setCell(d, c.getKey(), e);
                }
                replace.put(sheet.getKey(), XmlDom.write(d));
            }
            if (formulas) dropCalcChain(zip, wbPath, replace, remove);
        }
        ZipRewrite.rewrite(src, dst, replace, remove);
    }

    private static void setCell(Document d, String ref, Map<String, Object> e) {
        int[] rc = XlsxConverter.parseRef(ref);
        if (rc == null) return;
        Element ws = d.getDocumentElement();
        Element data = XmlDom.child(ws, S, "sheetData");
        if (data == null) return;
        String prefix = ws.getPrefix();

        // рядок
        Element row = null, rowBefore = null;
        for (Element r : XmlDom.children(data, S, "row")) {
            int n = parseInt(r.getAttribute("r"));
            if (n == rc[0]) { row = r; break; }
            if (n > rc[0]) { rowBefore = r; break; }
        }
        String k = String.valueOf(e.get("k"));
        if (row == null) {
            if ("e".equals(k)) return;
            row = el(d, prefix, "row");
            row.setAttribute("r", String.valueOf(rc[0]));
            data.insertBefore(row, rowBefore);
        }
        // клітинка
        Element cell = null, cellBefore = null;
        for (Element c : XmlDom.children(row, S, "c")) {
            int[] x = XlsxConverter.parseRef(c.getAttribute("r"));
            if (x == null) continue;
            if (x[1] == rc[1]) { cell = c; break; }
            if (x[1] > rc[1]) { cellBefore = c; break; }
        }
        if (cell == null) {
            if ("e".equals(k)) return;
            cell = el(d, prefix, "c");
            cell.setAttribute("r", ref);
            row.insertBefore(cell, cellBefore);
            // нова клітинка успадковує стиль рядка, якщо він заданий
            if ("1".equals(row.getAttribute("customFormat")) && !row.getAttribute("s").isEmpty())
                cell.setAttribute("s", row.getAttribute("s"));
        }
        row.removeAttribute("spans"); // підказка діапазону могла стати неточною
        // очищаємо значення
        while (cell.getFirstChild() != null) cell.removeChild(cell.getFirstChild());
        cell.removeAttribute("t");

        String v = e.get("v") == null ? null : String.valueOf(e.get("v"));
        switch (k) {
            case "n":
                add(d, prefix, cell, "v", v);
                break;
            case "s": {
                cell.setAttribute("t", "inlineStr");
                Element is = el(d, prefix, "is");
                Element t = el(d, prefix, "t");
                t.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve");
                t.setTextContent(v == null ? "" : v);
                is.appendChild(t);
                cell.appendChild(is);
                break;
            }
            case "f": {
                add(d, prefix, cell, "f", String.valueOf(e.get("f")));
                if (v != null) {
                    if ("s".equals(e.get("vt"))) cell.setAttribute("t", "str");
                    add(d, prefix, cell, "v", v);
                }
                break;
            }
            default: // "e" — порожня
                if (cell.getAttribute("s").isEmpty()) row.removeChild(cell);
        }
    }

    private static Element el(Document d, String prefix, String local) {
        return d.createElementNS(S, prefix == null || prefix.isEmpty() ? local : prefix + ":" + local);
    }

    private static void add(Document d, String prefix, Element parent, String local, String text) {
        Element x = el(d, prefix, local);
        x.setTextContent(text);
        parent.appendChild(x);
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return -1; }
    }

    /** calcChain після зміни формул стає недійсним — прибираємо його й просимо Excel перерахувати книгу. */
    private static void dropCalcChain(ZipFile zip, String wbPath, Map<String, byte[]> replace, Set<String> remove) throws Exception {
        Map<String, Ooxml.Rel> rels = Ooxml.readRels(zip, wbPath);
        String chain = Ooxml.findByType(rels, "/calcChain", null);
        if (chain != null && zip.getEntry(chain) != null) {
            remove.add(chain);
            String relsPath = Ooxml.dir(wbPath) + "_rels/" + Ooxml.fileName(wbPath) + ".rels";
            String r = readText(zip, relsPath);
            if (r != null)
                replace.put(relsPath, r.replaceAll("<Relationship [^>]*calcChain[^>]*/>", "").getBytes(StandardCharsets.UTF_8));
            String ct = readText(zip, "[Content_Types].xml");
            if (ct != null)
                replace.put("[Content_Types].xml",
                        ct.replaceAll("<Override [^>]*calcChain[^>]*/>", "").getBytes(StandardCharsets.UTF_8));
        }
        Document wb = XmlDom.read(zip, wbPath);
        Element root = wb.getDocumentElement();
        Element calc = XmlDom.child(root, S, "calcPr");
        if (calc == null) {
            calc = el(wb, root.getPrefix(), "calcPr");
            calc.setAttribute("calcId", "0");
            String[] after = {"oleSize", "customWorkbookViews", "pivotCaches", "smartTagPr", "smartTagTypes",
                    "webPublishing", "fileRecoveryPr", "webPublishObjects", "extLst"};
            Node before = null;
            for (Node n = root.getFirstChild(); n != null && before == null; n = n.getNextSibling())
                for (String a : after) if (a.equals(n.getLocalName())) { before = n; break; }
            root.insertBefore(calc, before);
        }
        calc.setAttribute("fullCalcOnLoad", "1");
        replace.put(wbPath, XmlDom.write(wb));
    }

    private static String readText(ZipFile zip, String path) throws Exception {
        ZipEntry e = zip.getEntry(path);
        if (e == null) return null;
        try (java.io.InputStream in = zip.getInputStream(e)) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }
}
