package dev.xbpay;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import javax.xml.transform.dom.DOMSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/** ISO 20022 报文的生成、校验与解析。收发两个方向都先过 XSD。 */
public final class Iso20022 {
    public static final String CREDIT_TRANSFER = "pacs.008.001.08";
    public static final String STATUS_REPORT = "pacs.002.001.12";
    public static final String RETURN = "pacs.004.001.11";
    public static final String STATUS_REQUEST = "pacs.028.001.05";
    public static final String OUR_BIC = "XBPYCNBJXXX";
    private static final String NS = "urn:iso:std:iso:20022:tech:xsd:";
    private static final Map<String, Schema> SCHEMAS = new ConcurrentHashMap<>();

    private Iso20022() {
    }

    public record Debtor(String name, String town, String account) {
    }

    /** 收到的 pacs.008 中，通道关心的要素。 */
    public record Transfer(String txId, String uetr, BigDecimal amount, String currency, String creditorName, String creditorAccount) {
    }

    /** status：ACSP 处理中 / ACSC 已结算 / RJCT 拒绝。 */
    public record Status(String txId, String status, String reason) {
    }

    public record Return(String txId, BigDecimal amount, String currency, String reason) {
    }

    /** UETR 是带连字符的 UUIDv4；TxId 上限 35 字符，因此去掉连字符后使用。 */
    static String uetr(String txId) {
        return txId.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5");
    }

    public static String creditTransfer(String txId, String endToEndId, PaymentRequest r, BigDecimal target, Debtor debtor, long now) {
        return write(CREDIT_TRANSFER, "FIToFICstmrCdtTrf", w -> {
            w.open("GrpHdr").text("MsgId", txId).text("CreDtTm", time(now)).text("NbOfTxs", "1")
                    .open("SttlmInf").text("SttlmMtd", "CLRG").close().close();
            w.open("CdtTrfTxInf");
            w.open("PmtId").text("InstrId", txId).text("EndToEndId", endToEndId).text("TxId", txId).text("UETR", uetr(txId)).close();
            w.amount("IntrBkSttlmAmt", target, r.currency());
            w.text("IntrBkSttlmDt", SimClock.at(now).toLocalDate().toString());
            w.text("ChrgBr", "DEBT"); // 费用由付款方承担，收款方全额到账
            w.agent("InstgAgt", OUR_BIC);
            w.agent("InstdAgt", r.creditorBic());
            w.open("Dbtr").text("Nm", debtor.name()).open("PstlAdr").text("TwnNm", debtor.town()).text("Ctry", "CN").close().close();
            w.account("DbtrAcct", debtor.account());
            w.agent("DbtrAgt", OUR_BIC);
            w.agent("CdtrAgt", r.creditorBic());
            // 地址始终使用结构化要素（城市、国家必填），不发送纯文本地址。
            w.open("Cdtr").text("Nm", r.creditorName()).open("PstlAdr").text("StrtNm", r.street()).text("TwnNm", r.town()).text("Ctry", r.country()).close().close();
            w.account("CdtrAcct", r.creditorAccount());
            w.open("Purp").text("Cd", r.purpose()).close();
            if (!r.remittance().isEmpty()) w.open("RmtInf").text("Ustrd", r.remittance()).close();
            w.close();
        });
    }

    public static String statusReport(Status s, long now) {
        return write(STATUS_REPORT, "FIToFIPmtStsRpt", w -> {
            w.open("GrpHdr").text("MsgId", s.txId()).text("CreDtTm", time(now)).close();
            w.open("TxInfAndSts").text("OrgnlTxId", s.txId()).text("TxSts", s.status());
            if (s.reason() != null) w.open("StsRsnInf").open("Rsn").text("Cd", s.reason()).close().close();
            w.close();
        });
    }

    public static String statusRequest(String txId, long now) {
        return write(STATUS_REQUEST, "FIToFIPmtStsReq", w -> {
            w.open("GrpHdr").text("MsgId", txId).text("CreDtTm", time(now)).close();
            w.open("TxInf").text("OrgnlTxId", txId).close();
        });
    }

