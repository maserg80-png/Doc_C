package ua.docviewer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Переписує zip-архів документа, замінюючи/видаляючи окремі частини і зберігаючи порядок решти. */
final class ZipRewrite {
    private ZipRewrite() {}

    static void rewrite(File src, File dst, Map<String, byte[]> replace, Set<String> remove) throws Exception {
        try (ZipFile zip = new ZipFile(src);
             ZipOutputStream out = new ZipOutputStream(new FileOutputStream(dst))) {
            byte[] buf = new byte[64 * 1024];
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                if (remove != null && remove.contains(name)) continue;
                out.putNextEntry(new ZipEntry(name));
                byte[] rep = replace.get(name);
                if (rep != null) out.write(rep);
                else try (InputStream in = zip.getInputStream(e)) {
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                out.closeEntry();
            }
        }
    }
}
