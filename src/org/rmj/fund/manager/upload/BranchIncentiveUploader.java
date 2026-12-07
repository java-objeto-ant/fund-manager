package org.rmj.fund.manager.upload;

import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.rmj.appdriver.GRider;
import org.rmj.appdriver.MiscUtil;
import org.rmj.appdriver.SQLUtil;
import org.rmj.fund.manager.base.Incentive;
import org.rmj.fund.manager.upload.IncentiveExcelReader.UploadRow;
import org.rmj.fund.manager.upload.NameMatcher.Candidate;
import org.rmj.fund.manager.upload.NameMatcher.MatchType;

/**
 * Creates one Incentive transaction per branch from the rows of the
 * monthly summary sheet, using org.rmj.fund.manager.base.Incentive so the
 * same validation, encryption and saving logic as the entry screen is used.
 *
 * For each branch:
 *   NewTransaction -> searchBranch -> load the branch's employees -> set period/remarks
 *   -> match Excel names to employees -> searchIncentive for each incentive column
 *   -> set incentive amount (branch total of the column) -> allocate per employee
 *   -> verify the computed totals equal the Excel amounts -> SaveTransaction (commit mode only)
 *
 * A branch is saved only if every employee with an amount was matched and the
 * totals agree. Each branch is its own database transaction, so one failing
 * branch does not affect the others.
 */
public class BranchIncentiveUploader {

    public enum Status { SAVED, READY, SKIPPED, FAILED }

    /** Excel column header -> incentive code (Incentive.sInctveCD), in upload order. */
    private final Map<String, String> p_oIncentives;
    private final GRider p_oApp;

    private String p_sPeriod;            // sMonthxxx, yyyyMM
    private String p_sRemarks;           // sRemarksx
    private boolean p_bCommit = false;
    private boolean p_bSkipExisting = true;
    private String p_sExistingFrom = null;  // only entries with this sTransNox prefix count as "already uploaded"
    private String p_sTransBranch = "";     // branch code used as the transaction number prefix
    private Map<String, String> p_oBranchOverride = new HashMap<>();
    private boolean p_bPrepared = false;
    private String p_sBypassUser = "";      // user ID allowed to skip Incentive's permission checks
    private Map<String, String> p_oEmpSource = new HashMap<>(); // satellite branch -> branch holding its employee records
    private final java.util.Set<String> p_oTrim = new java.util.HashSet<>(); // branches only on the run for moved employees
    private final Map<String, List<String>> p_oMovedOut = new HashMap<>();    // Excel branch -> "MOVED TO ..." notes
    private final Map<String, List<Moved>> p_oMovedRows = new LinkedHashMap<>(); // Excel branch -> rows moved out
    private final Map<String, Double> p_oExcelTotal = new HashMap<>();       // Excel branch -> total in the Excel
    private final Map<String, String> p_oExcelCode = new HashMap<>();        // Excel branch -> branch code

    /** a row moved to the branch where the employee is active */
    public static class Moved {
        public UploadRow row;
        public String toCode = "";
        public String toName = "";
        public String employeeId = "";
    }

    private static final String DEBUG_MODE = "app.debug.mode"; //Incentive skips its permission checks when not "0"

    //caches
    private final Map<String, List<String[]>> p_oBranchByName = new HashMap<>(); // normalized name -> [code, name]
    private final Map<String, String[]> p_oIncentiveDef = new HashMap<>();       // code -> [desc, cByPercnt]

    public static class EmployeeLine {
        public UploadRow row;
        public String employeeId = "";
        public String dbName = "";
        public MatchType matchType = MatchType.NOT_FOUND;
        public String note = "";
        public String problem = "";    // why this row itself blocks the branch (e.g. not found)
        public String excluded = "";   // why this row was left out without blocking the branch (separated employee)
        public String remark = "";     // e.g. added from another branch
        public String[] moveTo = null; // {sBranchCd, sBranchNm, sEmployID} where the employee is active
    }

    public static class BranchResult {
        public String branchName;
        public String branchCode = "";
        public Status status;
        public String transNox = "";
        public String message = "";
        public double total;          // amount encoded (or to be encoded)
        public double excelTotal;     // amount of this branch in the Excel
        public final List<EmployeeLine> lines = new ArrayList<>();
    }

    public BranchIncentiveUploader(GRider foApp, Map<String, String> foIncentives) {
        p_oApp = foApp;
        p_oIncentives = new LinkedHashMap<>(foIncentives);
    }

    public void setPeriod(String fsValue) { p_sPeriod = fsValue; }
    public void setRemarks(String fsValue) { p_sRemarks = fsValue; }
    public void setCommit(boolean fbValue) { p_bCommit = fbValue; }
    public void setSkipExisting(boolean fbValue) { p_bSkipExisting = fbValue; }

    /**
     * Branch prefix of sTransNox (e.g. "M001") that marks an entry as made by this upload.
     * Existing entries from other branches are disregarded. Default: the logged-in branch.
     */
    public void setExistingFrom(String fsValue) { p_sExistingFrom = fsValue; }

    /**
     * Branch code used as the prefix of the new transaction numbers (e.g. "M0W1" gives
     * M0W126000001). Blank = the logged-in branch.
     */
    public void setTransBranch(String fsValue) { p_sTransBranch = fsValue == null ? "" : fsValue.trim().toUpperCase(); }

    /** the prefix of the transaction numbers this upload creates */
    public String getTransBranch() {
        return p_sTransBranch.isEmpty() ? p_oApp.getBranchCode() : p_sTransBranch;
    }

    /**
     * When the logged-in user ID equals this value, Incentive's permission checks
     * (employee level, department, user level) are skipped for this upload only.
     */
    public void setBypassUser(String fsValue) { p_sBypassUser = fsValue == null ? "" : fsValue.trim(); }

    /**
     * Satellite branches whose employees are recorded under another branch,
     * e.g. M0R1 -> M001. The entry is still made for the satellite branch;
     * its employees are taken from the other branch's records and only the
     * employees listed in Excel are kept on the entry.
     */
    public void setEmployeeSource(Map<String, String> foValue) {
        p_oEmpSource = new HashMap<>();
        for (Map.Entry<String, String> loEntry : foValue.entrySet()) {
            p_oEmpSource.put(loEntry.getKey().trim().toUpperCase(), loEntry.getValue().trim().toUpperCase());
        }
    }

    /** true if the logged-in user is the bypass user */
    public boolean isBypassUser() {
        return !p_sBypassUser.isEmpty() && p_sBypassUser.equalsIgnoreCase(String.valueOf(p_oApp.getUserID()).trim());
    }

    /** Excel branch name -> sBranchCd, for names that differ from Branch.sBranchNm */
    public void setBranchOverride(Map<String, String> foValue) {
        p_oBranchOverride = new HashMap<>();
        for (Map.Entry<String, String> loEntry : foValue.entrySet()) {
            p_oBranchOverride.put(NameMatcher.normalize(loEntry.getKey()), loEntry.getValue().trim());
        }
    }

    /**
     * Validates setup that applies to every branch (period, incentive codes).
     * @return list of problems; empty if OK
     */
    public List<String> prepare() throws SQLException {
        List<String> laErr = new ArrayList<>();
        p_bPrepared = false;

        for (Map.Entry<String, String> loEntry : p_oIncentives.entrySet()) {
            if (loEntry.getValue() == null || loEntry.getValue().trim().isEmpty()) {
                laErr.add("Incentive code for column '" + loEntry.getKey() + "' is empty.");
            }
        }

        if (p_sPeriod == null || !p_sPeriod.matches("\\d{6}")) {
            laErr.add("Period must be in yyyyMM format (e.g. 202607). Value: " + p_sPeriod);
        }
        if (p_sRemarks != null && p_sRemarks.length() > 128) {
            laErr.add("Remarks must not exceed 128 characters.");
        }

        //Incentive.NewTransaction() does Integer.valueOf(getEmployeeLevel());
        //an empty level fails every branch with: For input string: ""
        String lsLevel = p_oApp.getEmployeeLevel();
        if (isBypassUser()) {
            //permission checks are skipped for this user (see process())
        } else if (lsLevel == null || !lsLevel.trim().matches("-?\\d+")) {
            laErr.add("The logged-in user (" + p_oApp.getUserID() + ") has no employee level (getEmployeeLevel() = \""
                    + lsLevel + "\"). Incentive.NewTransaction() needs it. Log in with a user account that is"
                    + " linked to an employee record with an employee level.");
        } else if (Integer.parseInt(lsLevel.trim()) < 1) {
            laErr.add("The logged-in user (" + p_oApp.getUserID() + ") has employee level " + lsLevel
                    + "; Incentive requires level 1 or higher.");
        }

        //incentive definitions
        p_oIncentiveDef.clear();
        for (Map.Entry<String, String> loEntry : p_oIncentives.entrySet()) {
            if (loEntry.getValue() == null || loEntry.getValue().trim().isEmpty()) continue; //reported above

            String lsSQL = "SELECT sInctveCD, sInctveDs, cByPercnt FROM Incentive"
                    + " WHERE cRecdStat = '1' AND sInctveCD = " + SQLUtil.toSQL(loEntry.getValue());
            ResultSet loRS = p_oApp.executeQuery(lsSQL);
            if (loRS != null && loRS.next()) {
                p_oIncentiveDef.put(loRS.getString("sInctveCD"),
                        new String[]{loRS.getString("sInctveDs"), loRS.getString("cByPercnt")});
            } else {
                laErr.add("Incentive code '" + loEntry.getValue() + "' (for column '" + loEntry.getKey() + "') is not found or inactive.");
            }
            MiscUtil.close(loRS);
        }

        //transaction number prefix must be a branch code
        if (!p_sTransBranch.isEmpty()) {
            ResultSet loChk = p_oApp.executeQuery("SELECT sBranchCd FROM Branch WHERE sBranchCd = " + SQLUtil.toSQL(p_sTransBranch));
            if (!loChk.next()) laErr.add("Transaction branch '" + p_sTransBranch + "' is not in the Branch table.");
            MiscUtil.close(loChk);
        }

        //active branches
        p_oBranchByName.clear();
        ResultSet loRS = p_oApp.executeQuery("SELECT sBranchCd, sBranchNm FROM Branch WHERE cRecdStat = '1'");
        while (loRS.next()) {
            String lsKey = NameMatcher.normalize(loRS.getString("sBranchNm"));
            List<String[]> laList = p_oBranchByName.get(lsKey);
            if (laList == null) {
                laList = new ArrayList<>();
                p_oBranchByName.put(lsKey, laList);
            }
            laList.add(new String[]{loRS.getString("sBranchCd"), loRS.getString("sBranchNm")});
        }
        MiscUtil.close(loRS);

        if (p_oBranchByName.isEmpty()) {
            laErr.add("No active branch was loaded from the Branch table.");
        }

        p_bPrepared = laErr.isEmpty();
        return laErr;
    }

