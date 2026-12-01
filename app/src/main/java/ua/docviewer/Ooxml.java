package ua.docviewer;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Спільні утиліти для форматів Office Open XML (.docx, .xlsx) та HTML. */
final class Ooxml {
    private Ooxml() {}

    static final class Rel {
        final String id, type, target;
        final boolean external;
        Rel(String id, String type, String target, boolean external) {
            this.id = id; this.type = type; this.target = target; this.external = external;
        }
    }

    /** Парсер без обробки просторів імен: імена елементів виглядають як "w:p", атрибути як "w:val". */
    static XmlPullParser parser(ZipFile zip, String path) throws Exception {
        ZipEntry e = zip.getEntry(path);
        if (e == null) return null;
        InputStream in = zip.getInputStream(e);
        XmlPullParser p = Xml.newPullParser();
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        p.setInput(in, null);
        return p;
    }

    /** Ім'я елемента без префікса простору імен ("x:row" -> "row"). */
    static String local(XmlPullParser p) {
        String n = p.getName();
        int i = n.indexOf(':');
        return i < 0 ? n : n.substring(i + 1);
    }

    static String attr(XmlPullParser p, String name) {
        return p.getAttributeValue(null, name);
    }

    static String dir(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? "" : path.substring(0, i + 1);
    }

    static String fileName(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }

    /** Розв'язує відносний шлях target відносно каталогу baseDir у zip-архіві. */
    static String resolve(String baseDir, String target) {
        if (target.startsWith("/")) return target.substring(1);
        String[] parts = (baseDir + target).split("/");
        List<String> out = new ArrayList<>();
        for (String s : parts) {
            if (s.isEmpty() || s.equals(".")) continue;
            if (s.equals("..")) { if (!out.isEmpty()) out.remove(out.size() - 1); }
            else out.add(s);
        }
        return String.join("/", out);
    }

    /** Читає зв'язки (relationships) для частини partPath. Ключ — Id. */
    static Map<String, Rel> readRels(ZipFile zip, String partPath) throws Exception {
        Map<String, Rel> map = new HashMap<>();
        String base = dir(partPath);
        XmlPullParser p = parser(zip, base + "_rels/" + fileName(partPath) + ".rels");
        if (p == null) return map;
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && local(p).equals("Relationship")) {
                String id = attr(p, "Id"), type = attr(p, "Type"), target = attr(p, "Target");
                if (id == null || target == null) continue;
                boolean ext = "External".equals(attr(p, "TargetMode"));
                map.put(id, new Rel(id, type == null ? "" : type, ext ? target : resolve(base, target), ext));
            }
        }
        return map;
    }

    static String findByType(Map<String, Rel> rels, String typeSuffix, String fallback) {
        for (Rel r : rels.values()) if (r.type.endsWith(typeSuffix)) return r.target;
        return fallback;
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                default: b.append(c);
            }
        }
        return b.toString();
    }

    /** URL для файлу всередині архіву — його віддає ViewerActivity. */
    static String zipUrl(String path) {
        StringBuilder b = new StringBuilder("/zip/");
        for (String seg : path.split("/")) {
            if (b.length() > 5) b.append('/');
            b.append(android.net.Uri.encode(seg));
        }
        return b.toString();
    }

    static String page(String css, String body, String script) {
        return page(css, body, script, null);
    }

    /** scriptSrc — скрипт редактора з assets (віддається ViewerActivity за адресою /asset/...). */
    static String page(String css, String body, String script, String scriptSrc) {
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, minimum-scale=0.25, maximum-scale=6\">"
                + "<style>" + css + "</style></head><body>" + body
                + (script == null ? "" : "<script>" + script + "</script>")
                + (scriptSrc == null ? "" : "<script src=\"" + scriptSrc + "\"></script>")
                + "</body></html>";
    }
}