    public static String paymentReturn(Return r, long now) {
        return write(RETURN, "PmtRtr", w -> {
            w.open("GrpHdr").text("MsgId", r.txId()).text("CreDtTm", time(now)).text("NbOfTxs", "1").close();
            w.open("TxInf").text("OrgnlTxId", r.txId()).amount("RtrdIntrBkSttlmAmt", r.amount(), r.currency())
                    .open("RtrRsnInf").open("Rsn").text("Cd", r.reason()).close().close().close();
        });
    }

    public static Transfer parseTransfer(String xml) {
        Element e = parse(CREDIT_TRANSFER, xml);
        Element amount = first(e, "IntrBkSttlmAmt");
        return new Transfer(value(e, "TxId"), value(e, "UETR"), new BigDecimal(amount.getTextContent()), amount.getAttribute("Ccy"),
                value(first(e, "Cdtr"), "Nm"), value(first(e, "CdtrAcct"), "Id"));
    }

    public static Status parseStatus(String xml) {
        Element e = parse(STATUS_REPORT, xml);
        return new Status(value(e, "OrgnlTxId"), value(e, "TxSts"), value(e, "Cd"));
    }

    public static String parseStatusRequest(String xml) {
        return value(parse(STATUS_REQUEST, xml), "OrgnlTxId");
    }

    public static Return parseReturn(String xml) {
        Element e = parse(RETURN, xml);
        Element amount = first(e, "RtrdIntrBkSttlmAmt");
        return new Return(value(e, "OrgnlTxId"), new BigDecimal(amount.getTextContent()), amount.getAttribute("Ccy"), value(e, "Cd"));
    }

    private static String time(long now) {
        return OffsetDateTime.from(SimClock.at(now)).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private static Element first(Element parent, String name) {
        NodeList list = parent.getElementsByTagNameNS("*", name);
        return list.getLength() == 0 ? null : (Element) list.item(0);
    }

    private static String value(Element parent, String name) {
        Element e = first(parent, name);
        return e == null ? null : e.getTextContent().strip();
    }

    private static Element parse(String type, String xml) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setExpandEntityReferences(false);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); // 防 XXE
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            var builder = f.newDocumentBuilder();
            builder.setErrorHandler(null);
            Document doc = builder.parse(new InputSource(new StringReader(xml)));
            schema(type).newValidator().validate(new DOMSource(doc));
            return doc.getDocumentElement();
        } catch (SAXException e) {
            throw new IllegalArgumentException(type + " 报文校验失败：" + e.getMessage(), e);
        } catch (ParserConfigurationException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Schema schema(String type) {
        return SCHEMAS.computeIfAbsent(type, t -> {
            try {
                return SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI).newSchema(Iso20022.class.getResource("/xsd/" + t + ".xsd"));
            } catch (SAXException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private interface Body {
        void write(Writer w) throws XMLStreamException;
    }

    private static String write(String type, String root, Body body) {
        StringWriter out = new StringWriter();
        try {
            XMLStreamWriter x = XMLOutputFactory.newInstance().createXMLStreamWriter(out);
            x.writeStartDocument("UTF-8", "1.0");
            Writer w = new Writer(x);
            x.writeStartElement("Document");
            x.writeDefaultNamespace(NS + type);
            w.open(root);
            body.write(w);
            x.writeEndDocument();
            x.close();
        } catch (XMLStreamException e) {
            throw new IllegalStateException(e);
        }
        String xml = out.toString();
        parse(type, xml); // 不合规的报文不允许离开本系统
        return xml;
    }

    private record Writer(XMLStreamWriter x) {
        Writer open(String name) throws XMLStreamException {
            x.writeStartElement(name);
            return this;
        }

        Writer close() throws XMLStreamException {
            x.writeEndElement();
            return this;
        }

        Writer text(String name, String value) throws XMLStreamException {
            if (value == null || value.isEmpty()) return this;
            x.writeStartElement(name);
            x.writeCharacters(value);
            x.writeEndElement();
            return this;
        }

        Writer amount(String name, BigDecimal value, String currency) throws XMLStreamException {
            x.writeStartElement(name);
            x.writeAttribute("Ccy", currency);
            x.writeCharacters(value.toPlainString());
            x.writeEndElement();
            return this;
        }

        void agent(String name, String bic) throws XMLStreamException {
            open(name).open("FinInstnId").text("BICFI", bic).close().close();
        }

        void account(String name, String id) throws XMLStreamException {
            open(name).open("Id").open("Othr").text("Id", id).close().close().close();
        }
    }
}