    /** Short description of each configured incentive, for the console. */
    public List<String> describeIncentives() {
        List<String> laList = new ArrayList<>();
        for (Map.Entry<String, String> loEntry : p_oIncentives.entrySet()) {
            String[] laDef = p_oIncentiveDef.get(loEntry.getValue());
            String lsType = laDef == null ? "?" : ("1".equals(laDef[1]) ? "by percent" : "by amount");
            laList.add(String.format("%-20s -> %s %s (%s)", loEntry.getKey(), loEntry.getValue(),
                    laDef == null ? "" : laDef[0], lsType));
        }
        return laList;
    }

    public List<BranchResult> process(List<UploadRow> foRows) throws SQLException {
        //never process without the branch list and incentive codes
        if (!p_bPrepared) {
            List<String> laErr = prepare();
            if (!laErr.isEmpty()) {
                throw new SQLException("Upload setup is not valid:\n  " + String.join("\n  ", laErr));
            }
        }

        //group by branch, keeping sheet order; "LGK Urdaneta" and "LGk Urdaneta" are the same branch
        Map<String, String> loDisplay = new LinkedHashMap<>();
        Map<String, List<UploadRow>> loByKey = new LinkedHashMap<>();
        for (UploadRow loRow : foRows) {
            String lsKey = NameMatcher.normalize(loRow.branch);
            List<UploadRow> laList = loByKey.get(lsKey);
            if (laList == null) {
                laList = new ArrayList<>();
                loByKey.put(lsKey, laList);
                loDisplay.put(lsKey, loRow.branch);
            }
            laList.add(loRow);
        }
        Map<String, List<UploadRow>> loByBranch = new LinkedHashMap<>();
        for (Map.Entry<String, List<UploadRow>> loEntry : loByKey.entrySet()) {
            loByBranch.put(loDisplay.get(loEntry.getKey()), loEntry.getValue());
        }

        p_oTrim.clear();
        p_oMovedOut.clear();
        p_oMovedRows.clear();
        p_oExcelTotal.clear();
        p_oExcelCode.clear();
        for (Map.Entry<String, List<UploadRow>> loEntry : loByBranch.entrySet()) {
            double lnSum = 0.00;
            for (UploadRow loRow : loEntry.getValue()) lnSum += loRow.total();
            p_oExcelTotal.put(loEntry.getKey(), IncentiveExcelReader.round2(lnSum));
        }

        //1. planning pass (nothing saved): find employees who are active in another branch
        boolean lbCommit = p_bCommit;
        List<BranchResult> laPlan;
        p_bCommit = false;
        try {
            laPlan = runAll(loByBranch, true);
        } finally {
            p_bCommit = lbCommit;
        }

        //2. move them to the branch where they are active
        planMoves(laPlan, loByBranch);

        //3. the real run (dry run or commit)
        return runAll(loByBranch, false);
    }

    /**
     * Takes each employee who is active in exactly one other branch out of the Excel
     * branch and adds the row (same amounts) to the group of the branch where the
     * employee is active, creating that group if the branch is not in the Excel.
     */
    private void planMoves(List<BranchResult> foPlan, Map<String, List<UploadRow>> foGroups) {
        Map<String, String> loCodeToGroup = new HashMap<>();
        for (BranchResult loRes : foPlan) {
            if (!loRes.branchCode.isEmpty()) p_oExcelCode.put(loRes.branchName, loRes.branchCode);
        }
        for (BranchResult loRes : foPlan) {
            if (!loRes.branchCode.isEmpty() && !loCodeToGroup.containsKey(loRes.branchCode.toUpperCase())) {
                loCodeToGroup.put(loRes.branchCode.toUpperCase(), loRes.branchName);
            }
        }

        for (BranchResult loRes : foPlan) {
            for (EmployeeLine loLine : loRes.lines) {
                if (loLine.moveTo == null) continue;

                String lsCode = loLine.moveTo[0];
                String lsName = loLine.moveTo[1];
                String lsEmpID = loLine.moveTo[2];

                String lsKey = loCodeToGroup.get(lsCode.toUpperCase());
                if (lsKey == null) {
                    //branch not in the Excel: its entry will hold only the moved employees
                    lsKey = lsName.isEmpty() ? lsCode : lsName;
                    while (foGroups.containsKey(lsKey)) lsKey = lsKey + " ";
                    foGroups.put(lsKey, new ArrayList<UploadRow>());
                    loCodeToGroup.put(lsCode.toUpperCase(), lsKey);
                    p_oBranchOverride.put(NameMatcher.normalize(lsKey), lsCode);
                    p_oTrim.add(lsCode.toUpperCase());
                }

                UploadRow loCopy = loLine.row.copy();
                loCopy.employeeId = lsEmpID;
                loCopy.movedFrom = loRes.branchName;
                foGroups.get(lsKey).add(loCopy);
                foGroups.get(loRes.branchName).remove(loLine.row);

                Moved loMoved = new Moved();
                loMoved.row = loLine.row;
                loMoved.toCode = lsCode;
                loMoved.toName = lsName;
                loMoved.employeeId = lsEmpID;
                List<Moved> laMovedRows = p_oMovedRows.get(loRes.branchName);
                if (laMovedRows == null) {
                    laMovedRows = new ArrayList<>();
                    p_oMovedRows.put(loRes.branchName, laMovedRows);
                }
                laMovedRows.add(loMoved);

                List<String> laOut = p_oMovedOut.get(loRes.branchName);
                if (laOut == null) {
                    laOut = new ArrayList<>();
                    p_oMovedOut.put(loRes.branchName, laOut);
                }
                laOut.add("MOVED TO " + lsCode + (lsName.isEmpty() ? "" : " " + lsName)
                        + " (" + lsEmpID + ", active there; Excel row " + loLine.row.excelRow + ") - " + loLine.row.name);
            }
        }

        //an Excel branch whose rows were all moved has nothing left to encode
        java.util.Iterator<Map.Entry<String, List<UploadRow>>> loIt = foGroups.entrySet().iterator();
        while (loIt.hasNext()) {
            if (loIt.next().getValue().isEmpty()) loIt.remove();
        }
    }

    private List<BranchResult> runAll(Map<String, List<UploadRow>> loByBranch, boolean fbQuiet) throws SQLException {
        Incentive loTrans = new Incentive(p_oApp, getTransBranch(), false);  //prefix of the transaction numbers
        loTrans.setWithUI(false);

        //the constructor sets app.debug.mode to "0"; switch the permission checks off
        //for the bypass user only, and switch them back on when done
        boolean lbBypass = isBypassUser();
        if (lbBypass) {
            System.setProperty(DEBUG_MODE, "1");
            if (!fbQuiet) System.out.println("Permission checks bypassed for user " + p_oApp.getUserID());
        }
        if (fbQuiet) System.out.println("Checking all branches first (nothing is saved in this pass)...");

        List<BranchResult> laResult = new ArrayList<>();
        try {
            int lnCtr = 0;
            for (Map.Entry<String, List<UploadRow>> loEntry : loByBranch.entrySet()) {
                lnCtr++;
                BranchResult loResult;
                try {
                    loResult = processBranch(loTrans, loEntry.getKey().trim(), loEntry.getValue());
                } catch (Exception e) {
                    loResult = new BranchResult();
                    loResult.branchName = loEntry.getKey().trim();
                    loResult.status = Status.FAILED;
                    loResult.message = "Error: " + describe(e);
                    for (UploadRow loRow : loEntry.getValue()) {
                        EmployeeLine loLine = new EmployeeLine();
                        loLine.row = loRow;
                        loResult.lines.add(loLine);
                    }
                    if (!fbQuiet) e.printStackTrace();
                }

                Double lnExcel = p_oExcelTotal.get(loEntry.getKey());
                loResult.excelTotal = lnExcel == null ? 0.00 : lnExcel;

                if (!fbQuiet) {
                    addMoveNotes(loResult, loEntry.getKey());
                    System.out.println(String.format("[%d/%d] %-8s %-40s %s %s",
                            lnCtr, loByBranch.size(), loResult.status, loResult.branchName,
                            loResult.transNox, loResult.message));
                }
                laResult.add(loResult);
            }

            //Excel branches whose rows were all moved elsewhere
            if (!fbQuiet) {
                for (Map.Entry<String, List<String>> loEntry : p_oMovedOut.entrySet()) {
                    if (loByBranch.containsKey(loEntry.getKey())) continue;
                    System.out.println(String.format("[-]     %-8s %-40s All employees with amounts were moved:%n    %s",
                            "MOVED", loEntry.getKey(), String.join("\n    ", loEntry.getValue())));
                }
            }
        } finally {
            if (lbBypass) System.setProperty(DEBUG_MODE, "0");
        }
        return laResult;
    }

