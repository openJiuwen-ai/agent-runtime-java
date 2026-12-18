/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.poi.common.usermodel.HyperlinkType;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.ComparisonOperator;
import org.apache.poi.ss.usermodel.DataValidation;
import org.apache.poi.ss.usermodel.DataValidationConstraint;
import org.apache.poi.ss.usermodel.DataValidationHelper;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.FontFamily;
import org.apache.poi.ss.usermodel.FontScheme;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.PageMargin;
import org.apache.poi.ss.usermodel.PatternFormatting;
import org.apache.poi.ss.usermodel.PrintSetup;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.SheetConditionalFormatting;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.DefaultIndexedColorMap;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFConditionalFormattingRule;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFHyperlink;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCellAlignment;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTFont;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of manager_server/core/import_export/workbook.py.
 *
 * <p>Workbook transport for the import/export framework: dumps a {@link WorkbookData} into a styled
 * {@code .xlsx} (the Python side uses openpyxl, this port uses Apache POI with the same sheet names, header
 * rows, column layout, fills, data validations and conditional formatting) and loads an uploaded workbook back
 * into a {@link WorkbookData}.
 *
 * @since 2026-12-18
 */
public final class Workbook {
    private static final Logger LOG = LoggerFactory.getLogger(Workbook.class);

    /** Placeholder written instead of sensitive values; highlighted in every exported sheet. */
    public static final String SENSITIVE_REDACTED = "__SENSITIVE_REDACTED__";

    /** Upper bound for both exported and uploaded workbooks (20 MiB). */
    public static final int MAX_WORKBOOK_BYTES = 20 * 1024 * 1024;

    private static final String HEADER_FILL = "1F4E78";
    private static final String HEADER_FONT_COLOR = "FFFFFF";
    private static final String ID_FILL = "E7E6E6";
    private static final String SENSITIVE_FILL = "FFF2CC";
    private static final String README_FILL = "D9EAF7";
    /** Theme color index of the default text font (openpyxl's default font). */
    private static final long THEME_TEXT = 1L;
    /** Theme color index used by openpyxl's built-in "Hyperlink" style. */
    private static final long THEME_HYPERLINK = 10L;
    private static final String DATETIME_NUMBER_FORMAT = "yyyy-mm-dd h:mm:ss";
    private static final String DATE_NUMBER_FORMAT = "yyyy-mm-dd";
    private static final Map<String, String> TAB_COLORS = Map.of(
            "0", "5B9BD5",
            "1", "70AD47",
            "2", "ED7D31",
            "3", "A5A5A5",
            "9", "8064A2");
    private static final String DEFAULT_TAB_COLOR = "5B9BD5";
    private static final Set<String> EXTRA_ID_HEADERS = Set.of(
            "cluster_id", "resource_id", "template_id", "container_id", "policy_id");
    private static final Set<String> BOOLEAN_HEADERS = Set.of(
            "enabled", "is_admin", "allow_http", "allow_private_network", "allow_public_http");
    private static final List<String> README_HEADERS = List.of(
            "format_version",
            "resource_type",
            "source_resource_id",
            "source_resource_name",
            "exported_at",
            "sheet_name",
            "row_count",
            "notes");
    private static final String README_SHEET = "00_ReadMe";
    private static final int EXCEL_CELL_CHAR_LIMIT = 32_767;
    private static final BigInteger EXCEL_INT_LIMIT = BigInteger.TEN.pow(15);
    private static final int MAX_EXCEL_ROWS = 1_048_576;
    private static final int AUTOSIZE_SAMPLE_ROWS = 500;
    private static final Pattern LINE_BREAKS =
            Pattern.compile("\r\n|[\n\r\u000B\u000C\u001C\u001D\u001E\u0085\u2028\u2029]");
    private static final Pattern INTEGER_TEXT = Pattern.compile("[+-]?\\d+");

    private Workbook() {
    }

    /**
     * Serialises a workbook model into {@code .xlsx} bytes.
     *
     * @param data workbook model
     * @return xlsx bytes
     * @throws IllegalArgumentException when a cell exceeds Excel's limits or the file exceeds 20 MiB
     */
    public static byte[] dumpWorkbook(WorkbookData data) {
        return dumpWorkbook(data, Clock.systemUTC());
    }

