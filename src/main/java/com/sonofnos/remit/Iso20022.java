package com.sonofnos.remit;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A working subset of three messages: pacs.008 (credit transfer), pacs.002 (status) and
 * camt.053 (statement). It is not validated against the official schemas.
 */
final class Iso20022 {
    static final String PACS008 = "urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08";
    static final String PACS002 = "urn:iso:std:iso:20022:tech:xsd:pacs.002.001.10";
    static final String CAMT053 = "urn:iso:std:iso:20022:tech:xsd:camt.053.001.08";

    record Transfer(String endToEndId, String currency, BigDecimal amount, String creditorName,
                    String creditorAccount, String creditorBic) {}

    record Status(String endToEndId, String code, String reason) {}

    record Line(String endToEndId, String currency, BigDecimal amount) {}

    static String pacs008(Transfer t) {
        var doc = empty(PACS008);
        var root = add(doc.getDocumentElement(), "FIToFICstmrCdtTrf");
        var header = add(root, "GrpHdr");
        add(header, "MsgId").setTextContent(t.endToEndId());
        add(header, "NbOfTxs").setTextContent("1");
        var tx = add(root, "CdtTrfTxInf");
        add(add(tx, "PmtId"), "EndToEndId").setTextContent(t.endToEndId());
        var amount = add(tx, "IntrBkSttlmAmt");
        amount.setAttribute("Ccy", t.currency());
        amount.setTextContent(t.amount().toPlainString());
        add(add(add(tx, "CdtrAgt"), "FinInstnId"), "BICFI").setTextContent(t.creditorBic());
        add(add(tx, "Cdtr"), "Nm").setTextContent(t.creditorName());
        add(add(add(add(tx, "CdtrAcct"), "Id"), "Othr"), "Id").setTextContent(t.creditorAccount());
        return write(doc);
    }

    static Transfer readPacs008(String xml) {
        var d = parse(xml, PACS008);
        var root = d.getDocumentElement();
        var amount = one(root, "IntrBkSttlmAmt");
        return new Transfer(text(root, "EndToEndId"), amount.getAttribute("Ccy"), new BigDecimal(amount.getTextContent()),
                text(one(root, "Cdtr"), "Nm"), text(one(root, "CdtrAcct"), "Id"), text(root, "BICFI"));
    }

    static String pacs002(Status s) {
        var doc = empty(PACS002);
        var tx = add(add(doc.getDocumentElement(), "FIToFIPmtStsRpt"), "TxInfAndSts");
        add(tx, "OrgnlEndToEndId").setTextContent(s.endToEndId());
        add(tx, "TxSts").setTextContent(s.code());
        if (s.reason() != null) add(add(tx, "StsRsnInf"), "AddtlInf").setTextContent(s.reason());
        return write(doc);
    }

    static Status readPacs002(String xml) {
        var root = parse(xml, PACS002).getDocumentElement();
        var reason = root.getElementsByTagNameNS("*", "AddtlInf");
        return new Status(text(root, "OrgnlEndToEndId"), text(root, "TxSts"),
                reason.getLength() == 0 ? null : reason.item(0).getTextContent());
    }

    static List<Line> readCamt053(String xml) {
        var entries = parse(xml, CAMT053).getElementsByTagNameNS("*", "Ntry");
        var lines = new ArrayList<Line>();
        for (int i = 0; i < entries.getLength(); i++) {
            var entry = (Element) entries.item(i);
            var amount = one(entry, "Amt");
            lines.add(new Line(text(entry, "EndToEndId"), amount.getAttribute("Ccy"), new BigDecimal(amount.getTextContent())));
        }
        return lines;
    }

    /** DOCTYPEs are refused outright, which shuts the door on external entity attacks. */
    private static Document parse(String xml, String namespace) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            if (!namespace.equals(doc.getDocumentElement().getNamespaceURI())) throw new Rejected(400, "unexpected message type");
            return doc;
        } catch (Rejected e) {
            throw e;
        } catch (Exception e) {
            throw new Rejected(400, "unreadable message");
        }
    }

    private static Document empty(String namespace) {
        try {
            var doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
            doc.appendChild(doc.createElementNS(namespace, "Document"));
            return doc;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Element add(Element parent, String name) {
        var child = parent.getOwnerDocument().createElementNS(parent.getNamespaceURI(), name);
        parent.appendChild(child);
        return child;
    }

    private static Element one(Element from, String name) {
        var found = from.getElementsByTagNameNS("*", name);
        if (found.getLength() == 0) throw new Rejected(400, "missing " + name);
        return (Element) found.item(0);
    }

    private static String text(Element from, String name) {
        return one(from, name).getTextContent();
    }

    private static String write(Document doc) {
        try {
            var out = new StringWriter();
            TransformerFactory.newInstance().newTransformer().transform(new DOMSource(doc), new StreamResult(out));
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