    /** "MOVED TO ..." on the Excel branch, "ADDED FROM ..." on the branch that received the employee */
    private void addMoveNotes(BranchResult foResult, String fsGroup) {
        List<String> laIn = new ArrayList<>();
        for (EmployeeLine loLine : foResult.lines) {
            if (loLine.row.movedFrom.isEmpty()) continue;
            loLine.remark = "ADDED FROM " + loLine.row.movedFrom + " (Excel row " + loLine.row.excelRow
                    + "), active in this branch - " + loLine.row.name;
            laIn.add(loLine.remark);
        }
        if (!laIn.isEmpty()) {
            foResult.message += "\n    " + laIn.size() + " employee(s) added from other branch:\n    " + String.join("\n    ", laIn);
        }

        List<String> laOut = p_oMovedOut.get(fsGroup);
        if (laOut != null && !laOut.isEmpty()) {
            foResult.message += "\n    " + laOut.size() + " employee(s) moved to the branch where they are active:\n    "
                    + String.join("\n    ", laOut);
        }
    }

    private BranchResult processBranch(Incentive foTrans, String fsBranch, List<UploadRow> foRows) throws Exception {
        BranchResult loResult = new BranchResult();
        loResult.branchName = fsBranch;
        for (UploadRow loRow : foRows) {
            EmployeeLine loLine = new EmployeeLine();
            loLine.row = loRow;
            loResult.lines.add(loLine);
            loResult.total += loRow.total();
        }
        loResult.total = IncentiveExcelReader.round2(loResult.total);

        //column totals for this branch
        Map<String, Double> loColTotal = new LinkedHashMap<>();
        for (String lsCol : p_oIncentives.keySet()) {
            double lnSum = 0.00;
            for (UploadRow loRow : foRows) {
                lnSum += loRow.amounts.get(lsCol);
            }
            loColTotal.put(lsCol, IncentiveExcelReader.round2(lnSum));
        }

        if (loResult.total <= 0.00) {
            return finish(loResult, Status.SKIPPED, "No incentive amount for this branch.");
        }

        //branch code
        String lsBranchCd = resolveBranch(fsBranch, loResult);
        if (lsBranchCd == null) return loResult;
        loResult.branchCode = lsBranchCd;

        //already uploaded?
        if (p_bSkipExisting) {
            String lsFrom = (p_sExistingFrom == null || p_sExistingFrom.trim().isEmpty())
                    ? getTransBranch() : p_sExistingFrom.trim();

            //one or more prefixes, e.g. "M0W1" or "M0W1,M001"
            StringBuilder loIn = new StringBuilder();
            for (String lsPfx : lsFrom.split(",")) {
                if (lsPfx.trim().isEmpty()) continue;
                if (loIn.length() > 0) loIn.append(", ");
                loIn.append(SQLUtil.toSQL(lsPfx.trim().toUpperCase()));
            }

            //entries made from other branches are disregarded
            String lsSQL = "SELECT sTransNox FROM Incentive_Master"
                    + " WHERE sBranchCd = " + SQLUtil.toSQL(lsBranchCd)
                    + " AND sMonthxxx = " + SQLUtil.toSQL(p_sPeriod)
                    + " AND cTranStat <> '3'"
                    + " AND LEFT(sTransNox, 4) IN (" + loIn + ")";
            ResultSet loRS = p_oApp.executeQuery(lsSQL);
            if (loRS.next()) {
                String lsExisting = loRS.getString("sTransNox");
                MiscUtil.close(loRS);
                loResult.transNox = lsExisting;
                return finish(loResult, Status.SKIPPED,
                        "Already uploaded as " + lsExisting + " for " + p_sPeriod + ".");
            }
            MiscUtil.close(loRS);
        }

        //new transaction for the branch
        if (!foTrans.NewTransaction()) {
            return finish(loResult, Status.FAILED, "NewTransaction: " + foTrans.getMessage());
        }
        foTrans.getMaster("sTransNox"); //position master rowset on its row

        if (!foTrans.searchBranch(lsBranchCd, true)) {
            return finish(loResult, Status.FAILED, "searchBranch failed for " + lsBranchCd + ". " + foTrans.getMessage());
        }

        //satellite branch: load the employees recorded under the main branch, keep the entry under the satellite
        String lsEmpSource = p_oEmpSource.get(lsBranchCd.toUpperCase());
        if (lsEmpSource != null) {
            foTrans.setMaster("sBranchCd", lsEmpSource);
            reloadEmployees(foTrans);
            foTrans.setMaster("sBranchCd", lsBranchCd);
            if (!lsBranchCd.equals(foTrans.getMaster("sBranchCd"))) {
                return finish(loResult, Status.FAILED, "Unable to set the branch back to " + lsBranchCd + ".");
            }
        } else {
            reloadEmployees(foTrans);
        }
        String lsEmpBranch = lsEmpSource == null ? lsBranchCd : lsBranchCd + " (employees from " + lsEmpSource + ")";

        foTrans.setMaster("sMonthxxx", p_sPeriod);
        foTrans.setMaster("sRemarksx", p_sRemarks == null ? "" : p_sRemarks);

        //employees of the branch, with last/first/middle name from Client_Master
        List<Candidate> laCand = new ArrayList<>();
        Map<String, Candidate> loByID = new HashMap<>();
        Map<String, String[]> loNames = loadNames(foTrans);
        for (int lnCtr = 1; lnCtr <= foTrans.getItemCount(); lnCtr++) {
            String lsEmpID = (String) foTrans.getDetail(lnCtr, "sEmployID");
            String[] laNm = loNames.get(lsEmpID);
            if (laNm == null) laNm = new String[]{"", "", ""};

            Candidate loCand = new Candidate(lsEmpID, (String) foTrans.getDetail(lnCtr, "xEmployNm"),
                    laNm[0], laNm[1], laNm[2]);
            laCand.add(loCand);
            loByID.put(loCand.employeeId, loCand);
        }
        if (laCand.isEmpty()) {
            return finish(loResult, Status.FAILED, "No active employees found for branch " + lsEmpBranch + ".");
        }

        //match employees
        List<String> laProblems = new ArrayList<>();
        Map<String, Map<String, Double>> loEmpAmt = new LinkedHashMap<>(); // employee id -> column -> amount
        Map<String, Integer> loFirstRow = new HashMap<>();
        for (EmployeeLine loLine : loResult.lines) {
            boolean lbHasAmt = loLine.row.total() > 0.00;

            if (!loLine.row.employeeId.isEmpty()) {
                Candidate loCand = loByID.get(loLine.row.employeeId);
                if (loCand != null) {
                    loLine.employeeId = loCand.employeeId;
                    loLine.dbName = loCand.name;
                    loLine.matchType = MatchType.EXACT;
                    loLine.note = "by employee ID";
                } else {
                    loLine.note = "employee ID not in branch employee list";
                }
            } else {
                NameMatcher.Result loRes = NameMatcher.match(loLine.row.name, laCand);
                loLine.matchType = loRes.type;
                loLine.note = loRes.note;
                if (loRes.candidate != null) {
                    loLine.employeeId = loRes.candidate.employeeId;
                    loLine.dbName = loRes.candidate.name;
                }
            }

            if (loLine.employeeId.isEmpty()) {
                if (lbHasAmt) {
                    if (loLine.matchType == MatchType.AMBIGUOUS) {
                        loLine.problem = "CANNOT TELL WHICH EMPLOYEE (" + loLine.note + ") - " + loLine.row.name;
                    } else if (!loLine.row.employeeId.isEmpty()) {
                        loLine.problem = "NOT FOUND (employee ID " + loLine.row.employeeId + " is not an active employee of "
                                + lsEmpBranch + ") - " + loLine.row.name;
                    } else {
                        String[] laMoveTo = new String[3];
                        String lsWhy = classifyUnmatched(loLine.row.name, lsEmpSource == null ? lsBranchCd : lsEmpSource,
                                lsBranchCd, loLine.row.movedFrom.isEmpty() ? laMoveTo : null);
                        if (lsWhy.startsWith(SEPARATED + " ")) {
                            loLine.excluded = lsWhy;   //left out; the branch is saved without this employee
                            continue;
                        }
                        if (laMoveTo[0] != null) loLine.moveTo = laMoveTo;   //moved before the real run
                        loLine.problem = lsWhy;
                    }
                    laProblems.add(loLine.problem);
                } else if (loLine.note.isEmpty()) {
                    loLine.note = "not found (no amount, ignored)";
                }
                continue;
            }

            //the same person can be listed twice (branch section and FS/CI section): combine the rows
            Map<String, Double> loAmt = loEmpAmt.get(loLine.employeeId);
            if (loAmt == null) {
                loAmt = new LinkedHashMap<>();
                for (String lsCol : p_oIncentives.keySet()) loAmt.put(lsCol, 0.00);
                loEmpAmt.put(loLine.employeeId, loAmt);
                loFirstRow.put(loLine.employeeId, loLine.row.excelRow);
            } else {
                loLine.note = (loLine.note.isEmpty() ? "" : loLine.note + "; ")
                        + "combined with row " + loFirstRow.get(loLine.employeeId);
            }
            for (String lsCol : p_oIncentives.keySet()) {
                loAmt.put(lsCol, IncentiveExcelReader.round2(loAmt.get(lsCol) + loLine.row.amounts.get(lsCol)));
            }
        }

        if (!laProblems.isEmpty()) {
            return finish(loResult, Status.FAILED, laProblems.size() + " unmatched employee(s):\n    " + String.join("\n    ", laProblems));
        }

        //incentive totals from the employees that will be encoded (separated employees left out)
        List<String> laExcluded = new ArrayList<>();
        for (EmployeeLine loLine : loResult.lines) {
            if (!loLine.excluded.isEmpty()) laExcluded.add(loLine.excluded);
        }
        double lnIncluded = 0.00;
        for (String lsCol : p_oIncentives.keySet()) {
            double lnSum = 0.00;
            for (Map<String, Double> loAmt : loEmpAmt.values()) {
                lnSum += loAmt.get(lsCol);
            }
            loColTotal.put(lsCol, IncentiveExcelReader.round2(lnSum));
            lnIncluded += lnSum;
        }
        loResult.total = IncentiveExcelReader.round2(lnIncluded);
        String lsExcluded = laExcluded.isEmpty() ? ""
                : "\n    " + laExcluded.size() + " separated employee(s) not encoded:\n    " + String.join("\n    ", laExcluded);

        if (loResult.total <= 0.00) {
            return finish(loResult, Status.SKIPPED, "Nothing to encode; all employees with amounts are separated." + lsExcluded);
        }

        //satellite branch, or a branch on the run only for moved employees:
        //drop the other employees, keep only those in the Excel
        if (lsEmpSource != null || p_oTrim.contains(lsBranchCd.toUpperCase())) {
            for (int lnCtr = foTrans.getItemCount(); lnCtr >= 1; lnCtr--) {
                if (!loEmpAmt.containsKey((String) foTrans.getDetail(lnCtr, "sEmployID"))) {
                    if (!foTrans.removeDetail(lnCtr)) {
                        return finish(loResult, Status.FAILED, "Unable to remove " + foTrans.getDetail(lnCtr, "xEmployNm")
                                + " from the entry. " + foTrans.getMessage());
                    }
                }
            }
            if (foTrans.getItemCount() != loEmpAmt.size()) {
                return finish(loResult, Status.FAILED, "Expected " + loEmpAmt.size() + " employees on the entry but found "
                        + foTrans.getItemCount() + ".");
            }
        }

        //incentives
        for (Map.Entry<String, String> loEntry : p_oIncentives.entrySet()) {
            String lsCol = loEntry.getKey();
            String lsCode = loEntry.getValue();
            double lnTotal = loColTotal.get(lsCol);

            if (lnTotal <= 0.00) continue; //Incentive rejects zero amounts; leave it out
            if (lnTotal >= 10000000.00) {
                return finish(loResult, Status.FAILED, lsCol + " total is too large: " + lnTotal);
            }

            if (!foTrans.searchIncentive(lsCode, true)) {
                return finish(loResult, Status.FAILED, "searchIncentive failed for " + lsCode + ". " + foTrans.getMessage());
            }

            int lnRow = incentiveRow(foTrans, lsCode);
            if (lnRow < 0) {
                return finish(loResult, Status.FAILED, "Incentive " + lsCode + " was not added.");
            }

            foTrans.setIncentiveInfo(lnRow, "nInctvAmt", Double.valueOf(lnTotal));
            foTrans.setIncentiveInfo(lnRow, "sRemarksx", lsCol);

            boolean lbByPercent = "1".equals(foTrans.getIncentiveInfo(lnRow, "xByPercnt"));

            for (Map.Entry<String, Map<String, Double>> loEmp : loEmpAmt.entrySet()) {
                double lnAmt = loEmp.getValue().get(lsCol);
                if (lnAmt <= 0.00) continue;

                if (lbByPercent) {
                    foTrans.setIncentiveEmployeeAllocationInfo("nAllcPerc", lsCode, loEmp.getKey(),
                            Double.valueOf(lnAmt / lnTotal * 100.0));
                } else {
                    foTrans.setIncentiveEmployeeAllocationInfo("nAllcAmtx", lsCode, loEmp.getKey(),
                            Double.valueOf(lnAmt));
                }
            }

            //allocated amount must equal the incentive amount
            double lnAlloc = toDouble(foTrans.getIncentiveInfo(lnRow, 102)); //xAllocAmt
            if (Math.abs(lnAlloc - lnTotal) > 0.01) {
                return finish(loResult, Status.FAILED, String.format(
                        "%s: allocated %.2f but incentive amount is %.2f.", lsCol, lnAlloc, lnTotal));
            }
        }

        //every employee's computed total must equal the Excel total
        for (int lnCtr = 1; lnCtr <= foTrans.getItemCount(); lnCtr++) {
            String lsEmpID = (String) foTrans.getDetail(lnCtr, "sEmployID");
            double lnActual = toDouble(foTrans.getDetail(lnCtr, "nTotalAmt"));
            double lnExpected = 0.00;
            Map<String, Double> loAmt = loEmpAmt.get(lsEmpID);
            if (loAmt != null) {
                for (Double lnVal : loAmt.values()) lnExpected += lnVal;
            }

            if (Math.abs(lnActual - lnExpected) > 0.01) {
                return finish(loResult, Status.FAILED, String.format(
                        "Total for %s is %.2f in the system but %.2f in Excel.",
                        foTrans.getDetail(lnCtr, "xEmployNm"), lnActual, lnExpected));
            }
        }

        if (!p_bCommit) {
            return finish(loResult, Status.READY, "Validated (dry run, not saved)." + lsExcluded);
        }

        if (!foTrans.SaveTransaction()) {
            return finish(loResult, Status.FAILED, "SaveTransaction: " + foTrans.getMessage());
        }

        loResult.transNox = savedTransNox(foTrans, lsBranchCd);
        if (loResult.transNox.isEmpty()) {
            return finish(loResult, Status.FAILED, "SaveTransaction returned OK but no saved entry was found in Incentive_Master"
                    + " for " + lsBranchCd + " / " + p_sPeriod + ". Check the database." + lsExcluded);
        }
        return finish(loResult, Status.SAVED, "Saved as " + loResult.transNox + "." + lsExcluded);
    }

