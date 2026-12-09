import docx2md.docx.Budget;
import docx2md.docx.CancellationCheck;
import docx2md.docx.DocumentException;
import docx2md.docx.DocumentImageValidator;
import docx2md.docx.DocxPackageReader;
import docx2md.docx.DocxProjector;
import java.io.File;
import java.io.FileOutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

/** 同一份探针可在 standalone kxml2 JVM 和 Android 平台 XMLPull 上执行。 */
public final class Docx2MdPlatformProbe {
    private static final String START =
        "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>";
    private static final String END = "</w:body></w:document>";

    public static void main(String[] args) throws Exception {
        File scratch = new File(args[0]);
        XmlPullParser parser = XmlPullParserFactory.newInstance().newPullParser();
        parser.setInput(new StringReader("<r>a<![CDATA[b]]>c</r>"));
        require(parser.next() == XmlPullParser.START_TAG, "Expected the root token");
        require(parser.next() == XmlPullParser.TEXT && "abc".equals(parser.getText()), "CDATA was not coalesced");
        String ordinary = START + "<w:p><w:r><w:t>前<![CDATA[中]]>&amp;后</w:t></w:r></w:p>" + END;
        require("前中&amp;后".equals(convert(scratch, ordinary.getBytes(StandardCharsets.UTF_8))), "UTF-8/CDATA output differs");
        String utf16 = "<?xml version=\"1.0\" encoding=\"UTF-16\"?>" + ordinary;
        require("前中&amp;后".equals(convert(scratch, utf16.getBytes(StandardCharsets.UTF_16))), "BOM UTF-16 output differs");
        reject(scratch, utf16.getBytes(StandardCharsets.UTF_8), "document_invalid");
        reject(scratch, ("<!DOCTYPE w:document>" + ordinary).getBytes(StandardCharsets.UTF_8), "document_unsupported_dtd");
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"2\" height=\"3\"><text>前&amp;后</text></svg>"
            .getBytes(StandardCharsets.UTF_8);
        require(DocumentImageValidator.INSTANCE.validate(svg).getHeight() == 3, "Static SVG validation differs");
        System.out.println("PASS provider=" + parser.getClass().getName() + " CDATA, UTF-8/UTF-16, encoding mismatch, DTD, SVG");
    }

    private static String convert(File scratch, byte[] xml) throws Exception {
        File docx = File.createTempFile("docx2md-platform", ".docx", scratch);
        try {
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(docx))) {
                entry(zip, "[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>"
                    .getBytes(StandardCharsets.UTF_8));
                entry(zip, "_rels/.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"/>"
                    .getBytes(StandardCharsets.UTF_8));
                entry(zip, "word/document.xml", xml);
            }
            return new DocxProjector(DocxPackageReader.INSTANCE.open(docx, Budget.Companion.getDefault()))
                .project(CancellationCheck.Companion.getNone()).getMarkdown();
        } finally {
            docx.delete();
        }
    }

    private static void reject(File scratch, byte[] xml, String expected) throws Exception {
        try {
            convert(scratch, xml);
        } catch (DocumentException error) {
            require(expected.equals(error.getCode()) && "word/document.xml".equals(error.getPart()),
                "Unexpected XML failure: " + error.getCode() + " " + error.getPart());
            return;
        }
        throw new AssertionError("Expected " + expected);
    }

    private static void entry(ZipOutputStream zip, String name, byte[] bytes) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
