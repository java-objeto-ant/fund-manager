package org.rmj.fund.manager.upload;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

/**
 * Reads the monthly branch incentive summary sheet (e.g. "July Incentive Sum.")
 * into a list of {@link UploadRow}s.
 *
 * Columns are located by their header text, so inserting or moving columns in
 * the workbook does not break the upload. The header row is the first row
 * (within the first 15) that contains both a "Branch" and a "Name" cell.
 *
 * Required headers : Branch, Name, plus every configured incentive column
 * Optional headers : Area, Position, Employee ID (if present, the ID is used
 *                    instead of matching by name)
 */
public class IncentiveExcelReader {

    /** One employee line from the summary sheet. */
    public static class UploadRow {
        public int excelRow;             // 1-based, as shown in Excel
        public String area = "";
        public String branch = "";
        public String name = "";
        public String position = "";
        public String employeeId = "";   // only when the sheet has an Employee ID column
        /** incentive column header -> amount (rounded to 2 decimals) */
        public final Map<String, Double> amounts = new LinkedHashMap<>();

        /** set when the row was moved to the branch where the employee is active */
        public String movedFrom = "";

        public UploadRow copy() {
            UploadRow loRow = new UploadRow();
            loRow.excelRow = excelRow;
            loRow.area = area;
            loRow.branch = branch;
            loRow.name = name;
            loRow.position = position;
            loRow.employeeId = employeeId;
            loRow.amounts.putAll(amounts);
            loRow.movedFrom = movedFrom;
            return loRow;
        }

        public double total() {
            double ln = 0.00;
            for (Double v : amounts.values()) {
                ln += v;
            }
            return round2(ln);
        }
    }

    private final List<String> errors = new ArrayList<>();

    public List<String> getErrors() {
        return errors;
    }

    /**
     * @param foFile        the workbook
     * @param fsSheetName   sheet to read; null/empty = first sheet
     * @param foIncColumns  incentive column headers to read (e.g. "Branch Incentive", "FS Incentive")
     */
    public List<UploadRow> read(File foFile, String fsSheetName, List<String> foIncColumns) throws IOException {
        errors.clear();
        List<UploadRow> laRows = new ArrayList<>();

        try (Workbook loWB = WorkbookFactory.create(foFile, null, true)) {
            Sheet loSheet = (fsSheetName == null || fsSheetName.trim().isEmpty())
                    ? loWB.getSheetAt(0)
                    : loWB.getSheet(fsSheetName);

            if (loSheet == null) {
                errors.add("Sheet not found: " + fsSheetName);
                return laRows;
            }

            //locate header row
            int lnHeader = -1;
            Map<String, Integer> loCols = new LinkedHashMap<>();
            for (int lnRow = loSheet.getFirstRowNum(); lnRow <= Math.min(loSheet.getFirstRowNum() + 15, loSheet.getLastRowNum()); lnRow++) {
                Row loRow = loSheet.getRow(lnRow);
                if (loRow == null) continue;

                Map<String, Integer> loTmp = new LinkedHashMap<>();
                for (Cell loCell : loRow) {
                    String lsVal = cellText(loCell).trim().toLowerCase();
                    if (!lsVal.isEmpty() && !loTmp.containsKey(lsVal)) {
                        loTmp.put(lsVal, loCell.getColumnIndex());
                    }
                }
                if (loTmp.containsKey("branch") && loTmp.containsKey("name")) {
                    lnHeader = lnRow;
                    loCols = loTmp;
                    break;
                }
            }

            if (lnHeader < 0) {
                errors.add("Header row with 'Branch' and 'Name' columns was not found.");
                return laRows;
            }

            int lnBranch = loCols.get("branch");
            int lnName = loCols.get("name");
            int lnArea = find(loCols, "area");
            int lnPositn = find(loCols, "position");
            int lnEmpID = find(loCols, "employee id", "employee no", "employee no.", "emp id", "emp. id", "semployid");

            Map<String, Integer> loIncCols = new LinkedHashMap<>();
            for (String lsCol : foIncColumns) {
                Integer lnIdx = loCols.get(lsCol.trim().toLowerCase());
                if (lnIdx == null) {
                    errors.add("Incentive column '" + lsCol + "' was not found in the header row (row " + (lnHeader + 1) + ").");
                } else {
                    loIncCols.put(lsCol, lnIdx);
                }
            }
            if (!errors.isEmpty()) return laRows;

            //read data rows
            for (int lnRow = lnHeader + 1; lnRow <= loSheet.getLastRowNum(); lnRow++) {
                Row loRow = loSheet.getRow(lnRow);
                if (loRow == null) continue;

                String lsFirst = cellText(loRow.getCell(0)).trim();
                String lsName = cellText(loRow.getCell(lnName)).trim();
                String lsBranch = cellText(loRow.getCell(lnBranch)).trim();

                //skip totals and blank lines
                if (lsFirst.equalsIgnoreCase("total") || lsFirst.equalsIgnoreCase("grand total")) continue;
                if (lsName.isEmpty() && lsBranch.isEmpty()) continue;

                if (lsName.isEmpty() || lsBranch.isEmpty()) {
                    errors.add("Row " + (lnRow + 1) + ": branch or name is empty.");
                    continue;
                }

                UploadRow loUR = new UploadRow();
                loUR.excelRow = lnRow + 1;
                loUR.branch = lsBranch;
                loUR.name = lsName;
                if (lnArea >= 0) loUR.area = cellText(loRow.getCell(lnArea)).trim();
                if (lnPositn >= 0) loUR.position = cellText(loRow.getCell(lnPositn)).trim();
                if (lnEmpID >= 0) loUR.employeeId = cellText(loRow.getCell(lnEmpID)).trim();

                boolean lbOK = true;
                for (Map.Entry<String, Integer> loEntry : loIncCols.entrySet()) {
                    Cell loCell = loRow.getCell(loEntry.getValue());
                    try {
                        double lnAmt = cellAmount(loCell);
                        if (lnAmt < 0) {
                            errors.add("Row " + loUR.excelRow + ": negative amount in '" + loEntry.getKey() + "' (" + lnAmt + ").");
                            lbOK = false;
                        }
                        loUR.amounts.put(loEntry.getKey(), round2(lnAmt));
                    } catch (NumberFormatException e) {
                        errors.add("Row " + loUR.excelRow + ": '" + loEntry.getKey() + "' is not a number (" + cellText(loCell) + ").");
                        lbOK = false;
                    }
                }

                if (lbOK) laRows.add(loUR);
            }
        }

        return laRows;
    }