    private static final String SEPARATED = "SEPARATED";

    //employee records by last-name prefix, shared by all branches of the run
    private final Map<String, List<String[]>> p_oEmpLookup = new HashMap<>();

    /**
     * Why an Excel name has no active employee in the branch. Looks through all
     * employee records (any branch, any status) with the same last name + first name.
     * The Excel name is always the last part of the message:
     *
     *   NOT ACTIVE (M00112345678 at M001 Main Office, separated 2026-05-31) - Gabad, Kevin Tamayo
     *   ACTIVE IN OTHER BRANCH (M00112345678 at B045 LGK Tayug - Suzuki) - Gabad, Kevin Tamayo
     *   NOT FOUND (no employee record with last name 'gabad' + first name 'kevin') - Gabad, Kevin Tamayo
     */
    private String classifyUnmatched(String fsName, String fsBranchCd, String fsExcelBranchCd, String[] faMoveTo) throws SQLException {
        //rows: sEmployID, sBranchCd, sBranchNm, cRecdStat, dFiredxxx, sCompnyNm, sLastName, sFrstName, sMiddName
        List<String[]> laRecs = new ArrayList<>();
        for (String lsPfx : NameMatcher.lastNamePrefixes(fsName)) {
            List<String[]> laCached = p_oEmpLookup.get(lsPfx);
            if (laCached == null) {
                laCached = new ArrayList<>();
                String lsSQL = "SELECT a.sEmployID"
                        + ", IFNULL(a.sBranchCd, '') sBranchCd"
                        + ", IFNULL(c.sBranchNm, '') sBranchNm"
                        + ", IFNULL(a.cRecdStat, '') cRecdStat"
                        + ", a.dFiredxxx"
                        + ", IFNULL(b.sCompnyNm, '') sCompnyNm"
                        + ", IFNULL(b.sLastName, '') sLastName"
                        + ", IFNULL(b.sFrstName, '') sFrstName"
                        + ", IFNULL(b.sMiddName, '') sMiddName"
                        + " FROM Employee_Master001 a"
                        + " LEFT JOIN Branch c ON a.sBranchCd = c.sBranchCd"
                        + ", Client_Master b"
                        + " WHERE a.sEmployID = b.sClientID"
                        //last name without spaces, hyphens, periods and apostrophes, in upper case, so
                        //"De Vera", "Devera", "DE VERA", "Jumao-as" and "Sta. Maria" are all found;
                        //the full last name + first name is checked afterwards by NameMatcher
                        + " AND UPPER(REPLACE(REPLACE(REPLACE(REPLACE(b.sLastName, ' ', ''), '-', ''), '.', ''), '''', ''))"
                        + " LIKE " + SQLUtil.toSQL(lsPfx.toUpperCase() + "%");
                ResultSet loRS = p_oApp.executeQuery(lsSQL);
                while (loRS.next()) {
                    String lsFired = loRS.getString("dFiredxxx");
                    if (lsFired != null && lsFired.matches("\\d{4}-\\d{2}-\\d{2}.*")) lsFired = lsFired.substring(0, 10);
                    laCached.add(new String[]{loRS.getString("sEmployID"), loRS.getString("sBranchCd"),
                        loRS.getString("sBranchNm"), loRS.getString("cRecdStat"), lsFired == null ? "" : lsFired,
                        loRS.getString("sCompnyNm"), loRS.getString("sLastName"), loRS.getString("sFrstName"),
                        loRS.getString("sMiddName")});
                }
                MiscUtil.close(loRS);
                p_oEmpLookup.put(lsPfx, laCached);
            }
            for (String[] laRec : laCached) {
                if (!laRecs.contains(laRec)) laRecs.add(laRec);
            }
        }

        //records with the same last name + first word
        List<Candidate> laCand = new ArrayList<>();
        Map<String, String[]> loByID = new HashMap<>();
        for (String[] laRec : laRecs) {
            laCand.add(new Candidate(laRec[0], laRec[5], laRec[6], laRec[7], laRec[8]));
            loByID.put(laRec[0], laRec);
        }
        List<Candidate> laHits = NameMatcher.findAll(fsName, laCand);

        if (laHits.isEmpty()) {
            return "NOT FOUND (no employee record with " + NameMatcher.describeName(fsName) + ") - " + fsName;
        }

        List<String> laActive = new ArrayList<>();
        List<String> laInactive = new ArrayList<>();
        List<String> laWhere = new ArrayList<>();
        for (Candidate loCand : laHits) {
            String[] laRec = loByID.get(loCand.employeeId);
            String lsWhere = laRec[0] + " at " + laRec[1] + (laRec[2].isEmpty() ? "" : " " + laRec[2]);
            laWhere.add(lsWhere);
            boolean lbSeparated = !laRec[4].isEmpty();
            boolean lbActive = "1".equals(laRec[3]) && !lbSeparated;

            if (lbActive) {
                laActive.add(lsWhere + (laRec[1].equalsIgnoreCase(fsBranchCd) ? ", same branch but not loaded by Incentive" : ""));
            } else {
                laInactive.add(lsWhere + (lbSeparated ? ", separated " + laRec[4] : ", record status " + laRec[3]));
            }
        }

        if (!laActive.isEmpty()) {
            //active in exactly one other branch: the row can be moved there
            if (laActive.size() == 1 && faMoveTo != null) {
                for (Candidate loCand : laHits) {
                    String[] laRec = loByID.get(loCand.employeeId);
                    boolean lbActive = "1".equals(laRec[3]) && laRec[4].isEmpty();
                    if (lbActive && !laRec[1].isEmpty()
                            && !laRec[1].equalsIgnoreCase(fsBranchCd) && !laRec[1].equalsIgnoreCase(fsExcelBranchCd)) {
                        faMoveTo[0] = laRec[1];
                        faMoveTo[1] = laRec[2];
                        faMoveTo[2] = laRec[0];
                    }
                }
            }
            return "ACTIVE IN OTHER BRANCH (" + String.join(" / ", laActive) + ") - " + fsName;
        }

        //every matching record is separated: leave the employee out, the branch can still be saved
        String lsLatest = "";
        boolean lbAllSeparated = true;
        for (Candidate loCand : laHits) {
            String lsDate = loByID.get(loCand.employeeId)[4];
            if (lsDate.isEmpty()) {
                lbAllSeparated = false;
            } else if (lsDate.compareTo(lsLatest) > 0) {
                lsLatest = lsDate;
            }
        }
        if (lbAllSeparated) {
            return SEPARATED + " " + lsLatest + ", NOT ENCODED (" + String.join(" / ", laWhere) + ") - " + fsName;
        }
        return "NOT ACTIVE (" + String.join(" / ", laInactive) + ") - " + fsName;
    }

