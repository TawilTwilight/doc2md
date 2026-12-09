import org.kxml2.io.KXmlParser;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;

/**
 * 探测 kxml2 的输入编码、文档类型声明、长文本与解析错误。
 */
public final class Kxml2InputProbe {

    static final String[] TYPE_NAMES = {
        "START_DOCUMENT", "END_DOCUMENT", "START_TAG", "END_TAG", "TEXT",
        "CDSECT", "ENTITY_REF", "IGNORABLE_WHITESPACE",
        "PROCESSING_INSTRUCTION", "COMMENT", "DOCDECL"
    };

    static String typeName(int t) {
        return (t >= 0 && t < TYPE_NAMES.length) ? TYPE_NAMES[t] : ("?" + t);
    }

    static String vis(String s) {
        if (s == null) return "null";
        if (s.length() > 60) s = s.substring(0, 30) + "…(" + s.length() + " chars)…" + s.substring(s.length() - 15);
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20 || c == 0x7f) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    /** 模拟 Kotlin 的 runCatching { setFeature(...) }：不支持就静默跳过。 */
    static void trySet(KXmlParser p, String feature, boolean value) {
        try {
            p.setFeature(feature, value);
        } catch (Exception e) {
            System.out.println("  [feature unsupported] " + feature.substring(feature.lastIndexOf('#') + 1)
                    + " = " + value + " -> " + e.getMessage());
        }
    }

    /** useReader 为 false 时通过 setInput(stream, encoding) 读取字节流。 */
    static void run(String label, byte[] bytes, String nominalEncoding, boolean processDocdecl) {
        System.out.println("\n--- " + label + " ---");
        System.out.println("  名义 encoding=" + nominalEncoding + "  processDocdecl=" + processDocdecl);
        try {
            KXmlParser p = new KXmlParser();
            trySet(p, XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            // 忽略解析器不支持的可选特性。
            trySet(p, XmlPullParser.FEATURE_PROCESS_DOCDECL, processDocdecl);
            p.setInput(new ByteArrayInputStream(bytes), nominalEncoding);
            int guard = 0;
            while (guard++ < 60) {
                int t = p.next();
                System.out.println("  " + typeName(t) + "  name=" + p.getName() + "  text=" + vis(p.getText()));
                if (t == XmlPullParser.END_DOCUMENT) break;
            }
        } catch (Exception e) {
            System.out.println("  !! " + e.getClass().getName() + ": " + e.getMessage());
        }
    }

    static byte[] utf16le(String s) {
        byte[] body = s.getBytes(StandardCharsets.UTF_16LE);
        byte[] bom = {(byte) 0xFF, (byte) 0xFE};
        byte[] all = new byte[body.length + 2];
        System.arraycopy(bom, 0, all, 0, 2);
        System.arraycopy(body, 0, all, 2, body.length);
        return all;
    }

    static byte[] utf8Bom(String s) {
        byte[] body = s.getBytes(StandardCharsets.UTF_8);
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] all = new byte[body.length + 3];
        System.arraycopy(bom, 0, all, 0, 3);
        System.arraycopy(body, 0, all, 3, body.length);
        return all;
    }

    public static void main(String[] args) throws Exception {
        // === 1. 编码：以指定字符集读取 UTF-16LE 字节 ===
        String u16 = "<?xml version=\"1.0\" encoding=\"UTF-16\"?><a>\u4e2d\u6587</a>";
        run("UTF-16LE 字节按 UTF-8 读取", utf16le(u16), "UTF-8", false);
        run("真实 UTF-16LE 字节 + 名义 null（= 让解析器嗅探）", utf16le(u16), null, false);
        run("真实 UTF-8+BOM 字节 + 名义 UTF-8", utf8Bom("<a>x</a>"), "UTF-8", false);

        // === 2. Reader 字符输入 ===
        System.out.println("\n--- Reader 字符输入---");
        try {
            KXmlParser p = new KXmlParser();
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            p.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
            p.setInput(new StringReader("<?xml version=\"1.0\" encoding=\"UTF-16\"?><a>\u4e2d</a>"));
            int t;
            while ((t = p.next()) != XmlPullParser.END_DOCUMENT) {
                System.out.println("  " + typeName(t) + " text=" + vis(p.getText()));
            }
        } catch (Exception e) {
            System.out.println("  !! " + e.getClass().getName() + ": " + e.getMessage());
        }

        // === 3. DTD ===
        run("DOCTYPE 无内部子集", "<!DOCTYPE a><a>x</a>".getBytes(StandardCharsets.UTF_8), "UTF-8", false);
        run("DOCTYPE SYSTEM 外部", "<!DOCTYPE a SYSTEM \"x.dtd\"><a>x</a>".getBytes(StandardCharsets.UTF_8), "UTF-8", false);
        run("DOCTYPE 内部实体 + processDocdecl=true", "<!DOCTYPE a [<!ENTITY x \"yy\">]><a>&x;</a>".getBytes(StandardCharsets.UTF_8), "UTF-8", true);

        // === 4. 长文本是否分块 ===
        StringBuilder big = new StringBuilder("<a>x");
        for (int i = 0; i < 20000; i++) big.append('a');
        big.append("</a>");
        System.out.println("\n--- 20001 字符长文本：TEXT 事件是否分块 ---");
        try {
            KXmlParser p = new KXmlParser();
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            p.setInput(new StringReader(big.toString()));
            int count = 0;
            int t;
            while ((t = p.next()) != XmlPullParser.END_DOCUMENT) {
                if (t == XmlPullParser.TEXT) {
                    count++;
                    System.out.println("  TEXT #" + count + " len=" + p.getText().length());
                }
            }
            System.out.println("  TEXT 事件总数 = " + count);
        } catch (Exception e) {
            System.out.println("  !! " + e.getClass().getName() + ": " + e.getMessage());
        }

        // === 5. 畸形 XML 的异常类型 ===
        System.out.println("\n--- 畸形 XML 异常类型 ---");
        for (String bad : new String[]{"<a><b></a>", "<a", "<a>&#0;</a>", "<a><b/></a>junk"}) {
            try {
                KXmlParser p = new KXmlParser();
                p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
                p.setInput(new StringReader(bad));
                while (p.next() != XmlPullParser.END_DOCUMENT) { /* drain */ }
                System.out.println("  " + vis(bad) + " -> 无异常");
            } catch (Exception e) {
                System.out.println("  " + vis(bad) + " -> " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }

        // === 6. Factory 在 JVM 上返回什么实现 ===
        System.out.println("\n--- XmlPullParserFactory 在 JVM 上的实现 ---");
        try {
            XmlPullParserFactory f = XmlPullParserFactory.newInstance();
            XmlPullParser p = f.newPullParser();
            System.out.println("  class = " + p.getClass().getName());
        } catch (Exception e) {
            System.out.println("  !! " + e.getClass().getName() + ": " + e.getMessage());
        }
    }
}
