/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Turns an uploaded document into text the file tools of the agent can read: they read UTF-8 only.
 *
 * <p>Known are text in UTF-8 and GB18030 (the usual encoding of older Chinese files, a superset of GBK) and Word
 * documents ({@code .docx}), of which the text of paragraphs, headings and tables is kept. A PDF file needs a library.
 *
 * @since 2026-12-28
 */
final class KnowledgeDocument {
    private static final String PDF_START = "%PDF-";
    private static final String WORD_SUFFIX = ".docx";
    private static final String WORD_CONTENT = "word/document.xml";

    /** Names of the elements that hold text and table cells in the markup of Word. */
    private static final String TEXT = "t";
    private static final String CELL = "tc";

    /** The markup of a document is many times larger than its text, and a small archive can hide a huge entry. */
    private static final int MAX_MARKUP_BYTES = 64 * 1024 * 1024;

    private KnowledgeDocument() {
    }

    /**
     * Reads the text of a document.
     *
     * @param document the document
     * @return the text, empty when the format is not known or the file is damaged
     * @throws IOException when the file cannot be read
     */
    static Optional<String> textOf(Path document) throws IOException {
        if (document.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(WORD_SUFFIX)) {
            return wordText(document);
        }
        byte[] content;
        try (InputStream input = Files.newInputStream(document, LinkOption.NOFOLLOW_LINKS)) {
            content = input.readAllBytes();
        }
        if (PDF_START.equals(new String(content, 0, Math.min(content.length, PDF_START.length()),
                StandardCharsets.ISO_8859_1))) {
            return Optional.empty();
        }
        for (Charset charset : List.of(StandardCharsets.UTF_8, Charset.forName("GB18030"))) {
            try {
                String text = charset.newDecoder().decode(ByteBuffer.wrap(content)).toString();
                // Binary files can be valid GB18030 by chance, but hold control characters no text has.
                if (text.chars().noneMatch(KnowledgeDocument::isBinary)) {
                    return Optional.of(text.startsWith("\uFEFF") ? text.substring(1) : text);
                }
            } catch (CharacterCodingException ignored) {
                // Not this encoding; the next one is tried.
            }
        }
        return Optional.empty();
    }

    private static boolean isBinary(int character) {
        return character < ' ' && character != '\t' && character != '\n' && character != '\r' && character != '\f'
                && character != 0x1B;
    }

    private static Optional<String> wordText(Path document) throws IOException {
        try (ZipFile archive = new ZipFile(document.toFile())) {
            ZipEntry entry = archive.getEntry(WORD_CONTENT);
            if (entry == null) {
                return Optional.empty();
            }
            byte[] markup;
            try (InputStream input = archive.getInputStream(entry)) {
                markup = input.readNBytes(MAX_MARKUP_BYTES + 1);
            }
            return markup.length > MAX_MARKUP_BYTES ? Optional.empty() : Optional.of(wordText(markup));
        } catch (ZipException | XMLStreamException ignored) {
            return Optional.empty();
        }
    }

    /**
     * One line per paragraph; headings are marked as in Markdown, the cells of a table row are joined by a bar.
     *
     * @param markup content of the entry {@code word/document.xml}
     * @return the text without surrounding blank space, ended by a line feed
     * @throws XMLStreamException when the markup is not well-formed
     */
    private static String wordText(byte[] markup) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        // An uploaded file must not make the server read other files or addresses.
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(markup));
        StringBuilder text = new StringBuilder();
        int cellDepth = 0;
        boolean isText = false;
        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.CHARACTERS && isText) {
                text.append(reader.getText());
            }
            if (event == XMLStreamConstants.START_ELEMENT) {
                String name = reader.getLocalName();
                isText = isText || TEXT.equals(name);
                cellDepth += CELL.equals(name) ? 1 : 0;
                text.append(startMark(name, reader));
            }
            if (event == XMLStreamConstants.END_ELEMENT) {
                String name = reader.getLocalName();
                isText = isText && !TEXT.equals(name);
                text.append(endMark(name, cellDepth > 0));
                cellDepth -= CELL.equals(name) ? 1 : 0;
            }
        }
        return text.toString().strip() + "\n";
    }

    private static String startMark(String element, XMLStreamReader reader) {
        return switch (element) {
            case "tab" -> "\t";
            case "br" -> "\n";
            case "pStyle" -> headingMark(reader);
            default -> "";
        };
    }

    private static String endMark(String element, boolean isInCell) {
        return switch (element) {
            case "p" -> isInCell ? " " : "\n\n";
            case CELL -> "| ";
            case "tr" -> "\n";
            default -> "";
        };
    }

    /**
     * Word names its heading styles {@code Heading1}; localized versions of Word use the bare number as the id.
     *
     * @param reader the reader, placed at the start of a {@code pStyle} element
     * @return number signs and a space for a heading of level 1 to 6, else an empty text
     */
    private static String headingMark(XMLStreamReader reader) {
        for (int index = 0; index < reader.getAttributeCount(); index++) {
            String value = reader.getAttributeValue(index);
            if ("val".equals(reader.getAttributeLocalName(index)) && value.matches("(?i)(heading ?)?[1-6]")) {
                return "#".repeat(value.charAt(value.length() - 1) - '0') + " ";
            }
        }
        return "";
    }
}
