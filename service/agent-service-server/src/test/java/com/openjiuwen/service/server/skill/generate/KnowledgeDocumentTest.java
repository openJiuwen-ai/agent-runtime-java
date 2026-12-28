/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Tests the reading of uploaded documents.
 *
 * @since 2026-12-28
 */
class KnowledgeDocumentTest {

    private static final String START = "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/"
            + "main\"><w:body>";

    @TempDir
    private Path home;

    @Test
    void textOf_textFiles_readsBothEncodings() throws IOException {
        Path utf8 = Files.writeString(home.resolve("a.md"), "\uFEFF# 标题\n");
        Path gbk = Files.write(home.resolve("b.txt"), "退款流程\r\n第一步".getBytes(Charset.forName("GBK")));

        assertThat(KnowledgeDocument.textOf(utf8)).contains("# 标题\n");
        assertThat(KnowledgeDocument.textOf(gbk)).contains("退款流程\r\n第一步");
    }

    @Test
    void textOf_wordDocument_keepsHeadingsParagraphsAndTables() throws IOException {
        Path word = word(START + "<w:p><w:pPr><w:pStyle w:val=\"Heading2\"/></w:pPr><w:r><w:t>Refund</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t xml:space=\"preserve\">Ask </w:t></w:r><w:r><w:t>first &amp; wait</w:t></w:r>"
                + "<w:r><w:instrText>HIDDEN FIELD</w:instrText></w:r></w:p>"
                + "<w:tbl><w:tr><w:tc><w:p><w:r><w:t>A</w:t></w:r></w:p></w:tc>"
                + "<w:tc><w:p><w:r><w:t>B</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:body></w:document>");

        assertThat(KnowledgeDocument.textOf(word)).contains("## Refund\n\nAsk first & wait\n\nA | B |\n");
    }

    @Test
    void textOf_wordDocumentWithExternalEntity_doesNotReadTheFile() throws IOException {
        Path secret = Files.writeString(home.resolve("secret.txt"), "TOP-SECRET");
        Path word = word("<!DOCTYPE x [<!ENTITY e SYSTEM \"" + secret.toUri() + "\">]>" + START
                + "<w:p><w:r><w:t>&e;</w:t></w:r></w:p></w:body></w:document>");

        assertThat(KnowledgeDocument.textOf(word).orElse("")).doesNotContain("TOP-SECRET");
    }

    @Test
    void textOf_otherOrDamagedFiles_isEmpty() throws IOException {
        Path pdf = Files.writeString(home.resolve("a.pdf"), "%PDF-1.7\nplain characters only");
        Path image = Files.write(home.resolve("a.png"), new byte[] {(byte) 0x89, 'P', 'N', 'G', 0, 1});
        Path noArchive = Files.writeString(home.resolve("b.docx"), "no zip");

        assertThat(KnowledgeDocument.textOf(pdf)).isEmpty();
        assertThat(KnowledgeDocument.textOf(image)).isEmpty();
        assertThat(KnowledgeDocument.textOf(noArchive)).isEmpty();
        assertThat(KnowledgeDocument.textOf(word("<w:broken"))).isEmpty();
    }

    private Path word(String content) throws IOException {
        Path file = home.resolve("w.docx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return file;
    }
}
