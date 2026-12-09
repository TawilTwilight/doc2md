import org.kxml2.io.KXmlParser;
import org.xmlpull.v1.XmlPullParser;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * kxml2 事件行为探测。
 *
 * 目的：确认 CDATA 段在 kxml2 2.3.0 上产生什么事件、与相邻 TEXT 是否合并、
 * 以及 ENTITY_REF / DOCDECL / IGNORABLE_WHITESPACE 的实际行为。
 *
 * 运行：
 *   java -cp <kxml2.jar>;. Kxml2Probe
 */
public final class Kxml2Probe {

    static final String[] TYPE_NAMES = {
        "START_DOCUMENT", "END_DOCUMENT", "START_TAG", "END_TAG", "TEXT",
        "CDSECT", "ENTITY_REF", "IGNORABLE_WHITESPACE",
        "PROCESSING_INSTRUCTION", "COMMENT", "DOCDECL"
    };

    static String typeName(int t) {
        return (t >= 0 && t < TYPE_NAMES.length) ? TYPE_NAMES[t] : ("?" + t);
    }

    /** 把文本渲染成可读形式：空白显式化，避免混淆 "" 与 " "。 */
    static String vis(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '"':  b.append("\\\""); break;
                default:
                    if (c < 0x20 || c == 0x7f) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    static KXmlParser newParser() throws Exception {
        KXmlParser p = new KXmlParser();
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        // 与两侧 Reader 的实际配置对齐
        try { p.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false); } catch (Exception ignored) {}
        return p;
    }

    /** 逐事件打印；isAt / isEmptyElementTag 一并记录，模拟真实消费循环。 */
    static void dumpEvents(String label, String xml, boolean useReader, String declaredEncoding) {
        System.out.println("\n--- " + label + " ---");
        System.out.println("  xml: " + vis(xml));
        KXmlParser p;
        try {
            p = newParser();
            if (useReader) {
                p.setInput(new StringReader(xml));
            } else {
                byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
                p.setInput(new ByteArrayInputStream(bytes), declaredEncoding);
            }
            p.next();
            int guard = 0;
            while (p.getEventType() != XmlPullParser.END_DOCUMENT && guard++ < 200) {
                int t = p.getEventType();
                System.out.println(String.format("  %-22s name=%-8s text=%s",
                        typeName(t), p.getName(), vis(p.getText())));
                p.next();
            }
            System.out.println("  " + typeName(p.getEventType()));
        } catch (Exception e) {
            System.out.println("  !! " + e.getClass().getName() + ": " + e.getMessage());
        }
    }

    /** 单独演示 nextText() 对含 CDATA 的元素返回什么。 */
    static void probeNextText(String label, String xml) {
        System.out.println("\n--- " + label + "（nextText 语义） ---");
        try {
            KXmlParser p = newParser();
            p.setInput(new StringReader(xml));
            while (true) {
                if (p.next() == XmlPullParser.START_TAG) {
                    System.out.println("  nextText() -> " + vis(p.nextText()));
                    break;
                }
            }
        } catch (Exception e) {
            System.out.println("  !! " + e.getClass().getName() + ": " + e.getMessage());
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("java.version = " + System.getProperty("java.version"));
        System.out.println("kxml2        = " + KXmlParser.class.getProtectionDomain()
                .getCodeSource().getLocation());

        // === 1. CDATA 核心行为 ===
        dumpEvents("CDATA 夹在文本中间", "<a>foo<![CDATA[bar]]>baz</a>", true, null);
        dumpEvents("整段只有 CDATA", "<a><![CDATA[only cdata]]></a>", true, null);
        dumpEvents("CDATA 内含标记与实体", "<a><![CDATA[<b>&amp;]]></a>", true, null);
        dumpEvents("连续两段 CDATA", "<a>x<![CDATA[1]]><![CDATA[2]]>y</a>", true, null);
        dumpEvents("空 CDATA", "<a><![CDATA[]]></a>", true, null);
        dumpEvents("CDATA 后紧跟元素", "<a><![CDATA[t]]><b/></a>", true, null);

        // === 2. 对照：实体与空白 ===
        dumpEvents("字符数据中实体引用", "<a>foo&amp;bar</a>", true, null);
        dumpEvents("字符引用换行", "<a>foo&#10;bar</a>", true, null);
        dumpEvents("元素间纯空白", "<a>   <b/>   </a>", true, null);
        dumpEvents("注释夹在文本中", "<a><!-- c -->text</a>", true, null);

        // === 3. DTD / 实体 ===
        dumpEvents("未定义实体", "<a>&undef;</a>", true, null);
        dumpEvents("内部 DTD 实体", "<!DOCTYPE a [<!ENTITY x \"yy\">]><a>&x;</a>", true, null);

        // === 4. 字节流与字符流的编码处理 ===
        dumpEvents("UTF-8 字节 + 声明 UTF-16（名义 encoding=UTF-8）",
                "<?xml version=\"1.0\" encoding=\"UTF-16\"?><a>x</a>", false, "UTF-8");
        dumpEvents("UTF-8 字节 + 字节序不符的实际内容",
                "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><a>中文</a>", false, "UTF-8");
        dumpEvents("无声明 + 名义 encoding=UTF-8",
                "<a>x</a>", false, "UTF-8");

        // === 5. nextText 语义 ===
        probeNextText("含 CDATA 的元素", "<a>foo<![CDATA[bar]]>baz</a>");
        probeNextText("含实体的元素", "<a>foo&amp;bar</a>");
    }
}