    /** employee id -> {sLastName, sFrstName, sMiddName} for the employees loaded in the transaction */
    private Map<String, String[]> loadNames(Incentive foTrans) throws SQLException {
        Map<String, String[]> loNames = new HashMap<>();
        if (foTrans.getItemCount() == 0) return loNames;

        StringBuilder loIDs = new StringBuilder();
        for (int lnCtr = 1; lnCtr <= foTrans.getItemCount(); lnCtr++) {
            if (lnCtr > 1) loIDs.append(", ");
            loIDs.append(SQLUtil.toSQL((String) foTrans.getDetail(lnCtr, "sEmployID")));
        }

        String lsSQL = "SELECT sClientID"
                + ", IFNULL(sLastName, '') sLastName"
                + ", IFNULL(sFrstName, '') sFrstName"
                + ", IFNULL(sMiddName, '') sMiddName"
                + " FROM Client_Master"
                + " WHERE sClientID IN (" + loIDs + ")";
        ResultSet loRS = p_oApp.executeQuery(lsSQL);
        while (loRS.next()) {
            loNames.put(loRS.getString("sClientID"), new String[]{
                loRS.getString("sLastName"), loRS.getString("sFrstName"), loRS.getString("sMiddName")});
        }
        MiscUtil.close(loRS);
        return loNames;
    }

    /** One Excel row with an amount that was not (or, in a dry run, would not be) encoded. */
    public static class NotImported {
        public BranchResult branch;
        public EmployeeLine line;
        public String reason;
        public boolean alreadyEncoded;  // branch was uploaded before (SKIPPED as existing)
        public boolean separated;       // separated employee left out on purpose
    }

    /**
     * Every Excel row with an amount whose branch was not saved (commit) or
     * would not be saved (dry run), with the reason.
     */
    public static List<NotImported> getNotImported(List<BranchResult> foResults) {
        List<NotImported> laList = new ArrayList<>();

        for (BranchResult loRes : foResults) {
            //separated employees, whatever happened to their branch
            for (EmployeeLine loLine : loRes.lines) {
                if (loLine.excluded.isEmpty() || loLine.row.total() <= 0.00) continue;
                NotImported loNI = new NotImported();
                loNI.branch = loRes;
                loNI.line = loLine;
                loNI.separated = true;
                loNI.reason = loLine.excluded;
                laList.add(loNI);
            }

            if (loRes.status == Status.SAVED || loRes.status == Status.READY) continue;

            //names that block the branch, to explain the other rows
            List<String> laCause = new ArrayList<>();
            for (EmployeeLine loLine : loRes.lines) {
                if (!loLine.problem.isEmpty()) laCause.add(loLine.row.name + " (row " + loLine.row.excelRow + ")");
            }

            for (EmployeeLine loLine : loRes.lines) {
                if (loLine.row.total() <= 0.00 || !loLine.excluded.isEmpty()) continue;

                NotImported loNI = new NotImported();
                loNI.branch = loRes;
                loNI.line = loLine;
                loNI.alreadyEncoded = loRes.status == Status.SKIPPED && !loRes.transNox.isEmpty()
                        && loLine.row.movedFrom.isEmpty();

                if (!loLine.problem.isEmpty()) {
                    loNI.reason = loLine.problem;
                } else if (!laCause.isEmpty()) {
                    loNI.reason = "Branch not encoded because of: " + String.join(", ", laCause);
                } else {
                    loNI.reason = loRes.message;
                }

                //moved to the branch where the employee is active, but that branch was not encoded
                if (!loLine.row.movedFrom.isEmpty()) {
                    if (loRes.status == Status.SKIPPED && !loRes.transNox.isEmpty()) {
                        loNI.reason = "MOVED FROM " + loLine.row.movedFrom + " to " + loRes.branchName + ", but "
                                + loRes.branchName + " was already uploaded as " + loRes.transNox
                                + "; add this employee manually - " + loLine.row.name;
                    } else {
                        loNI.reason = "MOVED FROM " + loLine.row.movedFrom + " to " + loRes.branchName + ": "
                                + loNI.reason.split("\n")[0] + " - " + loLine.row.name;
                    }
                }
                laList.add(loNI);
            }
        }
        return laList;
    }