    private static int find(Map<String, Integer> foCols, String... fsNames) {
        for (String lsName : fsNames) {
            Integer lnIdx = foCols.get(lsName);
            if (lnIdx != null) return lnIdx;
        }
        return -1;
    }

    /** Text of a cell; numbers without trailing ".0". Formula cells use their cached value. */
    static String cellText(Cell foCell) {
        if (foCell == null) return "";

        CellType loType = foCell.getCellType();
        if (loType == CellType.FORMULA) loType = foCell.getCachedFormulaResultType();

        switch (loType) {
            case STRING:
                return foCell.getStringCellValue();
            case NUMERIC:
                double lnVal = foCell.getNumericCellValue();
                if (lnVal == Math.rint(lnVal) && Math.abs(lnVal) < 1e15) {
                    return String.valueOf((long) lnVal);
                }
                return BigDecimal.valueOf(lnVal).toPlainString();
            case BOOLEAN:
                return String.valueOf(foCell.getBooleanCellValue());
            default:
                return "";
        }
    }

    /**
     * Amount of a cell. Treated as zero: missing cell, blank cell, empty string "",
     * spaces only (including non-breaking spaces), and a lone "-".
     * Accepts "1,234.50" and "P 1,234.50". Throws NumberFormatException for other text.
     */
    static double cellAmount(Cell foCell) {
        if (foCell == null) return 0.00;

        CellType loType = foCell.getCellType();
        if (loType == CellType.FORMULA) loType = foCell.getCachedFormulaResultType();

        switch (loType) {
            case NUMERIC:
                return foCell.getNumericCellValue();
            case STRING:
                String lsVal = foCell.getStringCellValue()
                        .replace('\u00A0', ' ')   //non-breaking space
                        .replace(",", "")
                        .replaceFirst("^\\s*(PHP|Php|P|\u20B1)\\s*", "")
                        .trim();
                if (lsVal.isEmpty() || lsVal.matches("-+")) return 0.00;
                return Double.parseDouble(lsVal);
            case BLANK:
                return 0.00;
            case ERROR:
                throw new NumberFormatException("formula error (#N/A, #VALUE!, ...)");
            default:
                throw new NumberFormatException(cellText(foCell));
        }
    }

    static double round2(double fnValue) {
        return BigDecimal.valueOf(fnValue).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }
}
