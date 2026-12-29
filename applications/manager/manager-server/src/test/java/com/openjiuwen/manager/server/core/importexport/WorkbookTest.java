/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFDataValidation;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFHyperlink;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

/**
 * Port of manager_server/core/import_export/workbook.py checks.
 *
 * <p>The fixture {@code importexport/openpyxl-reference.xlsx} was produced by the Python {@code dump_workbook}
 * (openpyxl 3.1.5) from the same {@link #sample()} data with the clock fixed at
 * {@code 2026-12-18T10:11:12.345678+00:00}. The layout tests compare the Java output with it cell by cell, and
 * the load tests check that both files decode to what Python's {@code load_workbook_data} returns.
 *
 * @since 2026-12-18
 */
class WorkbookTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T10:11:12.345678Z"), ZoneOffset.UTC);

    static WorkbookData sample() {
        Map<String, Object> r1 = new LinkedHashMap<>();
        r1.put("template_id", "tpl-1");
        r1.put("template_name", "Alpha");
        r1.put("enabled", true);
        r1.put("api_key", Workbook.SENSITIVE_REDACTED);
        r1.put("count", 12);
        r1.put("big", BigInteger.TEN.pow(15));
        r1.put("ratio", 0.25);
        r1.put("created", LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        r1.put("day", LocalDate.of(2026, 2, 3));
        r1.put("formula", "=SUM(A1:A2)");
        r1.put("plus", "+cmd");
        r1.put("minus", " -flag");
        r1.put("at", "@user");
        r1.put("multi", "line one\nline two is a little longer than the first\nx");
        r1.put("long", "y".repeat(80));
        r1.put("none", null);
        Map<String, Object> r2 = new LinkedHashMap<>();
        r2.put("template_id", "tpl-2");
        r2.put("template_name", "Beta");
        r2.put("enabled", false);
        r2.put("api_key", "secret");
        r2.put("count", -3);
        r2.put("big", BigInteger.TEN.pow(16).negate());
        r2.put("ratio", 1.5);
        r2.put("created", null);
        r2.put("day", null);
        r2.put("formula", "plain");
        r2.put("plus", "");
        r2.put("minus", "-");
        r2.put("at", "");
        r2.put("multi", "");
        r2.put("long", "");
        r2.put("none", null);
        List<String> headers = new ArrayList<>(r1.keySet());
        Map<String, Object> cluster = new LinkedHashMap<>();
        cluster.put("cluster_id", "c1");
        cluster.put("is_admin", "true");
        cluster.put("allow_http", false);
        Map<String, Object> quota = new LinkedHashMap<>();
        quota.put("policy_id", "p");
        quota.put("limit_bytes", 9_007_199_254_740_991L);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("object_type", "t");
        extra.put("object_id", "o");
        extra.put("field_path", "data.a");
        extra.put("value_type", "string");
        extra.put("value", Workbook.SENSITIVE_REDACTED);
        Map<String, Object> other = new LinkedHashMap<>();
        other.put("name", "n");
        other.put("allow_private_network", true);
        other.put("allow_public_http", null);
        List<SheetData> sheets = List.of(
                new SheetData("12_ModelTemplates", headers, List.of(r1, r2), "Model rows",
                        Set.of(Map.entry(1, "api_key"))),
                new SheetData("01_Cluster", List.of("cluster_id", "is_admin", "allow_http"), List.of(cluster)),
                new SheetData("22_Members", List.of("group_id", "user_id"), List.of()),
                new SheetData("35_Quota", List.of("policy_id", "limit_bytes"), List.of(quota)),
                new SheetData("90_ExtraFields", Standalone.EXTRA_HEADERS, List.of(extra), "Nested",
                        Set.of(Map.entry(0, "value"))),
                new SheetData("Other's", List.of("name", "allow_private_network", "allow_public_http"),
                        List.of(other)));
        return new WorkbookData("model", "tpl-1", "Model's \"sheet\"", sheets);
    }

    private static byte[] reference() throws IOException {
        try (InputStream in = WorkbookTest.class.getResourceAsStream("/importexport/openpyxl-reference.xlsx")) {
            assertThat(in).as("openpyxl reference fixture").isNotNull();
            return in.readAllBytes();
        }
    }

    // ------------------------------------------------------------------ layout parity

    @Test
    void dumpWorkbook_sampleData_layoutMatchesOpenpyxlReference() throws IOException {
        // Given
        byte[] java = Workbook.dumpWorkbook(sample(), CLOCK);
        byte[] python = reference();

        // When
        List<String> javaLayout = describe(java);
        List<String> pythonLayout = describe(python);

        // Then
        List<String> mismatches = new ArrayList<>();
        for (int i = 0; i < Math.max(javaLayout.size(), pythonLayout.size()); i++) {
            String java1 = i < javaLayout.size() ? javaLayout.get(i) : "<missing>";
            String python1 = i < pythonLayout.size() ? pythonLayout.get(i) : "<missing>";
            if (!java1.equals(python1)) {
                mismatches.add("java:   " + java1 + "\npython: " + python1);
            }
        }
        assertThat(mismatches).isEmpty();
    }

    @Test
    void dumpWorkbook_readme_listsEverySheetWithHyperlinkAndClockTimestamp() throws IOException {
        // Given
        byte[] payload = Workbook.dumpWorkbook(sample(), CLOCK);

        // When
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(payload))) {
            XSSFSheet readme = wb.getSheet("00_ReadMe");

            // Then
            assertThat(wb.getSheetName(0)).isEqualTo("00_ReadMe");
            assertThat(readme.getLastRowNum()).isEqualTo(6);
            assertThat(readme.getRow(1).getCell(4).getStringCellValue())
                    .isEqualTo("2026-12-18T10:11:12.345678+00:00");
            XSSFHyperlink link = readme.getRow(6).getCell(5).getHyperlink();
            assertThat(link.getAddress()).isEqualTo("#'Other''s'!A1");
            assertThat(readme.getRow(1).getCell(6).getNumericCellValue()).isEqualTo(2.0);
        }
    }

    @Test
    void dumpWorkbook_formulaLikeText_staysPlainString() throws IOException {
        // Given
        byte[] payload = Workbook.dumpWorkbook(sample(), CLOCK);

        // When
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(payload))) {
            Row row = wb.getSheet("12_ModelTemplates").getRow(1);

            // Then
            assertThat(row.getCell(9).getStringCellValue()).isEqualTo("=SUM(A1:A2)");
            assertThat(row.getCell(10).getStringCellValue()).isEqualTo("+cmd");
            assertThat(row.getCell(12).getStringCellValue()).isEqualTo("@user");
        }
    }

    @Test
    void dumpWorkbook_tooLongText_raisesExcelCellLimit() {
        // Given
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("value", "x".repeat(32_768));
        WorkbookData data = new WorkbookData("model", "m", "M",
                List.of(new SheetData("12_ModelTemplates", List.of("value"), List.of(row))));

        // When / Then
        assertThatThrownBy(() -> Workbook.dumpWorkbook(data, CLOCK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("workbook value exceeds Excel's 32,767 character cell limit");
    }

    @Test
    void dumpWorkbook_floatsAndDates_writeOpenpyxlNumberText() throws IOException {
        // Given: values and the <v> texts openpyxl 3.1.5 writes for them ("%.16g", to_excel serials).
        List<Object> values = Arrays.asList(2.0, 1e20, 1.5e-7, 0.1 + 0.2, 123456789012345.67, -0.0, 1e16,
                9999999999999998.0, 0.0001, 0.00001234, LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000),
                LocalDate.of(1900, 1, 1), LocalDateTime.of(1900, 3, 1, 12, 0), 3.141592653589793);
        List<String> expectedText = List.of("2", "1e+20", "1.5e-07", "0.3", "123456789012345.7", "-0", "1e+16",
                "9999999999999998", "0.0001", "1.234e-05", "46024.12783707704", "1", "61.5", "3.141592653589793");
        List<String> headers = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < values.size(); i++) {
            headers.add("c" + i);
            row.put("c" + i, values.get(i));
        }
        WorkbookData data = new WorkbookData("model", "m", "M",
                List.of(new SheetData("12_ModelTemplates", headers, List.of(row))));

        // When
        byte[] payload = Workbook.dumpWorkbook(data, CLOCK);

        // Then
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(payload))) {
            Row written = wb.getSheet("12_ModelTemplates").getRow(1);
            List<String> raw = new ArrayList<>();
            for (int i = 0; i < values.size(); i++) {
                raw.add(((XSSFCell) written.getCell(i)).getRawValue());
            }
            assertThat(raw).containsExactlyElementsOf(expectedText);
        }
        // openpyxl reads "2" and "-0" back as int and keeps millisecond precision for datetimes.
        Map<String, Object> loaded = Workbook.loadWorkbookData(payload, "model").sheets().get(0).rows().get(0);
        assertThat(loaded.get("c0")).isEqualTo(2L);
        assertThat(loaded.get("c1")).isEqualTo(1e20);
        assertThat(loaded.get("c5")).isEqualTo(0L);
        assertThat(loaded.get("c10")).isEqualTo(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_000_000));
        assertThat(loaded.get("c11")).isEqualTo(LocalDateTime.of(1900, 1, 1, 0, 0));
        assertThat(loaded.get("c12")).isEqualTo(LocalDateTime.of(1900, 3, 1, 12, 0));
    }

    // ------------------------------------------------------------------ loading

    @Test
    void loadWorkbookData_openpyxlReference_decodesLikePython() throws IOException {
        // Given
        byte[] python = reference();

        // When
        WorkbookData data = Workbook.loadWorkbookData(python, "MODEL");

        // Then
        assertDecodedSample(data);
    }

    @Test
    void loadWorkbookData_javaDump_decodesLikePython() {
        // Given
        byte[] java = Workbook.dumpWorkbook(sample(), CLOCK);

        // When
        WorkbookData data = Workbook.loadWorkbookData(java, "model");

        // Then
        assertDecodedSample(data);
    }

    private static void assertDecodedSample(WorkbookData data) {
        assertThat(data.resourceType()).isEqualTo("model");
        assertThat(data.resourceId()).isEqualTo("tpl-1");
        assertThat(data.resourceName()).isEqualTo("Model's \"sheet\"");
        assertThat(data.formatVersion()).isEqualTo("1.0");
        assertThat(data.sheets()).extracting(SheetData::name).containsExactly(
                "12_ModelTemplates", "01_Cluster", "22_Members", "35_Quota", "90_ExtraFields", "Other's");
        SheetData models = data.sheets().get(0);
        assertThat(models.notes()).isEqualTo("Model rows");
        Map<String, Object> first = models.rows().get(0);
        assertThat(first.get("enabled")).isEqualTo(true);
        assertThat(first.get("api_key")).isEqualTo(Workbook.SENSITIVE_REDACTED);
        assertThat(first.get("count")).isEqualTo(12L);
        assertThat(first.get("big")).isEqualTo("1000000000000000");
        assertThat(first.get("ratio")).isEqualTo(0.25);
        assertThat(first.get("created")).isEqualTo(LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        assertThat(first.get("day")).isEqualTo(LocalDateTime.of(2026, 2, 3, 0, 0));
        assertThat(first.get("formula")).isEqualTo("=SUM(A1:A2)");
        assertThat(first.get("minus")).isEqualTo(" -flag");
        assertThat(first.get("multi")).isEqualTo("line one\nline two is a little longer than the first\nx");
        assertThat(first.get("none")).isNull();
        Map<String, Object> second = models.rows().get(1);
        assertThat(second.get("count")).isEqualTo(-3L);
        assertThat(second.get("big")).isEqualTo("-10000000000000000");
        assertThat(second.get("enabled")).isEqualTo(false);
        // openpyxl reads the empty strings back as None.
        assertThat(second.get("plus")).isNull();
        assertThat(second.get("multi")).isNull();
        assertThat(second.get("minus")).isEqualTo("-");
        assertThat(data.sheets().get(1).rows()).containsExactly(
                orderedMap("cluster_id", "c1", "is_admin", "true", "allow_http", false));
        assertThat(data.sheets().get(1).notes()).isEmpty();
        assertThat(data.sheets().get(2).rows()).isEmpty();
        assertThat(data.sheets().get(2).headers()).containsExactly("group_id", "user_id");
        assertThat(data.sheets().get(3).rows().get(0).get("limit_bytes")).isEqualTo("9007199254740991");
        assertThat(data.sheets().get(5).rows().get(0))
                .containsEntry("allow_private_network", true)
                .containsEntry("allow_public_http", null);
    }

    @Test
    void loadWorkbookData_emptyOrOversized_rejected() {
        // Given
        byte[] oversized = new byte[Workbook.MAX_WORKBOOK_BYTES + 1];

        // When / Then
        assertThatThrownBy(() -> Workbook.loadWorkbookData(new byte[0], "model"))
                .hasMessage("workbook is empty");
        assertThatThrownBy(() -> Workbook.loadWorkbookData(oversized, "model"))
                .hasMessage("workbook exceeds 20 MiB limit");
        assertThatThrownBy(() -> Workbook.loadWorkbookData("not a zip".getBytes(), "model"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("invalid xlsx workbook: ");
    }

    @Test
    void loadWorkbookData_wrongResourceType_reportsPythonRepr() {
        // Given
        byte[] payload = Workbook.dumpWorkbook(sample(), CLOCK);

        // When / Then
        assertThatThrownBy(() -> Workbook.loadWorkbookData(payload, "cluster"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("workbook resource_type 'model' does not match 'cluster'");
    }

    @Test
    void loadWorkbookData_manifestProblems_rejectedWithPythonMessages() throws IOException {
        // Given / When / Then
        assertThatThrownBy(() -> Workbook.loadWorkbookData(build(wb -> wb.createSheet("Other")), "model"))
                .hasMessage("missing required sheet: 00_ReadMe");
        assertThatThrownBy(() -> Workbook.loadWorkbookData(build(wb -> readme(wb)), "model"))
                .hasMessage("00_ReadMe contains no sheet manifest");
        assertThatThrownBy(() -> Workbook.loadWorkbookData(build(wb -> manifest(readme(wb), "2.0", "s")), "model"))
                .hasMessage("unsupported format_version: 2.0");
        assertThatThrownBy(() -> Workbook.loadWorkbookData(build(wb -> {
            XSSFSheet readme = readme(wb);
            manifest(readme, "1.0", "s");
            manifest(readme, "1.0", "s");
            sheet(wb, "s", "a");
        }), "model")).hasMessage("duplicate manifest sheet: s");
        assertThatThrownBy(() -> Workbook.loadWorkbookData(build(wb -> manifest(readme(wb), "1.0", "gone")), "model"))
                .hasMessage("manifest sheet missing: gone");
        assertThatThrownBy(() -> Workbook.loadWorkbookData(build(wb -> {
            manifest(readme(wb), "1.0", "s");
            sheet(wb, "s", "a", "", "c");
        }), "model")).hasMessage("blank header in sheet: s");
        assertThatThrownBy(() -> Workbook.loadWorkbookData(build(wb -> {
            manifest(readme(wb), "1.0", "s");
            sheet(wb, "s", "a", "a");
        }), "model")).hasMessage("duplicate header in sheet: s");
    }

    @Test
    void loadWorkbookData_blankRowsAndBlankManifestNames_skipped() throws IOException {
        // Given
        byte[] payload = build(wb -> {
            XSSFSheet readme = readme(wb);
            manifest(readme, "1.0", "s");
            manifest(readme, "1.0", "");
            XSSFSheet sheet = sheet(wb, "s", "a", "b");
            sheet.createRow(1).createCell(0).setCellValue("");
            Row data = sheet.createRow(2);
            data.createCell(0).setCellValue("x");
            data.createCell(1).setCellFormula("1+1");
        });

        // When
        WorkbookData data = Workbook.loadWorkbookData(payload, "model");

        // Then
        assertThat(data.sheets()).hasSize(1);
        assertThat(data.sheets().get(0).rows()).containsExactly(orderedMap("a", "x", "b", "=1+1"));
    }

    // ------------------------------------------------------------------ helpers

    private interface WorkbookBuilder {
        void build(XSSFWorkbook wb);
    }

    private static byte[] build(WorkbookBuilder builder) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            builder.build(wb);
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static XSSFSheet readme(XSSFWorkbook wb) {
        return sheet(wb, "00_ReadMe", "format_version", "resource_type", "source_resource_id",
                "source_resource_name", "exported_at", "sheet_name", "row_count", "notes");
    }

    private static XSSFSheet manifest(XSSFSheet readme, String version, String sheetName) {
        Row row = readme.createRow(readme.getLastRowNum() + 1);
        row.createCell(0).setCellValue(version);
        row.createCell(1).setCellValue("model");
        row.createCell(2).setCellValue("m");
        row.createCell(5).setCellValue(sheetName);
        return readme;
    }

    private static XSSFSheet sheet(XSSFWorkbook wb, String name, String... headers) {
        XSSFSheet sheet = wb.createSheet(name);
        Row row = sheet.createRow(0);
        for (int i = 0; i < headers.length; i++) {
            row.createCell(i).setCellValue(headers[i]);
        }
        return sheet;
    }

    private static Map<String, Object> orderedMap(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    /** Canonical layout description: everything openpyxl lets a reader observe about sheets and cells. */
    private static List<String> describe(byte[] payload) throws IOException {
        List<String> out = new ArrayList<>();
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(payload))) {
            for (Sheet sheet : wb) {
                XSSFSheet ws = (XSSFSheet) sheet;
                out.add("== " + ws.getSheetName());
                out.add("freeze=" + Arrays.toString(ws.getPaneInformation() == null ? null
                        : new int[] {ws.getPaneInformation().getHorizontalSplitPosition(),
                            ws.getPaneInformation().getVerticalSplitPosition()}));
                CellRangeAddress filter = ws.getCTWorksheet().isSetAutoFilter()
                        ? CellRangeAddress.valueOf(ws.getCTWorksheet().getAutoFilter().getRef()) : null;
                out.add("filter=" + (filter == null ? null : filter.formatAsString()));
                out.add("grid=" + ws.isDisplayGridlines() + " tab=" + hex(ws.getTabColor())
                        + " landscape=" + ws.getPrintSetup().getLandscape()
                        + " fitW=" + ws.getPrintSetup().getFitWidth() + " fitH=" + ws.getPrintSetup().getFitHeight()
                        + " fitToPage=" + ws.getFitToPage() + " repeat=" + ws.getRepeatingRows());
                out.add("margins=" + ws.getMargin(org.apache.poi.ss.usermodel.PageMargin.LEFT) + ","
                        + ws.getMargin(org.apache.poi.ss.usermodel.PageMargin.TOP) + ","
                        + ws.getMargin(org.apache.poi.ss.usermodel.PageMargin.HEADER));
                int maxCol = 0;
                for (Row row : ws) {
                    maxCol = Math.max(maxCol, row.getLastCellNum());
                }
                StringBuilder widths = new StringBuilder("widths=");
                for (int c = 0; c < maxCol; c++) {
                    widths.append(ws.getColumnWidth(c) / 256).append(',');
                }
                out.add(widths.toString());
                for (Row row : ws) {
                    for (Cell cell : row) {
                        out.add(describeCell((XSSFCell) cell));
                    }
                }
                for (XSSFDataValidation dv : ws.getDataValidations()) {
                    out.add("dv " + Arrays.toString(dv.getRegions().getCellRangeAddresses()) + " "
                            + Arrays.toString(dv.getValidationConstraint().getExplicitListValues())
                            + " blank=" + dv.getEmptyCellAllowed() + " err=" + dv.getShowErrorBox());
                }
                var formatting = ws.getSheetConditionalFormatting();
                for (int i = 0; i < formatting.getNumConditionalFormattings(); i++) {
                    var cf = formatting.getConditionalFormattingAt(i);
                    var rule = cf.getRule(0);
                    out.add("cf " + Arrays.toString(cf.getFormattingRanges()) + " " + rule.getFormula1() + " fill="
                            + hex((XSSFColor) rule.getPatternFormatting().getFillForegroundColorColor()));
                }
            }
        }
        return out;
    }

    private static String describeCell(XSSFCell cell) {
        XSSFCellStyle style = cell.getCellStyle();
        XSSFFont font = style.getFont();
        String fill = style.getFillPattern().name() + ":" + hex(style.getFillForegroundColorColor());
        String fontText = font.getBold() + ":" + font.getUnderline() + ":"
                + (font.getXSSFColor() == null ? null : font.getXSSFColor().isThemed()
                ? "theme" + font.getXSSFColor().getTheme() : hex(font.getXSSFColor()));
        var ctAlign = style.getCoreXf().getAlignment();
        String align = ctAlign == null ? "none"
                : (ctAlign.isSetHorizontal() ? ctAlign.getHorizontal().toString() : "unset") + ":"
                        + (ctAlign.isSetVertical() ? ctAlign.getVertical().toString() : "unset") + ":"
                        + (ctAlign.isSetWrapText() && ctAlign.getWrapText());
        XSSFHyperlink link = cell.getHyperlink();
        return cell.getAddress() + " type=" + cell.getCellType() + " value=" + value(cell)
                + " fmt=" + style.getDataFormatString() + " fill=" + fill + " font=" + fontText + " align=" + align
                + " link=" + (link == null ? null : link.getAddress());
    }

    private static String value(XSSFCell cell) {
        switch (cell.getCellType()) {
            case STRING:
                return "'" + cell.getStringCellValue() + "'";
            case NUMERIC:
                return cell.getRawValue();
            case BOOLEAN:
                return String.valueOf(cell.getBooleanCellValue());
            default:
                return String.valueOf(cell.getCTCell().getT());
        }
    }

    private static String hex(XSSFColor color) {
        return color == null || color.getARGBHex() == null ? null : color.getARGBHex();
    }
}
