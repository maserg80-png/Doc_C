package ua.docviewer;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * Застосовує зміни з редактора до .docx. Змінені абзаци перебудовуються (властивості абзацу та базовий
 * шрифт зберігаються), незмінені — не чіпаються взагалі.
 */
final class DocxEditor {
    static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    static final String R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    static final String MC = "http://schemas.openxmlformats.org/markup-compatibility/2006";

    private static final String[] RPR_ORDER = {"rStyle", "rFonts", "b", "bCs", "i", "iCs", "caps", "smallCaps", "strike",
            "dstrike", "outline", "shadow", "emboss", "imprint", "noProof", "snapToGrid", "vanish", "webHidden", "color",
            "spacing", "w", "kern", "position", "sz", "szCs", "highlight", "u", "effect", "bdr", "shd", "fitText",
            "vertAlign", "rtl", "cs", "em", "lang", "eastAsianLayout", "specVanish", "oMath"};
    private static final String[] PPR_ORDER = {"pStyle", "keepNext", "keepLines", "pageBreakBefore", "framePr",
            "widowControl", "numPr", "suppressLineNumbers", "pBdr", "shd", "tabs", "suppressAutoHyphens", "kinsoku",
            "wordWrap", "overflowPunct", "topLinePunct", "autoSpaceDE", "autoSpaceDN", "bidi", "adjustRightInd",
            "snapToGrid", "spacing", "ind", "contextualSpacing", "mirrorIndents", "suppressOverlap", "jc",
            "textDirection", "textAlignment", "textboxTightWrap", "outlineLvl", "divId", "cnfStyle", "rPr", "sectPr",
            "pPrChange"};
    private static final Set<String> FORMAT_TAGS = new HashSet<>(java.util.Arrays.asList(
            "b", "bCs", "i", "iCs", "u", "strike", "dstrike", "color", "sz", "szCs", "highlight", "shd", "vertAlign",
            "ins", "del", "rPrChange"));

    private final Document dom;
    private final List<Element> ps = new ArrayList<>(), tcs = new ArrayList<>(), tbls = new ArrayList<>();
    private final Map<Integer, String> headingStyle = new HashMap<>();

    private DocxEditor(Document dom) { this.dom = dom; }

    static void apply(File src, String docPath, String json, File dst) throws Exception {
        Map<String, Object> state = Json.obj(Json.parse(json));
        Map<String, byte[]> replace = new HashMap<>();
        try (ZipFile zip = new ZipFile(src)) {
            DocxEditor ed = new DocxEditor(XmlDom.read(zip, docPath));
            Map<String, Ooxml.Rel> rels = Ooxml.readRels(zip, docPath);
            String stylesPath = Ooxml.findByType(rels, "/styles", Ooxml.dir(docPath) + "styles.xml");
            if (zip.getEntry(stylesPath) != null) ed.readStyles(XmlDom.read(zip, stylesPath));
            ed.run(state);
            replace.put(docPath, XmlDom.write(ed.dom));
        }
        ZipRewrite.rewrite(src, dst, replace, null);
    }

    // ---------- індексація (той самий порядок, що й у DocxConverter) ----------

    private void index(Node n) {
        for (Node c = n.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (c.getNodeType() != Node.ELEMENT_NODE) continue;
            Element e = (Element) c;
            if (MC.equals(e.getNamespaceURI()) && "Fallback".equals(e.getLocalName())) continue;
            if (W.equals(e.getNamespaceURI())) {
                switch (e.getLocalName()) {
                    case "p": ps.add(e); break;
                    case "tc": tcs.add(e); break;
                    case "tbl": tbls.add(e); break;
                    case "instrText": case "delText": continue;
                }
            }
            index(e);
        }
    }

    private void readStyles(Document styles) {
        Pattern h = Pattern.compile("^heading\\s*(\\d)$");
        for (Element st : XmlDom.children(styles.getDocumentElement(), W, "style")) {
            String id = st.getAttributeNS(W, "styleId");
            Element name = XmlDom.child(st, W, "name");
            if (name == null || id.isEmpty()) continue;
            String n = name.getAttributeNS(W, "val").toLowerCase(Locale.ROOT);
            Matcher m = h.matcher(n);
            if (m.matches()) headingStyle.putIfAbsent(Integer.parseInt(m.group(1)), id);
        }
    }

    private Element w(String local) {
        return dom.createElementNS(W, "w:" + local);
    }

    private static boolean attached(Node n) {
        while (n != null) {
            if (n.getNodeType() == Node.DOCUMENT_NODE) return true;
            n = n.getParentNode();
        }
        return false;
    }