    /**
     * Serialises a workbook model into {@code .xlsx} bytes with an explicit clock for {@code exported_at}.
     *
     * @param data workbook model
     * @param clock clock used for the {@code exported_at} column
     * @return xlsx bytes
     * @throws IllegalArgumentException when a cell exceeds Excel's limits or the file exceeds 20 MiB
     */
    public static byte[] dumpWorkbook(WorkbookData data, Clock clock) {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Styles styles = new Styles(wb);
            XSSFSheet readme = wb.createSheet(README_SHEET);
            appendRow(readme, new ArrayList<>(README_HEADERS), styles);
            String exportedAt = pyIsoformat(OffsetDateTime.now(clock.withZone(ZoneOffset.UTC)));
            for (SheetData sheet : data.sheets()) {
                appendSafeRow(readme, List.of(
                        data.formatVersion(),
                        data.resourceType(),
                        data.resourceId(),
                        data.resourceName(),
                        exportedAt,
                        sheet.name(),
                        (long) sheet.rows().size(),
                        sheet.notes()), styles);
                XSSFCell linkCell = readme.getRow(readme.getLastRowNum()).getCell(5);
                linkCell.setHyperlink(sheetLink(wb, sheet.name()));
                styles.apply(linkCell, StyleChange.HYPERLINK);
            }
            applySheetStyle(wb, readme, README_HEADERS, styles);
            for (int r = 1; r <= readme.getLastRowNum(); r++) {
                Row row = readme.getRow(r);
                if (row == null) {
                    continue;
                }
                for (int c = 0; c < Math.min(README_HEADERS.size(), 5); c++) {
                    Cell cell = row.getCell(c);
                    if (cell != null) {
                        styles.apply(cell, StyleChange.README_FILL);
                    }
                }
            }

            for (SheetData sheet : data.sheets()) {
                XSSFSheet ws = wb.createSheet(sheet.name());
                List<String> headers = sheet.headers();
                appendRow(ws, new ArrayList<>(headers), styles);
                Set<? extends Map.Entry<Integer, String>> sensitive = sheet.sensitiveCells();
                int rowIndex = 2;
                for (Map<String, Object> record : sheet.rows()) {
                    List<Object> values = new ArrayList<>(headers.size());
                    for (String header : headers) {
                        values.add(record.get(header));
                    }
                    appendSafeRow(ws, values, styles);
                    for (String header : headers) {
                        if (sensitive.contains(new AbstractMap.SimpleImmutableEntry<>(rowIndex - 2, header))) {
                            Cell cell = ws.getRow(rowIndex - 1).getCell(headers.indexOf(header));
                            styles.apply(cell, StyleChange.SENSITIVE_FILL);
                        }
                    }
                    rowIndex++;
                }
                applySheetStyle(wb, ws, headers, styles);
            }

            ByteArrayOutputStream output = new ByteArrayOutputStream();
            wb.write(output);
            if (output.size() > MAX_WORKBOOK_BYTES) {
                throw new IllegalArgumentException("workbook exceeds 20 MiB limit");
            }
            return output.toByteArray();
        } catch (IOException exc) {
            throw new IllegalStateException("failed to serialise workbook: " + exc.getMessage(), exc);
        }
    }

    /**
     * Parses uploaded {@code .xlsx} bytes into a workbook model and validates the manifest.
     *
     * @param raw uploaded bytes
     * @param expectedResourceType resource type the route was called for
     * @return decoded workbook
     * @throws IllegalArgumentException with the same messages as the Python {@code ValueError}s
     */
    public static WorkbookData loadWorkbookData(byte[] raw, String expectedResourceType) {
        if (raw == null || raw.length == 0) {
            throw new IllegalArgumentException("workbook is empty");
        }
        if (raw.length > MAX_WORKBOOK_BYTES) {
            throw new IllegalArgumentException("workbook exceeds 20 MiB limit");
        }
        XSSFWorkbook wb;
        try {
            wb = new XSSFWorkbook(new ByteArrayInputStream(raw));
        } catch (IOException | RuntimeException exc) {
            // Mirrors the Python `except Exception`: any parser failure means the upload is not a valid xlsx.
            throw new IllegalArgumentException("invalid xlsx workbook: " + exc.getMessage(), exc);
        }
        try (wb) {
            return decode(wb, expectedResourceType);
        } catch (IOException exc) {
            throw new IllegalStateException("failed to close workbook: " + exc.getMessage(), exc);
        }
    }

    private static WorkbookData decode(XSSFWorkbook wb, String expectedResourceType) {
        XSSFSheet readme = wb.getSheet(README_SHEET);
        if (readme == null) {
            throw new IllegalArgumentException("missing required sheet: 00_ReadMe");
        }
        int readmeCols = maxColumn(readme);
        List<String> headers = headerRow(readme, readmeCols);
        List<Map<String, Object>> metadataRows = new ArrayList<>();
        for (List<Object> values : valueRows(readme, readmeCols)) {
            Map<String, Object> meta = new LinkedHashMap<>();
            int n = Math.min(headers.size(), values.size());
            for (int i = 0; i < n; i++) {
                meta.put(headers.get(i), values.get(i));
            }
            metadataRows.add(meta);
        }
        if (metadataRows.isEmpty()) {
            throw new IllegalArgumentException("00_ReadMe contains no sheet manifest");
        }
        Map<String, Object> first = metadataRows.get(0);
        String resourceType = Roles.pyStrOrEmpty(first.get("resource_type")).strip().toLowerCase(Locale.ROOT);
        String expected = expectedResourceType == null ? "" : expectedResourceType;
        if (!resourceType.equals(expected.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("workbook resource_type " + pyRepr(resourceType)
                    + " does not match " + pyRepr(expected));
        }
        String formatVersion = Roles.pyStrOrEmpty(first.get("format_version")).strip();
        if (!"1.0".equals(formatVersion)) {
            throw new IllegalArgumentException("unsupported format_version: " + formatVersion);
        }

        List<SheetData> sheets = new ArrayList<>();
        Set<String> seenSheets = new HashSet<>();
        for (Map<String, Object> manifest : metadataRows) {
            String name = Roles.pyStrOrEmpty(manifest.get("sheet_name")).strip();
            if (name.isEmpty()) {
                continue;
            }
            if (seenSheets.contains(name)) {
                throw new IllegalArgumentException("duplicate manifest sheet: " + name);
            }
            seenSheets.add(name);
            XSSFSheet ws = wb.getSheet(name);
            if (ws == null || !ws.getSheetName().equals(name)) {
                throw new IllegalArgumentException("manifest sheet missing: " + name);
            }
            int cols = maxColumn(ws);
            List<String> sheetHeaders = headerRow(ws, cols);
            for (String header : sheetHeaders) {
                if (header.isEmpty()) {
                    throw new IllegalArgumentException("blank header in sheet: " + name);
                }
            }
            if (sheetHeaders.size() != new HashSet<>(sheetHeaders).size()) {
                throw new IllegalArgumentException("duplicate header in sheet: " + name);
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (List<Object> values : valueRows(ws, cols)) {
                boolean blank = true;
                for (Object value : values) {
                    if (value != null && !"".equals(value)) {
                        blank = false;
                        break;
                    }
                }
                if (blank) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                int n = Math.min(sheetHeaders.size(), values.size());
                for (int i = 0; i < n; i++) {
                    row.put(sheetHeaders.get(i), values.get(i));
                }
                rows.add(row);
            }
            sheets.add(new SheetData(name, sheetHeaders, rows,
                    Roles.pyStrOrEmpty(manifest.get("notes")), new HashSet<>()));
        }
        return new WorkbookData(
                resourceType,
                Roles.pyStrOrEmpty(first.get("source_resource_id")),
                Roles.pyStrOrEmpty(first.get("source_resource_name")),
                sheets,
                formatVersion,
                new LinkedHashMap<>());
    }

    // ------------------------------------------------------------------ cell values

    /**
     * Normalises a Python-side value for an Excel cell. Excel stores only 15 significant digits in numeric
     * cells, so larger integers are written as text.
     */
    private static Object cellValue(Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte
                || value instanceof BigInteger) {
            BigInteger big = value instanceof BigInteger ? (BigInteger) value
                    : BigInteger.valueOf(((Number) value).longValue());
            if (big.abs().compareTo(EXCEL_INT_LIMIT) >= 0) {
                return big.toString();
            }
            return value instanceof BigInteger ? Long.valueOf(big.longValue()) : value;
        }
        if (value instanceof String) {
            String text = (String) value;
            if (text.codePointCount(0, text.length()) > EXCEL_CELL_CHAR_LIMIT) {
                throw new IllegalArgumentException("workbook value exceeds Excel's 32,767 character cell limit");
            }
            return text;
        }
        if (value == null || value instanceof Double || value instanceof Float || value instanceof Boolean
                || value instanceof LocalDateTime || value instanceof LocalDate) {
            return value;
        }
        if (value instanceof OffsetDateTime || value instanceof ZonedDateTime || value instanceof Instant) {
            // Excel has no time zones; aware datetimes are written as naive UTC.
            return toUtcLocal(value);
        }
        if (value instanceof java.util.Date) {
            return LocalDateTime.ofInstant(((java.util.Date) value).toInstant(), ZoneOffset.UTC);
        }
        return Roles.pyStr(value);
    }

    private static LocalDateTime toUtcLocal(Object value) {
        if (value instanceof OffsetDateTime) {
            return ((OffsetDateTime) value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        }
        return LocalDateTime.ofInstant((Instant) value, ZoneOffset.UTC);
    }

    /** Appends values as a new row without allowing configuration text to become an Excel formula. */
    private static void appendSafeRow(XSSFSheet ws, List<Object> values, Styles styles) {
        List<Object> cellValues = new ArrayList<>(values.size());
        for (Object value : values) {
            cellValues.add(cellValue(value));
        }
        // POI never interprets setCellValue(String) as a formula, so text such as "=SUM(..)" stays a string
        // cell exactly like openpyxl's forced data_type "s".
        appendRow(ws, cellValues, styles);
    }

    private static void appendRow(XSSFSheet ws, List<Object> values, Styles styles) {
        int rowIndex = ws.getPhysicalNumberOfRows() == 0 ? 0 : ws.getLastRowNum() + 1;
        Row row = ws.createRow(rowIndex);
        for (int i = 0; i < values.size(); i++) {
            Cell cell = row.createCell(i);
            Object value = values.get(i);
            // openpyxl writes None and "" as cells without a value (an empty string keeps the inline-string
            // type); both read back as None.
            if (value == null) {
                continue;
            }
            if ("".equals(value)) {
                ((XSSFCell) cell).getCTCell().setT(STCellType.INLINE_STR);
                continue;
            }
            styles.written.put(cell, value);
            if (value instanceof String) {
                cell.setCellValue((String) value);
            } else if (value instanceof Boolean) {
                cell.setCellValue((Boolean) value);
            } else if (value instanceof Integer || value instanceof Long || value instanceof Short
                    || value instanceof Byte) {
                cell.setCellValue(((Number) value).doubleValue());
                // openpyxl writes integers without a fractional part ("12", not "12.0"), so they read back as int.
                ((XSSFCell) cell).getCTCell().setV(Long.toString(((Number) value).longValue()));
            } else if (value instanceof Number) {
                setNumericText(cell, ((Number) value).doubleValue());
            } else if (value instanceof LocalDateTime) {
                setNumericText(cell, excelSerial((LocalDateTime) value));
                styles.apply(cell, StyleChange.DATETIME_FORMAT);
            } else if (value instanceof LocalDate) {
                setNumericText(cell, excelSerial(((LocalDate) value).atStartOfDay()));
                styles.apply(cell, StyleChange.DATE_FORMAT);
            } else {
                cell.setCellValue(Roles.pyStr(value));
            }
        }
    }

    /**
     * Writes a numeric cell with openpyxl's text form of the number ({@code safe_string}: {@code "%.16g"}, and an
     * empty value for NaN/infinity), so integral floats are stored as {@code "2"} like Python does.
     */
    private static void setNumericText(Cell cell, double number) {
        if (Double.isNaN(number) || Double.isInfinite(number)) {
            cell.setCellValue(0.0);
            ((XSSFCell) cell).getCTCell().setV("");
            return;
        }
        cell.setCellValue(number);
        ((XSSFCell) cell).getCTCell().setV(pyFormatG16(number));
    }

    /** Python {@code "%.16g" % value} for a finite double. */
    static String pyFormatG16(double value) {
        if (value == 0.0) {
            return (1.0 / value < 0) ? "-0" : "0";
        }
        BigDecimal rounded = new BigDecimal(value).round(new MathContext(16, RoundingMode.HALF_EVEN));
        int exponent = rounded.precision() - rounded.scale() - 1;
        if (exponent < -4 || exponent >= 16) {
            BigDecimal mantissa = rounded.movePointLeft(exponent).stripTrailingZeros();
            String digits = mantissa.toPlainString();
            String sign = exponent < 0 ? "-" : "+";
            int abs = Math.abs(exponent);
            return digits + "e" + sign + (abs < 10 ? "0" : "") + abs;
        }
        BigDecimal stripped = rounded.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0).toPlainString() : stripped.toPlainString();
    }

    /**
     * openpyxl {@code to_excel}: whole days since 1899-12-30 (minus one up to 1900-02-28, Excel's leap-year bug)
     * plus the time of day as a fraction with microsecond precision.
     */
    static double excelSerial(LocalDateTime value) {
        long days = ChronoUnit.DAYS.between(LocalDate.of(1899, 12, 30), value.toLocalDate());
        if (days > 0 && days <= 60) {
            days -= 1;
        }
        double seconds = value.getHour() * 3600 + value.getMinute() * 60 + value.getSecond()
                + value.getNano() / 1000 / 1_000_000.0;
        return days + seconds / 86_400;
    }

    // ------------------------------------------------------------------ styling

    private static void applySheetStyle(XSSFWorkbook wb, XSSFSheet ws, List<String> headers, Styles styles) {
        int lastCol = Math.max(headers.size(), 1);
        String lastColLetter = CellReference.convertNumToColString(lastCol - 1);
        int maxRow = Math.max(ws.getLastRowNum() + 1, 1);
        ws.createFreezePane(0, 1);
        ws.setAutoFilter(CellRangeAddress.valueOf("A1:" + lastColLetter + maxRow));
        ws.setDisplayGridlines(false);
        String title = ws.getSheetName();
        String tab = TAB_COLORS.getOrDefault(title.isEmpty() ? "" : title.substring(0, 1), DEFAULT_TAB_COLOR);
        ws.setTabColor(color(tab));
        PrintSetup printSetup = ws.getPrintSetup();
        printSetup.setLandscape(true);
        printSetup.setFitWidth((short) 1);
        printSetup.setFitHeight((short) 0);
        ws.setFitToPage(true);
        ws.setRepeatingRows(CellRangeAddress.valueOf("1:1"));
        // openpyxl's default page margins (POI's defaults are narrower).
        ws.setMargin(PageMargin.LEFT, 0.75);
        ws.setMargin(PageMargin.RIGHT, 0.75);
        ws.setMargin(PageMargin.TOP, 1.0);
        ws.setMargin(PageMargin.BOTTOM, 1.0);
        ws.setMargin(PageMargin.HEADER, 0.5);
        ws.setMargin(PageMargin.FOOTER, 0.5);

        Row headerRow = ws.getRow(0);
        if (headerRow != null) {
            for (Cell cell : headerRow) {
                styles.apply(cell, StyleChange.HEADER);
            }
        }
        int sheetMaxRow = ws.getLastRowNum() + 1;
        DataValidationHelper helper = ws.getDataValidationHelper();
        for (int col = 0; col < headers.size(); col++) {
            String header = headers.get(col);
            if (header.endsWith("_id") || EXTRA_ID_HEADERS.contains(header)) {
                for (int r = 2; r <= sheetMaxRow; r++) {
                    styles.apply(cellAt(ws, r - 1, col), StyleChange.ID_FILL);
                }
            }
            if (BOOLEAN_HEADERS.contains(header)) {
                DataValidationConstraint constraint = helper.createExplicitListConstraint(
                        new String[] {"true", "false"});
                DataValidation validation = helper.createValidation(
                        constraint, new CellRangeAddressList(1, MAX_EXCEL_ROWS - 1, col, col));
                validation.setEmptyCellAllowed(true);
                validation.setShowErrorBox(false);
                validation.setShowPromptBox(false);
                // POI maps suppress=true to showDropDown="false", which (counter-intuitively) is the visible
                // in-cell arrow, matching openpyxl's default showDropDown=False.
                validation.setSuppressDropDownArrow(true);
                ws.addValidationData(validation);
            }
        }
        int maxCol = maxColumn(ws);
        for (int r = 1; r < sheetMaxRow; r++) {
            for (int c = 0; c < maxCol; c++) {
                styles.apply(cellAt(ws, r, c), StyleChange.BODY_ALIGNMENT);
            }
        }
        SheetConditionalFormatting formatting = ws.getSheetConditionalFormatting();
        XSSFConditionalFormattingRule rule = (XSSFConditionalFormattingRule) formatting
                .createConditionalFormattingRule(ComparisonOperator.EQUAL, "\"" + SENSITIVE_REDACTED + "\"");
        // openpyxl PatternFill("solid", fgColor=...): a solid pattern with only the foreground color.
        PatternFormatting fill = rule.createPatternFormatting();
        fill.setFillPattern(PatternFormatting.SOLID_FOREGROUND);
        fill.setFillForegroundColor(color(SENSITIVE_FILL));
        formatting.addConditionalFormatting(
                new CellRangeAddress[] {
                    CellRangeAddress.valueOf("A2:" + lastColLetter + Math.max(sheetMaxRow, 2))},
                rule);
        autosize(ws, styles);
    }

    private static Cell cellAt(XSSFSheet ws, int rowIndex, int colIndex) {
        Row row = ws.getRow(rowIndex);
        if (row == null) {
            row = ws.createRow(rowIndex);
        }
        Cell cell = row.getCell(colIndex);
        return cell == null ? row.createCell(colIndex) : cell;
    }

    private static void autosize(XSSFSheet ws, Styles styles) {
        int maxCol = maxColumn(ws);
        int lastRow = ws.getLastRowNum();
        for (int col = 0; col < maxCol; col++) {
            int width = 10;
            int sampled = 0;
            for (int r = 0; r <= lastRow && sampled < AUTOSIZE_SAMPLE_ROWS; r++, sampled++) {
                Row row = ws.getRow(r);
                Cell cell = row == null ? null : row.getCell(col);
                String value = displayText(cell, styles);
                int longest = 0;
                for (String line : splitlines(value)) {
                    longest = Math.max(longest, line.codePointCount(0, line.length()));
                }
                width = Math.max(width, Math.min(55, longest + 2));
            }
            ws.setColumnWidth(col, width * 256);
        }
    }

    private static List<String> splitlines(String value) {
        List<String> lines = new ArrayList<>();
        if (value.isEmpty()) {
            return lines;
        }
        for (String part : LINE_BREAKS.split(value, -1)) {
            lines.add(part);
        }
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }

    /** Text of a cell as Python's {@code str(cell.value)} renders it ("" for empty cells). */
    private static String displayText(Cell cell, Styles styles) {
        if (cell == null) {
            return "";
        }
        // openpyxl keeps the written Python object in cell.value (a float stays 2.0, a date has no time part).
        Object value = styles.written.containsKey(cell) ? styles.written.get(cell) : readCell(cell);
        if (value == null) {
            return "";
        }
        if (value instanceof LocalDate) {
            return value.toString();
        }
        if (value instanceof LocalDateTime && DATE_NUMBER_FORMAT.equals(cell.getCellStyle().getDataFormatString())) {
            return ((LocalDateTime) value).toLocalDate().toString();
        }
        return Roles.pyStr(value);
    }

    /** openpyxl {@code Color("RRGGBB")}: the hex is stored as ARGB with a {@code 00} alpha byte. */
    private static XSSFColor color(String hex) {
        byte[] argb = new byte[] {
            0,
            (byte) Integer.parseInt(hex.substring(0, 2), 16),
            (byte) Integer.parseInt(hex.substring(2, 4), 16),
            (byte) Integer.parseInt(hex.substring(4, 6), 16)};
        return new XSSFColor(argb, new DefaultIndexedColorMap());
    }

    /**
     * Readme link to a sheet. openpyxl stores {@code cell.hyperlink = "#'name'!A1"} as an external relationship
     * whose target is that text; a name that is not a valid URI falls back to an in-document location.
     */
    private static XSSFHyperlink sheetLink(XSSFWorkbook wb, String sheetName) {
        String location = quoteSheetname(sheetName) + "!A1";
        try {
            XSSFHyperlink link = wb.getCreationHelper().createHyperlink(HyperlinkType.URL);
            link.setAddress("#" + location);
            return link;
        } catch (IllegalArgumentException exc) {
            LOG.debug("sheet name {} is not URI-safe; using an in-document hyperlink", sheetName, exc);
            XSSFHyperlink link = wb.getCreationHelper().createHyperlink(HyperlinkType.DOCUMENT);
            link.setAddress(location);
            return link;
        }
    }

    /** Kinds of incremental style change; mirrors openpyxl's per-attribute style assignment. */
    private enum StyleChange {
        HEADER, ID_FILL, SENSITIVE_FILL, README_FILL, HYPERLINK, BODY_ALIGNMENT, DATETIME_FORMAT, DATE_FORMAT
    }

    /**
     * Caches derived cell styles. openpyxl assigns fill, font and alignment independently; POI styles are whole
     * objects, so each change clones the cell's current style once per (style, change) pair.
     */
    private static final class Styles {
        private final XSSFWorkbook wb;
        private final Map<String, XSSFCellStyle> cache = new HashMap<>();
        /** Values as written (openpyxl keeps them in {@code cell.value}); autosize renders these with str(). */
        private final Map<Cell, Object> written = new IdentityHashMap<>();
        private XSSFFont headerFont;
        private XSSFFont hyperlinkFont;

        Styles(XSSFWorkbook wb) {
            this.wb = wb;
            // openpyxl's default font uses the theme text color (theme 1) instead of POI's indexed black.
            themeColor(wb.getFontAt(0).getCTFont(), THEME_TEXT);
        }

        void apply(Cell cell, StyleChange change) {
            XSSFCellStyle current = (XSSFCellStyle) cell.getCellStyle();
            String key = current.getIndex() + "|" + change.name();
            XSSFCellStyle derived = cache.get(key);
            if (derived == null) {
                derived = wb.createCellStyle();
                derived.cloneStyleFrom(current);
                mutate(derived, change);
                cache.put(key, derived);
            }
            cell.setCellStyle(derived);
        }

        private void mutate(XSSFCellStyle style, StyleChange change) {
            switch (change) {
                case HEADER:
                    solidFill(style, HEADER_FILL);
                    style.setFont(headerFont());
                    style.setAlignment(HorizontalAlignment.CENTER);
                    style.setVerticalAlignment(VerticalAlignment.CENTER);
                    style.setWrapText(true);
                    break;
                case ID_FILL:
                    solidFill(style, ID_FILL);
                    break;
                case SENSITIVE_FILL:
                    solidFill(style, SENSITIVE_FILL);
                    break;
                case README_FILL:
                    solidFill(style, README_FILL);
                    break;
                case HYPERLINK:
                    // openpyxl's built-in "Hyperlink" named style: its font, the default fill and border.
                    style.setFont(hyperlinkFont());
                    style.getCoreXf().setFillId(0);
                    style.getCoreXf().setBorderId(0);
                    break;
                case BODY_ALIGNMENT:
                    // Alignment(vertical="top", wrap_text=True) replaces the alignment, leaving horizontal unset.
                    style.setVerticalAlignment(VerticalAlignment.TOP);
                    style.setWrapText(true);
                    CTCellAlignment alignment = style.getCoreXf().getAlignment();
                    if (alignment != null && alignment.isSetHorizontal()) {
                        alignment.unsetHorizontal();
                    }
                    break;
                case DATETIME_FORMAT:
                    style.setDataFormat(wb.createDataFormat().getFormat(DATETIME_NUMBER_FORMAT));
                    break;
                case DATE_FORMAT:
                    style.setDataFormat(wb.createDataFormat().getFormat(DATE_NUMBER_FORMAT));
                    break;
                default:
                    throw new IllegalStateException("unknown style change: " + change);
            }
        }

        private void solidFill(XSSFCellStyle style, String hex) {
            style.setFillForegroundColor(color(hex));
            style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        }

        /** openpyxl {@code Font(color="FFFFFF", bold=True)}: no name or size of its own. */
        private XSSFFont headerFont() {
            if (headerFont == null) {
                headerFont = wb.createFont();
                CTFont ct = headerFont.getCTFont();
                while (ct.sizeOfNameArray() > 0) {
                    ct.removeName(0);
                }
                while (ct.sizeOfSzArray() > 0) {
                    ct.removeSz(0);
                }
                headerFont.setBold(true);
                headerFont.setColor(color(HEADER_FONT_COLOR));
            }
            return headerFont;
        }

        /** Font of openpyxl's built-in "Hyperlink" style: Calibri 12, family 2, minor scheme, theme color 10. */
        private XSSFFont hyperlinkFont() {
            if (hyperlinkFont == null) {
                hyperlinkFont = wb.createFont();
                hyperlinkFont.setFontName("Calibri");
                hyperlinkFont.setFamily(FontFamily.SWISS);
                hyperlinkFont.setFontHeightInPoints((short) 12);
                hyperlinkFont.setScheme(FontScheme.MINOR);
                themeColor(hyperlinkFont.getCTFont(), THEME_HYPERLINK);
            }
            return hyperlinkFont;
        }

        /** Replaces the font color with a theme color (no indexed or rgb attribute). */
        private static void themeColor(CTFont font, long theme) {
            while (font.sizeOfColorArray() > 0) {
                font.removeColor(0);
            }
            font.addNewColor().setTheme(theme);
        }
    }

    // ------------------------------------------------------------------ reading

    /** Python {@code ws.max_column}: widest row of the sheet (1-based count), at least 1. */
    private static int maxColumn(XSSFSheet ws) {
        int max = 0;
        for (Row row : ws) {
            max = Math.max(max, row.getLastCellNum());
        }
        return Math.max(max, 1);
    }

    private static List<String> headerRow(XSSFSheet ws, int cols) {
        Row row = ws.getRow(0);
        List<String> headers = new ArrayList<>(cols);
        for (int c = 0; c < cols; c++) {
            Cell cell = row == null ? null : row.getCell(c);
            Object value = cell == null ? null : readCell(cell);
            headers.add(Roles.pyStrOrEmpty(value).strip());
        }
        return headers;
    }

    /** Values of rows 2..max_row over columns 1..max_column, like openpyxl {@code iter_rows(values_only)}. */
    private static List<List<Object>> valueRows(XSSFSheet ws, int cols) {
        List<List<Object>> result = new ArrayList<>();
        if (ws.getPhysicalNumberOfRows() == 0) {
            return result;
        }
        int lastRow = ws.getLastRowNum();
        for (int r = 1; r <= lastRow; r++) {
            Row row = ws.getRow(r);
            List<Object> values = new ArrayList<>(cols);
            for (int c = 0; c < cols; c++) {
                Cell cell = row == null ? null : row.getCell(c);
                values.add(cell == null ? null : readCell(cell));
            }
            result.add(values);
        }
        return result;
    }

    /**
     * Reads a cell value with openpyxl's typing: numbers without a decimal point or exponent become integers,
     * date-formatted numbers become datetimes, formulas are returned as their {@code =...} text (data_only=False).
     */
    private static Object readCell(Cell cell) {
        CellType type = cell.getCellType();
        switch (type) {
            case BLANK:
            case _NONE:
                return null;
            case STRING:
                if (cell instanceof XSSFCell && isValuelessInlineString((XSSFCell) cell)) {
                    // openpyxl writes "" as an inline-string cell without content and reads it back as None.
                    return null;
                }
                return cell.getStringCellValue();
            case BOOLEAN:
                return cell.getBooleanCellValue();
            case FORMULA:
                return "=" + cell.getCellFormula();
            case ERROR:
                return cell instanceof XSSFCell ? ((XSSFCell) cell).getErrorCellString()
                        : String.valueOf(cell.getErrorCellValue());
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(cell)) {
                    return cell.getLocalDateTimeCellValue();
                }
                String raw = cell instanceof XSSFCell ? ((XSSFCell) cell).getRawValue() : null;
                if (raw != null && INTEGER_TEXT.matcher(raw.strip()).matches()) {
                    BigInteger big = new BigInteger(raw.strip());
                    return big.bitLength() < 64 ? (Object) big.longValue() : big;
                }
                if (raw != null) {
                    try {
                        return new BigDecimal(raw.strip()).doubleValue();
                    } catch (NumberFormatException exc) {
                        return cell.getNumericCellValue();
                    }
                }
                return cell.getNumericCellValue();
            default:
                return null;
        }
    }

    private static boolean isValuelessInlineString(XSSFCell cell) {
        var ct = cell.getCTCell();
        return ct.getT() == STCellType.INLINE_STR && !ct.isSetIs() && !ct.isSetV();
    }

    // ------------------------------------------------------------------ helpers

    /** openpyxl {@code quote_sheetname}: always quotes, doubling embedded quotes. */
    static String quoteSheetname(String sheetname) {
        return "'" + sheetname.replace("'", "''") + "'";
    }

    /** Python {@code datetime.isoformat()} for an aware UTC datetime. */
    static String pyIsoformat(OffsetDateTime value) {
        LocalDateTime local = value.toLocalDateTime();
        int micros = local.getNano() / 1000;
        StringBuilder sb = new StringBuilder();
        sb.append(local.toLocalDate()).append('T')
                .append(String.format(Locale.ROOT, "%02d:%02d:%02d",
                        local.getHour(), local.getMinute(), local.getSecond()));
        if (micros != 0) {
            sb.append(String.format(Locale.ROOT, ".%06d", micros));
        }
        int offsetSeconds = value.getOffset().getTotalSeconds();
        char sign = offsetSeconds < 0 ? '-' : '+';
        int abs = Math.abs(offsetSeconds);
        sb.append(sign).append(String.format(Locale.ROOT, "%02d:%02d", abs / 3600, (abs % 3600) / 60));
        return sb.toString();
    }

    /** Python {@code repr()} of a string. */
    static String pyRepr(String text) {
        boolean useDouble = text.contains("'") && !text.contains("\"");
        char quote = useDouble ? '"' : '\'';
        StringBuilder sb = new StringBuilder().append(quote);
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\\') {
                sb.append("\\\\");
            } else if (ch == quote) {
                sb.append('\\').append(ch);
            } else if (ch == '\n') {
                sb.append("\\n");
            } else if (ch == '\r') {
                sb.append("\\r");
            } else if (ch == '\t') {
                sb.append("\\t");
            } else if (ch < 0x20 || ch == 0x7f) {
                sb.append(String.format(Locale.ROOT, "\\x%02x", (int) ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.append(quote).toString();
    }
}
