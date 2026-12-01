package ua.docviewer;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

/** Читання/запис XML-частин документа через DOM. */
final class XmlDom {
    private XmlDom() {}

    static Document read(ZipFile zip, String path) throws Exception {
        ZipEntry e = zip.getEntry(path);
        if (e == null) throw new IllegalStateException("Немає частини " + path);
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        DocumentBuilder b = f.newDocumentBuilder();
        try (InputStream in = zip.getInputStream(e)) {
            Document d = b.parse(in);
            d.setXmlStandalone(true);
            return d;
        }
    }

    static byte[] write(Document d) throws Exception {
        Transformer t = TransformerFactory.newInstance().newTransformer();
        t.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        t.setOutputProperty(OutputKeys.INDENT, "no");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        t.transform(new DOMSource(d), new StreamResult(bos));
        return bos.toByteArray();
    }

    static Element child(Node parent, String ns, String local) {
        if (parent == null) return null;
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling())
            if (n.getNodeType() == Node.ELEMENT_NODE && local.equals(n.getLocalName()) && ns.equals(n.getNamespaceURI()))
                return (Element) n;
        return null;
    }

    static List<Element> children(Node parent, String ns, String local) {
        List<Element> l = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling())
            if (n.getNodeType() == Node.ELEMENT_NODE && local.equals(n.getLocalName()) && ns.equals(n.getNamespaceURI()))
                l.add((Element) n);
        return l;
    }
}