    /** Lists every row with an amount that was not encoded. */
    public static int printNotImported(List<BranchResult> foResults, boolean fbCommit) {
        List<NotImported> laList = getNotImported(foResults);

        int lnMissing = 0;
        double lnMissAmt = 0.00, lnDoneAmt = 0.00;
        int lnDone = 0;
        StringBuilder loDone = new StringBuilder();

        System.out.println();
        System.out.println(fbCommit ? "NOT IMPORTED - must still be encoded:" : "WOULD NOT BE IMPORTED - fix before --commit:");
        String lsLast = "";
        List<NotImported> laSeparated = new ArrayList<>();
        for (NotImported loNI : laList) {
            if (loNI.separated) {
                laSeparated.add(loNI);
                continue;
            }
            if (loNI.alreadyEncoded) {
                lnDone++;
                lnDoneAmt += loNI.line.row.total();
                if (!loNI.branch.branchName.equals(lsLast)) {
                    loDone.append(String.format("  %-40s %s%n", loNI.branch.branchName, loNI.branch.transNox));
                    lsLast = loNI.branch.branchName;
                }
                continue;
            }
            lnMissing++;
            lnMissAmt += loNI.line.row.total();
            System.out.println(String.format("  row %-5d %-32s %-36s %,12.2f  %s",
                    loNI.line.row.excelRow, loNI.branch.branchName, loNI.line.row.name,
                    loNI.line.row.total(), loNI.reason));
        }
        if (lnMissing == 0) System.out.println("  (none)");
        System.out.println(String.format("  %d employee row(s), %,.2f", lnMissing, lnMissAmt));

        if (!laSeparated.isEmpty()) {
            double lnSepAmt = 0.00;
            System.out.println();
            System.out.println(fbCommit ? "SEPARATED - not encoded, their branches were saved without them:"
                    : "SEPARATED - will not be encoded, their branches will be saved without them:");
            for (NotImported loNI : laSeparated) {
                lnSepAmt += loNI.line.row.total();
                System.out.println(String.format("  row %-5d %-32s %,12.2f  %s",
                        loNI.line.row.excelRow, loNI.branch.branchName, loNI.line.row.total(), loNI.reason));
            }
            System.out.println(String.format("  %d employee row(s), %,.2f", laSeparated.size(), lnSepAmt));
        }

        if (lnDone > 0) {
            System.out.println();
            System.out.println(String.format("Already encoded by an earlier upload (%d rows, %,.2f):", lnDone, lnDoneAmt));
            System.out.print(loDone);
        }
        return lnMissing;
    }

    /** Lists the employees moved to the branch where they are active, and what happened to them. */
    public static void printMoved(List<BranchResult> foResults, boolean fbCommit) {
        List<String> laLines = new ArrayList<>();
        double lnTotal = 0.00;
        for (BranchResult loRes : foResults) {
            for (EmployeeLine loLine : loRes.lines) {
                if (loLine.row.movedFrom.isEmpty()) continue;
                lnTotal += loLine.row.total();
                String lsOutcome = loRes.status == Status.SAVED ? "SAVED " + loRes.transNox
                        : loRes.status == Status.READY ? "READY" : loRes.status + " (see not-imported list)";
                laLines.add(String.format("  row %-5d %-30s -> %-6s %-30s %,12.2f  %s - %s",
                        loLine.row.excelRow, loLine.row.movedFrom, loRes.branchCode, loRes.branchName,
                        loLine.row.total(), lsOutcome, loLine.row.name));
            }
        }
        if (laLines.isEmpty()) return;

        System.out.println();
        System.out.println(fbCommit ? "MOVED to the branch where the employee is active:"
                : "WILL BE MOVED to the branch where the employee is active:");
        for (String lsLine : laLines) System.out.println(lsLine);
        System.out.println(String.format("  %d employee row(s), %,.2f", laLines.size(), lnTotal));
    }

    /** Lists the saved transactions (commit) or the branches ready to save (dry run). */
    public static void printSaved(List<BranchResult> foResults, boolean fbCommit) {
        System.out.println();
        System.out.println(fbCommit ? "SAVED TRANSACTIONS:" : "READY TO SAVE (dry run):");

        int lnCount = 0;
        double lnTotal = 0.00;
        for (BranchResult loRes : foResults) {
            if (loRes.status != Status.SAVED && loRes.status != Status.READY) continue;
            lnCount++;
            lnTotal += loRes.total;
            System.out.println(String.format("  %-12s %-6s %-40s %,14.2f",
                    loRes.status == Status.SAVED ? loRes.transNox : "-", loRes.branchCode, loRes.branchName, loRes.total));
        }
        if (lnCount == 0) System.out.println("  (none)");
        System.out.println(String.format("  %d transaction(s), %,.2f", lnCount, lnTotal));
    }

    /** CSV of the rows that were not imported. */
    public void writeNotImported(List<BranchResult> foResults, File foFile) throws IOException {
        try (PrintWriter loOut = new PrintWriter(new OutputStreamWriter(new FileOutputStream(foFile), StandardCharsets.UTF_8))) {
            loOut.print('\uFEFF');

            List<String> laHead = new ArrayList<>();
            laHead.add("Excel Row");
            laHead.add("Area");
            laHead.add("Branch");
            laHead.add("Branch Code");
            laHead.add("Name (Excel)");
            laHead.add("Position");
            laHead.addAll(p_oIncentives.keySet());
            laHead.add("Total");
            laHead.add("Status");
            laHead.add("Reason");
            loOut.println(csv(laHead));

            for (NotImported loNI : getNotImported(foResults)) {
                List<String> laCols = new ArrayList<>();
                laCols.add(String.valueOf(loNI.line.row.excelRow));
                laCols.add(loNI.line.row.area);
                laCols.add(loNI.branch.branchName);
                laCols.add(loNI.branch.branchCode);
                laCols.add(loNI.line.row.name);
                laCols.add(loNI.line.row.position);
                for (String lsCol : p_oIncentives.keySet()) {
                    laCols.add(String.format("%.2f", loNI.line.row.amounts.get(lsCol)));
                }
                laCols.add(String.format("%.2f", loNI.line.row.total()));
                laCols.add(loNI.separated ? "SEPARATED - NOT ENCODED" : loNI.alreadyEncoded ? "ALREADY ENCODED" : "NOT ENCODED");
                laCols.add(loNI.reason);
                loOut.println(csv(laCols));
            }
        }
    }

    private String resolveBranch(String fsBranch, BranchResult foResult) {
        String lsKey = NameMatcher.normalize(fsBranch);

        String lsOverride = p_oBranchOverride.get(lsKey);
        if (lsOverride != null) return lsOverride;

        List<String[]> laList = p_oBranchByName.get(lsKey);
        if (laList == null || laList.isEmpty()) {
            finish(foResult, Status.FAILED, "Branch name not found in Branch table. Add it to the branch map file.");
            return null;
        }
        if (laList.size() > 1) {
            StringBuilder loSB = new StringBuilder();
            for (String[] laBr : laList) loSB.append(laBr[0]).append(' ');
            finish(foResult, Status.FAILED, "Branch name matches several codes (" + loSB.toString().trim()
                    + "). Add it to the branch map file.");
            return null;
        }
        return laList.get(0)[0];
    }

    /**
     * Incentive.searchBranch() changes the branch on the master but keeps the
     * employee list of the logged-in branch. Rebuild the detail tables for the
     * selected branch the same way Incentive.searchDepartment() does.
     *
     * If you add a public method to Incentive that does this, call it here instead.
     */
    private static void reloadEmployees(Incentive foTrans) throws Exception {
        String[] laMethods = {"createDetail", "createDetailAllocation", "createDetailAllocationEmp",
            "createDetailDeductionAlloc", "createDetailDeductionAllocEmp"};

        for (String lsMethod : laMethods) {
            Method loMethod = Incentive.class.getDeclaredMethod(lsMethod);
            loMethod.setAccessible(true);
            loMethod.invoke(foTrans);
        }
    }

    /**
     * Transaction number of the entry just saved, confirmed from Incentive_Master.
     * Uses the number in the master rowset when it exists in the table; otherwise the
     * latest entry for the branch and period made from the logged-in branch.
     */
    private String savedTransNox(Incentive foTrans, String fsBranchCd) throws SQLException {
        Object loValue = foTrans.getMaster("sTransNox");
        String lsTransNox = loValue == null ? "" : String.valueOf(loValue).trim();

        String lsSQL;
        if (!lsTransNox.isEmpty()) {
            lsSQL = "SELECT sTransNox FROM Incentive_Master"
                    + " WHERE sTransNox = " + SQLUtil.toSQL(lsTransNox)
                    + " AND sBranchCd = " + SQLUtil.toSQL(fsBranchCd);
            ResultSet loRS = p_oApp.executeQuery(lsSQL);
            boolean lbFound = loRS.next();
            MiscUtil.close(loRS);
            if (lbFound) return lsTransNox;
        }

        lsSQL = "SELECT sTransNox FROM Incentive_Master"
                + " WHERE sBranchCd = " + SQLUtil.toSQL(fsBranchCd)
                + " AND sMonthxxx = " + SQLUtil.toSQL(p_sPeriod)
                + " AND cTranStat <> '3'"
                + " AND sTransNox LIKE " + SQLUtil.toSQL(getTransBranch() + "%")
                + " ORDER BY sTransNox DESC LIMIT 1";
        ResultSet loRS = p_oApp.executeQuery(lsSQL);
        lsTransNox = loRS.next() ? loRS.getString("sTransNox") : "";
        MiscUtil.close(loRS);
        return lsTransNox == null ? "" : lsTransNox;
    }

    /** "NumberFormatException: For input string: "" (at Incentive.NewTransaction line 118)" */
    private static String describe(Throwable foErr) {
        Throwable loErr = foErr;
        while (loErr instanceof java.lang.reflect.InvocationTargetException && loErr.getCause() != null) {
            loErr = loErr.getCause();
        }

        StringBuilder loSB = new StringBuilder(loErr.getClass().getSimpleName());
        if (loErr.getMessage() != null) loSB.append(": ").append(loErr.getMessage());

        for (StackTraceElement loEl : loErr.getStackTrace()) {
            if (loEl.getClassName().startsWith("org.rmj.")) {
                String lsClass = loEl.getClassName().substring(loEl.getClassName().lastIndexOf('.') + 1);
                loSB.append(" (at ").append(lsClass).append('.').append(loEl.getMethodName())
                        .append(" line ").append(loEl.getLineNumber()).append(')');
                break;
            }
        }
        return loSB.toString();
    }

