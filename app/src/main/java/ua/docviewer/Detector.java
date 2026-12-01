package ua.docviewer;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipFile;

/** Визначає тип файлу за вмістом, а не за назвою (файлові менеджери часто плутають MIME-тип). */
final class Detector {
    enum Kind { PDF, DOCX, XLSX, OLD_OFFICE, PPTX, UNKNOWN }

    static final class Result {
        final Kind kind;
        final String mainPart; // для docx/xlsx — шлях головної частини в архіві
        Result(Kind kind, String mainPart) { this.kind = kind; this.mainPart = mainPart; }
    }

    private Detector() {}

    static Result detect(File f) throws Exception {
        byte[] head = new byte[1024];
        int n;
        try (InputStream in = new FileInputStream(f)) { n = in.read(head); }
        if (n <= 0) return new Result(Kind.UNKNOWN, null);

        if (new String(head, 0, n, StandardCharsets.ISO_8859_1).contains("%PDF-"))
            return new Result(Kind.PDF, null);

        if (n >= 4 && (head[0] & 0xFF) == 0xD0 && (head[1] & 0xFF) == 0xCF
                && (head[2] & 0xFF) == 0x11 && (head[3] & 0xFF) == 0xE0)
            return new Result(Kind.OLD_OFFICE, null);

        if (n >= 2 && head[0] == 'P' && head[1] == 'K') {
            try (ZipFile zip = new ZipFile(f)) {
                Map<String, Ooxml.Rel> root = Ooxml.readRels(zip, "");
                String main = Ooxml.findByType(root, "/officeDocument", null);
                if (main != null && zip.getEntry(main) != null) {
                    if (main.startsWith("word/")) return new Result(Kind.DOCX, main);
                    if (main.startsWith("xl/")) return new Result(Kind.XLSX, main);
                    if (main.startsWith("ppt/")) return new Result(Kind.PPTX, main);
                }
                if (zip.getEntry("word/document.xml") != null) return new Result(Kind.DOCX, "word/document.xml");
                if (zip.getEntry("xl/workbook.xml") != null) return new Result(Kind.XLSX, "xl/workbook.xml");
            }
        }
        return new Result(Kind.UNKNOWN, null);
    }
}
