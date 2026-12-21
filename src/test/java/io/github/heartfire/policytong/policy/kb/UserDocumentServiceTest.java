package io.github.heartfire.policytong.policy.kb;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class UserDocumentServiceTest {
    @Test
    void parsesTxtAndKeepsParagraphChunks() {
        byte[] bytes = ("第一条 为了规范管理，制定本指引。\n\n第二条 申请材料包括营业执照和申请表。\n"
                + "第三条 本指引自发布之日起施行。").getBytes(StandardCharsets.UTF_8);

        var parsed = UserDocumentService.parse("办事指引.txt", bytes, "团队办事指引");

        assertEquals("团队办事指引", parsed.title());
        assertEquals("txt", parsed.extension());
        assertTrue(parsed.recipe().startsWith("upload-txt-"));
        assertFalse(parsed.chunks().isEmpty());
        assertTrue(parsed.chunks().stream().anyMatch(block -> block.text().contains("营业执照")));
    }

    @Test
    void parsesGbkTxtWhenUtf8DecodeFails() {
        byte[] bytes = "中文编码测试文本，用于验证 GBK 回退。".getBytes(Charset.forName("GB18030"));

        var parsed = UserDocumentService.parse("gbk.txt", bytes, null);

        assertEquals("gbk", parsed.title());
        assertTrue(parsed.chunks().stream().anyMatch(block -> block.text().contains("中文编码测试")));
    }

    @Test
    void parsesMarkdownHeadingAndTable() {
        byte[] bytes = """
                # 团队报销制度

                本制度适用于全体员工的差旅报销。

                ## 报销材料

                需提交发票原件和审批单。

                | 项目 | 标准 |
                | --- | --- |
                | 住宿 | 500元 |
                """.getBytes(StandardCharsets.UTF_8);

        var parsed = UserDocumentService.parse("制度.md", bytes, null);

        assertEquals("团队报销制度", parsed.title());
        assertTrue(parsed.recipe().startsWith("upload-md-"));
        assertTrue(parsed.chunks().stream().anyMatch(block -> block.text().contains("差旅报销")));
        assertTrue(parsed.chunks().stream().anyMatch(block -> block.kind().equals("TABLE") && block.text().contains("住宿")));
        assertTrue(parsed.chunks().stream().anyMatch(block -> block.context().contains("报销材料")));
    }

    @Test
    void parsesDocxParagraphAndTable() throws Exception {
        byte[] bytes;
        try (XWPFDocument document = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var heading = document.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("员工手册");
            document.createParagraph().createRun().setText("本手册规定员工请假与报销流程，适用于全体员工。");
            XWPFTable table = document.createTable(2, 2);
            table.getRow(0).getCell(0).setText("假期类型");
            table.getRow(0).getCell(1).setText("天数");
            table.getRow(1).getCell(0).setText("年假");
            table.getRow(1).getCell(1).setText("5天");
            document.write(out);
            bytes = out.toByteArray();
        }

        var parsed = UserDocumentService.parse("员工手册.docx", bytes, null);

        assertEquals("员工手册", parsed.title());
        assertTrue(parsed.recipe().startsWith("upload-docx-"));
        assertTrue(parsed.chunks().stream().anyMatch(block -> block.text().contains("请假与报销流程")));
        assertTrue(parsed.chunks().stream().anyMatch(block -> block.kind().equals("TABLE") && block.text().contains("年假")));
    }

    @Test
    void parsesTextPdf() throws Exception {
        byte[] bytes = textPdf("Synthetic policy guide for uploading text based PDF documents with sufficient content.");

        var parsed = UserDocumentService.parse("upload-guide.pdf", bytes, "上传测试 PDF");

        assertEquals("上传测试 PDF", parsed.title());
        assertTrue(parsed.recipe().startsWith("upload-pdf-"));
        assertTrue(parsed.chunks().stream().anyMatch(block -> block.text().contains("Synthetic policy guide")));
    }

    @Test
    void rejectsScannedPdfWithClearMessage() throws Exception {
        byte[] bytes;
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            document.save(out);
            bytes = out.toByteArray();
        }

        KbException error = assertThrows(KbException.class,
                () -> UserDocumentService.parse("scan.pdf", bytes, null));
        assertEquals(422, error.status());
        assertEquals("PDF_NEEDS_OCR", error.code());
    }

    @Test
    void rejectsUnsupportedExtensionAndFakeContent() {
        KbException unsupported = assertThrows(KbException.class,
                () -> UserDocumentService.parse("virus.exe", new byte[]{1, 2, 3}, null));
        assertEquals(415, unsupported.status());

        KbException fakePdf = assertThrows(KbException.class,
                () -> UserDocumentService.parse("fake.pdf", "not a pdf".getBytes(StandardCharsets.UTF_8), null));
        assertEquals(422, fakePdf.status());
        assertEquals("INVALID_FILE_CONTENT", fakePdf.code());
    }

    private static byte[] textPdf(String text) throws Exception {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                stream.newLineAtOffset(50, 700);
                stream.showText(text);
                stream.endText();
            }
            document.save(out);
            return out.toByteArray();
        }
    }
}