    private static int incentiveRow(Incentive foTrans, String fsCode) throws SQLException {
        for (int lnCtr = 1; lnCtr <= foTrans.getIncentiveCount(); lnCtr++) {
            if (fsCode.equals(foTrans.getIncentiveInfo(lnCtr, "sInctveCD"))) return lnCtr;
        }
        return -1;
    }

    private static double toDouble(Object foValue) {
        if (foValue == null) return 0.00;
        if (foValue instanceof Number) return ((Number) foValue).doubleValue();
        return Double.parseDouble(String.valueOf(foValue));
    }

    private static BranchResult finish(BranchResult foResult, Status foStatus, String fsMessage) {
        foResult.status = foStatus;
        foResult.message = fsMessage;
        return foResult;
    }

    /**
     * Summary of the successful upload (or, in a dry run, of what would be saved), one row per
     * branch: transaction number, Excel total vs encoded total, and why they differ
     * (separated employees, employees moved out to / moved in from another branch).
     * Sheet "Adjustments" lists each employee behind a difference.
     */
    public void writeSummary(List<BranchResult> foResults, File foFile) throws IOException {
        Map<String, BranchResult> loByCode = new HashMap<>();
        for (BranchResult loRes : foResults) {
            if (!loRes.branchCode.isEmpty()) loByCode.put(loRes.branchCode.toUpperCase(), loRes);
        }

        try (Workbook loWB = new XSSFWorkbook()) {
            //styles
            Font loFont = loWB.createFont();
            loFont.setFontName("Arial");
            loFont.setFontHeightInPoints((short) 10);
            Font loBold = loWB.createFont();
            loBold.setFontName("Arial");
            loBold.setFontHeightInPoints((short) 10);
            loBold.setBold(true);
            Font loTitleFont = loWB.createFont();
            loTitleFont.setFontName("Arial");
            loTitleFont.setFontHeightInPoints((short) 14);
            loTitleFont.setBold(true);

            short lnAmtFmt = loWB.createDataFormat().getFormat("#,##0.00;[Red]-#,##0.00;-");

            CellStyle loTitle = loWB.createCellStyle();
            loTitle.setFont(loTitleFont);
            CellStyle loPlain = loWB.createCellStyle();
            loPlain.setFont(loFont);
            CellStyle loHead = border(loWB.createCellStyle());
            loHead.setFont(loBold);
            loHead.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            loHead.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            loHead.setWrapText(true);
            loHead.setVerticalAlignment(VerticalAlignment.CENTER);
            loHead.setAlignment(HorizontalAlignment.CENTER);
            CellStyle loText = border(loWB.createCellStyle());
            loText.setFont(loFont);
            loText.setVerticalAlignment(VerticalAlignment.TOP);
            CellStyle loWrap = border(loWB.createCellStyle());
            loWrap.setFont(loFont);
            loWrap.setWrapText(true);
            loWrap.setVerticalAlignment(VerticalAlignment.TOP);
            CellStyle loAmt = border(loWB.createCellStyle());
            loAmt.setFont(loFont);
            loAmt.setDataFormat(lnAmtFmt);
            loAmt.setVerticalAlignment(VerticalAlignment.TOP);
            CellStyle loTotLbl = border(loWB.createCellStyle());
            loTotLbl.setFont(loBold);
            CellStyle loTotAmt = border(loWB.createCellStyle());
            loTotAmt.setFont(loBold);
            loTotAmt.setDataFormat(lnAmtFmt);

            String lsMode = p_bCommit
                    ? "COMMITTED " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date())
                    : "DRY RUN - NOT SAVED";
            String lsSub = "Period " + p_sPeriod + "   |   Transaction prefix " + getTransBranch() + "   |   " + lsMode;

            // ===================== Summary =====================
            Sheet loSum = loWB.createSheet("Summary");
            cell(loSum, 0, 0, "Branch Incentive Upload Summary", loTitle);
            cell(loSum, 1, 0, lsSub, loPlain);
            cell(loSum, 2, 0, "Difference = Encoded Total - Excel Total.  Check = OK when Excel Total - Separated - Moved Out + Moved In = Encoded Total.", loPlain);

            String[] laHead = {"No.", "Branch Code", "Branch", "Transaction No.", "Status", "Excel Total",
                "Less: Separated", "Less: Moved Out", "Add: Moved In", "Encoded Total", "Difference", "Check", "Remarks"};
            int[] laWidth = {6, 12, 34, 17, 11, 15, 15, 15, 15, 15, 15, 9, 90};
            int lnHead = 4;
            for (int lnCol = 0; lnCol < laHead.length; lnCol++) {
                cell(loSum, lnHead, lnCol, laHead[lnCol], loHead);
                loSum.setColumnWidth(lnCol, laWidth[lnCol] * 256);
            }

            // ===================== Adjustments =====================
            Sheet loAdj = loWB.createSheet("Adjustments");
            cell(loAdj, 0, 0, "Employees behind the differences", loTitle);
            cell(loAdj, 1, 0, lsSub, loPlain);
            String[] laAHead = {"Branch Code", "Branch", "Transaction No.", "Adjustment", "Excel Row", "Employee",
                "Amount", "Other Branch", "Details"};
            int[] laAWidth = {12, 34, 17, 13, 10, 36, 14, 40, 70};
            for (int lnCol = 0; lnCol < laAHead.length; lnCol++) {
                cell(loAdj, 3, lnCol, laAHead[lnCol], loHead);
                loAdj.setColumnWidth(lnCol, laAWidth[lnCol] * 256);
            }
            int lnAdjRow = 4;

            int lnRow = lnHead + 1;
            int lnNo = 0;

            //successful branches, then Excel branches whose employees were all moved
            List<Object[]> laEntries = new ArrayList<>();
            for (BranchResult loRes : foResults) {
                if (loRes.status == Status.SAVED || loRes.status == Status.READY) laEntries.add(new Object[]{loRes, loRes.branchName});
            }
            for (String lsName : p_oMovedRows.keySet()) {
                boolean lbInRun = false;
                for (BranchResult loRes : foResults) {
                    if (loRes.branchName.equals(lsName)) lbInRun = true;
                }
                if (!lbInRun) laEntries.add(new Object[]{null, lsName});
            }

            for (Object[] laEntry : laEntries) {
                BranchResult loRes = (BranchResult) laEntry[0];
                String lsName = (String) laEntry[1];
                String lsCode = loRes != null ? loRes.branchCode : (p_oExcelCode.containsKey(lsName) ? p_oExcelCode.get(lsName) : "");
                String lsTrans = loRes != null && loRes.status == Status.SAVED ? loRes.transNox : "";
                String lsStatus = loRes == null ? "ALL MOVED" : String.valueOf(loRes.status);
                Double lnExcelObj = p_oExcelTotal.get(lsName);
                double lnExcel = loRes != null ? loRes.excelTotal : (lnExcelObj == null ? 0.00 : lnExcelObj);
                double lnEncoded = loRes != null ? loRes.total : 0.00;

                double lnSep = 0.00, lnOut = 0.00, lnIn = 0.00;
                List<String> laWhy = new ArrayList<>();

                if (loRes != null) {
                    for (EmployeeLine loLine : loRes.lines) {
                        double lnAmt = loLine.row.total();
                        if (lnAmt <= 0.00) continue;

                        if (!loLine.excluded.isEmpty()) {
                            String lsDate = loLine.excluded.replaceFirst("^" + SEPARATED + " (\\S+?),.*$", "$1");
                            lnSep += lnAmt;
                            laWhy.add(String.format("Separated %s: %s (-%,.2f)", lsDate, loLine.row.name, lnAmt));
                            lnAdjRow = adjRow(loAdj, lnAdjRow, loText, loWrap, loAmt, lsCode, lsName, lsTrans, "SEPARATED",
                                    loLine.row.excelRow, loLine.row.name, -lnAmt, "",
                                    "Separated " + lsDate + "; not encoded. " + loLine.excluded);
                        } else if (!loLine.row.movedFrom.isEmpty()) {
                            String lsFromCode = p_oExcelCode.containsKey(loLine.row.movedFrom) ? p_oExcelCode.get(loLine.row.movedFrom) : "";
                            String lsFrom = (lsFromCode.isEmpty() ? "" : lsFromCode + " ") + loLine.row.movedFrom;
                            lnIn += lnAmt;
                            laWhy.add(String.format("Moved in from %s: %s (+%,.2f)", lsFrom, loLine.row.name, lnAmt));
                            lnAdjRow = adjRow(loAdj, lnAdjRow, loText, loWrap, loAmt, lsCode, lsName, lsTrans, "MOVED IN",
                                    loLine.row.excelRow, loLine.row.name, lnAmt, lsFrom,
                                    "Listed under " + loLine.row.movedFrom + " in the Excel; active in this branch.");
                        }
                    }
                }

                List<Moved> laMoved = p_oMovedRows.get(lsName);
                if (laMoved != null) {
                    for (Moved loMoved : laMoved) {
                        double lnAmt = loMoved.row.total();
                        if (lnAmt <= 0.00) continue;
                        BranchResult loTo = loByCode.get(loMoved.toCode.toUpperCase());
                        String lsTo = loMoved.toCode + (loMoved.toName.isEmpty() ? "" : " " + loMoved.toName);
                        String lsOutcome = loTo == null ? "not processed"
                                : loTo.status == Status.SAVED ? "encoded in " + loTo.transNox
                                : loTo.status == Status.READY ? "will be encoded there"
                                : "NOT ENCODED there (" + loTo.status + "), see not-imported list";
                        lnOut += lnAmt;
                        laWhy.add(String.format("Moved out to %s: %s (-%,.2f, %s)", lsTo, loMoved.row.name, lnAmt, lsOutcome));
                        lnAdjRow = adjRow(loAdj, lnAdjRow, loText, loWrap, loAmt, lsCode, lsName, lsTrans, "MOVED OUT",
                                loMoved.row.excelRow, loMoved.row.name, -lnAmt, lsTo,
                                "Active in " + lsTo + " (" + loMoved.employeeId + "); " + lsOutcome + ".");
                    }
                }

                if (laWhy.isEmpty()) laWhy.add("No difference");
                if (Math.abs(lnExcel - lnSep - lnOut + lnIn - lnEncoded) > 0.005) {
                    laWhy.add("UNEXPLAINED DIFFERENCE - please check this branch");
                }

                int lnX = lnRow + 1; //Excel row number for formulas
                lnNo++;
                cellNum(loSum, lnRow, 0, lnNo, loText);
                cell(loSum, lnRow, 1, lsCode, loText);
                cell(loSum, lnRow, 2, lsName, loText);
                cell(loSum, lnRow, 3, lsTrans, loText);
                cell(loSum, lnRow, 4, lsStatus, loText);
                cellNum(loSum, lnRow, 5, IncentiveExcelReader.round2(lnExcel), loAmt);
                cellNum(loSum, lnRow, 6, IncentiveExcelReader.round2(lnSep), loAmt);
                cellNum(loSum, lnRow, 7, IncentiveExcelReader.round2(lnOut), loAmt);
                cellNum(loSum, lnRow, 8, IncentiveExcelReader.round2(lnIn), loAmt);
                cellNum(loSum, lnRow, 9, IncentiveExcelReader.round2(lnEncoded), loAmt);
                formula(loSum, lnRow, 10, "J" + lnX + "-F" + lnX, loAmt);
                formula(loSum, lnRow, 11, "IF(ABS(F" + lnX + "-G" + lnX + "-H" + lnX + "+I" + lnX + "-J" + lnX + ")<0.005,\"OK\",\"CHECK\")", loText);
                cell(loSum, lnRow, 12, String.join("\n", laWhy), loWrap);
                lnRow++;
            }

            //totals
            int lnFirst = lnHead + 2, lnLast = lnRow;
            cell(loSum, lnRow, 2, "TOTAL (" + lnNo + " branches)", loTotLbl);
            for (int lnCol = 5; lnCol <= 10; lnCol++) {
                String lsCol = String.valueOf((char) ('A' + lnCol));
                formula(loSum, lnRow, lnCol, lnNo == 0 ? "0" : "SUM(" + lsCol + lnFirst + ":" + lsCol + lnLast + ")", loTotAmt);
            }
            formula(loSum, lnRow, 11, lnNo == 0 ? "\"OK\"" : "IF(COUNTIF(L" + lnFirst + ":L" + lnLast + ",\"CHECK\")=0,\"OK\",\"CHECK\")", loTotLbl);

            if (lnAdjRow == 4) {
                cell(loAdj, 4, 0, "No differences: every branch was encoded exactly as in the Excel.", loPlain);
            } else {
                cell(loAdj, lnAdjRow, 5, "NET DIFFERENCE", loTotLbl);
                formula(loAdj, lnAdjRow, 6, "SUM(G5:G" + lnAdjRow + ")", loTotAmt);
            }

            loSum.createFreezePane(3, lnHead + 1);
            if (lnNo > 0) loSum.setAutoFilter(new CellRangeAddress(lnHead, lnRow - 1, 0, laHead.length - 1));
            loAdj.createFreezePane(0, 4);
            if (lnAdjRow > 4) loAdj.setAutoFilter(new CellRangeAddress(3, lnAdjRow - 1, 0, laAHead.length - 1));
            loWB.setForceFormulaRecalculation(true);

            try (FileOutputStream loOut = new FileOutputStream(foFile)) {
                loWB.write(loOut);
            }
        }
    }

    private static int adjRow(Sheet foSheet, int fnRow, CellStyle foText, CellStyle foWrap, CellStyle foAmt,
            String fsCode, String fsBranch, String fsTrans, String fsType, int fnExcelRow, String fsName,
            double fnAmt, String fsOther, String fsDetails) {
        cell(foSheet, fnRow, 0, fsCode, foText);
        cell(foSheet, fnRow, 1, fsBranch, foText);
        cell(foSheet, fnRow, 2, fsTrans, foText);
        cell(foSheet, fnRow, 3, fsType, foText);
        cellNum(foSheet, fnRow, 4, fnExcelRow, foText);
        cell(foSheet, fnRow, 5, fsName, foText);
        cellNum(foSheet, fnRow, 6, IncentiveExcelReader.round2(fnAmt), foAmt);
        cell(foSheet, fnRow, 7, fsOther, foText);
        cell(foSheet, fnRow, 8, fsDetails, foWrap);
        return fnRow + 1;
    }

    private static CellStyle border(CellStyle foStyle) {
        foStyle.setBorderTop(BorderStyle.THIN);
        foStyle.setBorderBottom(BorderStyle.THIN);
        foStyle.setBorderLeft(BorderStyle.THIN);
        foStyle.setBorderRight(BorderStyle.THIN);
        return foStyle;
    }

    private static org.apache.poi.ss.usermodel.Cell newCell(Sheet foSheet, int fnRow, int fnCol, CellStyle foStyle) {
        org.apache.poi.ss.usermodel.Row loRow = foSheet.getRow(fnRow);
        if (loRow == null) loRow = foSheet.createRow(fnRow);
        org.apache.poi.ss.usermodel.Cell loCell = loRow.createCell(fnCol);
        loCell.setCellStyle(foStyle);
        return loCell;
    }

    private static void cell(Sheet foSheet, int fnRow, int fnCol, String fsValue, CellStyle foStyle) {
        newCell(foSheet, fnRow, fnCol, foStyle).setCellValue(fsValue == null ? "" : fsValue);
    }

    private static void cellNum(Sheet foSheet, int fnRow, int fnCol, double fnValue, CellStyle foStyle) {
        newCell(foSheet, fnRow, fnCol, foStyle).setCellValue(fnValue);
    }

    private static void formula(Sheet foSheet, int fnRow, int fnCol, String fsFormula, CellStyle foStyle) {
        newCell(foSheet, fnRow, fnCol, foStyle).setCellFormula(fsFormula);
    }

    /** One line per Excel row, with the branch outcome repeated on each line. */
    public void writeReport(List<BranchResult> foResults, File foFile) throws IOException {
        try (PrintWriter loOut = new PrintWriter(new OutputStreamWriter(new FileOutputStream(foFile), StandardCharsets.UTF_8))) {
            loOut.print('\uFEFF'); //BOM so Excel opens it as UTF-8

            List<String> laHead = new ArrayList<>();
            laHead.add("Excel Row");
            laHead.add("Area");
            laHead.add("Branch");
            laHead.add("Branch Code");
            laHead.add("Branch Status");
            laHead.add("Trans No");
            laHead.add("Branch Message");
            laHead.add("Name (Excel)");
            laHead.add("Position");
            laHead.add("Employee ID");
            laHead.add("Name (System)");
            laHead.add("Match");
            laHead.add("Match Note");
            laHead.addAll(p_oIncentives.keySet());
            laHead.add("Total");
            laHead.add("Remarks");
            loOut.println(csv(laHead));

            for (BranchResult loRes : foResults) {
                for (EmployeeLine loLine : loRes.lines) {
                    List<String> laCols = new ArrayList<>();
                    laCols.add(String.valueOf(loLine.row.excelRow));
                    laCols.add(loLine.row.area);
                    laCols.add(loRes.branchName);
                    laCols.add(loRes.branchCode);
                    laCols.add(String.valueOf(loRes.status));
                    laCols.add(loRes.transNox);
                    laCols.add(loRes.message);
                    laCols.add(loLine.row.name);
                    laCols.add(loLine.row.position);
                    laCols.add(loLine.employeeId);
                    laCols.add(loLine.dbName);
                    laCols.add(loLine.employeeId.isEmpty() && loLine.matchType != MatchType.AMBIGUOUS
                            ? "NOT_FOUND" : String.valueOf(loLine.matchType));
                    laCols.add(loLine.note);
                    for (String lsCol : p_oIncentives.keySet()) {
                        laCols.add(String.format("%.2f", loLine.row.amounts.get(lsCol)));
                    }
                    laCols.add(String.format("%.2f", loLine.row.total()));
                    laCols.add(!loLine.excluded.isEmpty() ? loLine.excluded
                            : !loLine.problem.isEmpty() ? loLine.problem : loLine.remark);
                    loOut.println(csv(laCols));
                }
            }
        }
    }

    private static String csv(List<String> foCols) {
        StringBuilder loSB = new StringBuilder();
        for (int lnCtr = 0; lnCtr < foCols.size(); lnCtr++) {
            if (lnCtr > 0) loSB.append(',');
            String lsVal = foCols.get(lnCtr) == null ? "" : foCols.get(lnCtr);
            if (lsVal.contains(",") || lsVal.contains("\"") || lsVal.contains("\n")) {
                lsVal = "\"" + lsVal.replace("\"", "\"\"") + "\"";
            }
            loSB.append(lsVal);
        }
        return loSB.toString();
    }
}