    private static boolean inTextbox(Node n) {
        for (Node p = n.getParentNode(); p != null; p = p.getParentNode())
            if (W.equals(p.getNamespaceURI()) && "txbxContent".equals(p.getLocalName())) return true;
        return false;
    }

    // ---------- основна логіка ----------

    private void run(Map<String, Object> state) {
        index(dom.getDocumentElement());
        Element body = XmlDom.child(dom.getDocumentElement(), W, "body");

        // 1. Видалені таблиці
        Set<Integer> tablesLeft = new HashSet<>();
        for (Object o : Json.arr(state.get("tables"))) tablesLeft.add(Json.num(o, -1));
        for (int i = 0; i < tbls.size(); i++) {
            Element t = tbls.get(i);
            if (!tablesLeft.contains(i) && attached(t) && !inTextbox(t)) t.getParentNode().removeChild(t);
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (Object o : Json.arr(state.get("paras"))) items.add(Json.obj(o));

        // Перший наявний абзац кожного контейнера — щоб вставляти нові абзаци перед ним
        Map<Integer, Element> firstExisting = new HashMap<>();
        Set<Integer> present = new HashSet<>();
        for (Map<String, Object> it : items) {
            int pi = Json.num(it.get("pi"), -1), c = Json.num(it.get("c"), -1);
            if (pi >= 0 && pi < ps.size()) {
                present.add(pi);
                firstExisting.putIfAbsent(c, ps.get(pi));
            }
        }
        // Початкові runs кожного абзацу — до будь-яких змін
        Map<Element, List<Element>> runsByPara = new HashMap<>();
        for (Element p : ps) runsByPara.put(p, collectRuns(p));

        // 2. Зміни та нові абзаци
        Map<Integer, Element> last = new HashMap<>();
        for (Map<String, Object> it : items) {
            int pi = Json.num(it.get("pi"), -1), c = Json.num(it.get("c"), -1);
            Element p;
            if (pi >= 0 && pi < ps.size()) {
                p = ps.get(pi);
                if (!attached(p)) continue;
                if (it.containsKey("runs")) rebuild(p, Json.arr(it.get("runs")), runsByPara.get(p), p);
            } else {
                int ref = Json.num(it.get("ref"), -1);
                Element refP = ref >= 0 && ref < ps.size() ? ps.get(ref) : null;
                p = w("p");
                if (refP != null) {
                    Element rpp = XmlDom.child(refP, W, "pPr");
                    if (rpp != null) {
                        Element copy = (Element) rpp.cloneNode(true);
                        Element sect = XmlDom.child(copy, W, "sectPr");
                        if (sect != null) copy.removeChild(sect);
                        Element chg = XmlDom.child(copy, W, "pPrChange");
                        if (chg != null) copy.removeChild(chg);
                        p.appendChild(copy);
                    }
                }
                Element prev = last.get(c);
                if (prev != null && attached(prev)) {
                    prev.getParentNode().insertBefore(p, prev.getNextSibling());
                } else if (firstExisting.get(c) != null && attached(firstExisting.get(c))) {
                    Element f = firstExisting.get(c);
                    f.getParentNode().insertBefore(p, f);
                } else if (c >= 0 && c < tcs.size()) {
                    tcs.get(c).appendChild(p);
                } else if (body != null) {
                    Element sect = XmlDom.child(body, W, "sectPr");
                    body.insertBefore(p, sect);
                } else continue;
                rebuild(p, Json.arr(it.get("runs")), refP != null ? runsByPara.get(refP) : new ArrayList<>(), refP);
            }
            if (it.containsKey("align")) setAlign(p, Json.str(it.get("align")));
            if (it.containsKey("h")) setHeading(p, Json.num(it.get("h"), 0));
            last.put(c, p);
        }

        // 3. Видалені абзаци
        for (int i = 0; i < ps.size(); i++) {
            Element p = ps.get(i);
            if (present.contains(i) || !attached(p) || inTextbox(p)) continue;
            Element pPr = XmlDom.child(p, W, "pPr");
            if (pPr != null && XmlDom.child(pPr, W, "sectPr") != null) {
                // абзац із розривом розділу видаляти не можна — лише очищаємо
                for (Node n = p.getFirstChild(); n != null; ) {
                    Node nx = n.getNextSibling();
                    if (n != pPr) p.removeChild(n);
                    n = nx;
                }
            } else p.getParentNode().removeChild(p);
        }

        // 4. Кожна клітинка таблиці мусить містити хоча б один абзац
        for (Element tc : tcs) {
            if (!attached(tc)) continue;
            if (XmlDom.children(tc, W, "p").isEmpty() && XmlDom.children(tc, W, "tbl").isEmpty())
                tc.appendChild(w("p"));
        }
    }

    /** Усі w:r, найближчий абзац яких — p (у порядку документа, без mc:Fallback). */
    private List<Element> collectRuns(Element p) {
        List<Element> out = new ArrayList<>();
        collectRuns(p, out);
        return out;
    }

    private void collectRuns(Node n, List<Element> out) {
        for (Node c = n.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (c.getNodeType() != Node.ELEMENT_NODE) continue;
            Element e = (Element) c;
            if (MC.equals(e.getNamespaceURI()) && "Fallback".equals(e.getLocalName())) continue;
            if (W.equals(e.getNamespaceURI())) {
                String ln = e.getLocalName();
                if (ln.equals("p") || ln.equals("instrText") || ln.equals("delText")) continue;
                if (ln.equals("r")) {
                    out.add(e); // runs вкладених абзаців (написи) належать тим абзацам
                    continue;
                }
            }
            collectRuns(e, out);
        }
    }

    private Element baseRPr(List<Element> origRuns, Element refP) {
        if (origRuns != null) {
            for (Element r : origRuns) {
                for (Element t : XmlDom.children(r, W, "t")) {
                    if (!t.getTextContent().isEmpty()) {
                        Element rpr = XmlDom.child(r, W, "rPr");
                        return rpr == null ? null : (Element) rpr.cloneNode(true);
                    }
                }
            }
        }
        if (refP != null) {
            Element pPr = XmlDom.child(refP, W, "pPr");
            Element rpr = pPr == null ? null : XmlDom.child(pPr, W, "rPr");
            if (rpr != null) {
                Element c = w("rPr");
                for (Node n = rpr.getFirstChild(); n != null; n = n.getNextSibling())
                    c.appendChild(n.cloneNode(true));
                return c;
            }
        }
        return null;
    }

    private void rebuild(Element p, List<Object> runs, List<Element> origRuns, Element refP) {
        Element base = baseRPr(origRuns, refP);
        if (base != null) {
            for (Node n = base.getFirstChild(); n != null; ) {
                Node nx = n.getNextSibling();
                if (n.getNodeType() != Node.ELEMENT_NODE || FORMAT_TAGS.contains(n.getLocalName())) base.removeChild(n);
                n = nx;
            }
        }
        // очищаємо абзац (крім pPr); об'єкти (малюнки) заберемо з origRuns
        for (Node n = p.getFirstChild(); n != null; ) {
            Node nx = n.getNextSibling();
            if (!(n.getNodeType() == Node.ELEMENT_NODE && "pPr".equals(n.getLocalName()))) p.removeChild(n);
            n = nx;
        }
        Element target = p;
        for (Object o : runs) {
            Map<String, Object> r = Json.obj(o);
            if (r.containsKey("keep")) {
                int ri = Json.num(r.get("keep"), -1);
                if (origRuns != null && ri >= 0 && ri < origRuns.size() && origRuns.get(ri).getParentNode() == null)
                    target.appendChild(origRuns.get(ri));
                else if (origRuns != null && ri >= 0 && ri < origRuns.size())
                    target.appendChild(origRuns.get(ri).cloneNode(true));
            } else if (r.containsKey("ls")) {
                Element h = w("hyperlink");
                h.setAttributeNS(R, "r:id", Json.str(r.get("ls")));
                p.appendChild(h);
                target = h;
            } else if (r.containsKey("le")) {
                target = p;
            } else if (r.containsKey("br")) {
                Element run = w("r");
                if (base != null) run.appendChild(base.cloneNode(true));
                run.appendChild(w("br"));
                target.appendChild(run);
            } else if (r.containsKey("t")) {
                String text = Json.str(r.get("t"));
                if (text.isEmpty()) continue;
                Element run = w("r");
                Element rpr = base != null ? (Element) base.cloneNode(true) : w("rPr");
                applyFormat(rpr, r);
                if (rpr.hasChildNodes()) run.appendChild(rpr);
                StringBuilder seg = new StringBuilder();
                for (int i = 0; i < text.length(); i++) {
                    char ch = text.charAt(i);
                    if (ch == '\t' || ch == ' ' || ch == '\n') {
                        addT(run, seg);
                        run.appendChild(w(ch == '\n' ? "br" : "tab"));
                    } else seg.append(ch);
                }
                addT(run, seg);
                target.appendChild(run);
            }
        }
    }

    private void addT(Element run, StringBuilder seg) {
        if (seg.length() == 0) return;
        Element t = w("t");
        t.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve");
        t.setTextContent(seg.toString());
        run.appendChild(t);
        seg.setLength(0);
    }

    private void applyFormat(Element rpr, Map<String, Object> r) {
        if (r.containsKey("b")) put(rpr, "b", Json.num(r.get("b"), 0) == 1 ? null : "0", RPR_ORDER);
        if (r.containsKey("i")) put(rpr, "i", Json.num(r.get("i"), 0) == 1 ? null : "0", RPR_ORDER);
        if (r.containsKey("s")) put(rpr, "strike", null, RPR_ORDER);
        if (r.containsKey("u")) put(rpr, "u", "single", RPR_ORDER);
        String col = Json.str(r.get("col"));
        if (col != null && col.matches("[0-9A-F]{6}")) put(rpr, "color", col, RPR_ORDER);
        if (r.containsKey("sz")) {
            String v = String.valueOf(Math.max(2, Json.num(r.get("sz"), 22)));
            put(rpr, "sz", v, RPR_ORDER);
            put(rpr, "szCs", v, RPR_ORDER);
        }
        String bg = Json.str(r.get("bg"));
        if (bg != null && bg.matches("[0-9A-F]{6}")) {
            String name = null;
            for (String[] h : DocxConverter.HIGHLIGHTS) if (h[1].equals(bg)) name = h[0];
            if (name != null) put(rpr, "highlight", name, RPR_ORDER);
            else {
                Element shd = put(rpr, "shd", "clear", RPR_ORDER);
                shd.setAttributeNS(W, "w:color", "auto");
                shd.setAttributeNS(W, "w:fill", bg);
            }
        }
        String va = Json.str(r.get("va"));
        if (va != null) put(rpr, "vertAlign", va.equals("sup") ? "superscript" : "subscript", RPR_ORDER);
    }

    /** Створює/замінює дочірній елемент із правильною позицією згідно зі схемою. */
    private Element put(Element parent, String local, String val, String[] order) {
        Element old = XmlDom.child(parent, W, local);
        if (old != null) parent.removeChild(old);
        Element e = w(local);
        if (val != null) e.setAttributeNS(W, "w:val", val);
        int idx = indexOf(order, local);
        Node before = null;
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() != Node.ELEMENT_NODE) continue;
            int k = indexOf(order, n.getLocalName());
            if (k > idx) { before = n; break; }
        }
        parent.insertBefore(e, before);
        return e;
    }

    private static int indexOf(String[] a, String v) {
        for (int i = 0; i < a.length; i++) if (a[i].equals(v)) return i;
        return a.length;
    }

    private Element pPr(Element p) {
        Element pPr = XmlDom.child(p, W, "pPr");
        if (pPr == null) {
            pPr = w("pPr");
            p.insertBefore(pPr, p.getFirstChild());
        }
        return pPr;
    }

    private void setAlign(Element p, String a) {
        if (a == null) return;
        String v;
        switch (a) {
            case "center": v = "center"; break;
            case "right": v = "right"; break;
            case "both": v = "both"; break;
            default: v = "left";
        }
        put(pPr(p), "jc", v, PPR_ORDER);
    }

    private void setHeading(Element p, int h) {
        Element pPr = pPr(p);
        if (h <= 0) {
            Element st = XmlDom.child(pPr, W, "pStyle");
            if (st != null) pPr.removeChild(st);
            return;
        }
        String id = headingStyle.get(h);
        if (id != null) {
            put(pPr, "pStyle", id, PPR_ORDER);
        } else {
            // у документі немає стилю заголовка — імітуємо: жирний і більший шрифт через властивості знака
            put(pPr, "outlineLvl", String.valueOf(h - 1), PPR_ORDER);
            int sz = h == 1 ? 32 : h == 2 ? 28 : 26;
            for (Element r : XmlDom.children(p, W, "r")) {
                Element rpr = XmlDom.child(r, W, "rPr");
                if (rpr == null) { rpr = w("rPr"); r.insertBefore(rpr, r.getFirstChild()); }
                put(rpr, "b", null, RPR_ORDER);
                put(rpr, "sz", String.valueOf(sz), RPR_ORDER);
                put(rpr, "szCs", String.valueOf(sz), RPR_ORDER);
            }
        }
    }
}
