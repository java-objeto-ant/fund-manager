package base;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import static org.junit.Assert.*;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;
import org.rmj.appdriver.GRider;
import org.rmj.fund.manager.upload.BranchIncentiveUploader;
import org.rmj.fund.manager.upload.BranchIncentiveUploader.BranchResult;
import org.rmj.fund.manager.upload.BranchIncentiveUploader.Status;
import org.rmj.fund.manager.upload.IncentiveExcelReader;
import org.rmj.fund.manager.upload.IncentiveExcelReader.UploadRow;
import org.rmj.fund.manager.upload.NameMatcher;

/**
 * Uploads the monthly branch incentive Excel file as Incentive transactions.
 *
 * 1. Set the values in the SETTINGS section below.
 * 2. Run with COMMIT = false (dry run). Nothing is saved; review the report CSV
 *    written next to the Excel file.
 * 3. Set COMMIT = true and run again to save.
 *
 * Tip: for the first real save, put two or three branch names in ONLY_BRANCHES,
 * commit, and check the entries in the incentive screen before uploading all.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class IncentiveUpload {

    // ===================== SETTINGS =====================
    static final String LOGIN_USER = "M001111122";
    static final String BYPASS_USER = "M001111122";   // this user skips Incentive's permission checks
                                                      // (employee level, department, user level); "" = off
    static final String EXCEL_FILE = "D:/Incentives/2026 August Incentives.xlsx";
    static final String SHEET = "Sheet1";

    static final String PERIOD = "202608";                       // sMonthxxx (yyyyMM)
    static final String REMARKS = "August 2026 Branch Incentive";  // sRemarksx

    static final boolean COMMIT = true;                         // false = dry run, true = save

    /** Excel column header -> incentive code (Incentive.sInctveCD). Fill in the codes. */
    static final String[][] INCENTIVES = {
        {"Branch Incentive", "015"},
        {"FS Incentive", "006"},
        {"CI Incentive", "008"},
        {"REPO", "009"}
    };

    /** Excel branch name -> sBranchCd, only for names that differ from Branch.sBranchNm. */
    static final String[][] BRANCH_MAP = {
        {"LGK Marilao - Honda", "M188"}
    };

    /**
     * Satellite branch -> branch whose employee records it uses. The entry stays under
     * the satellite branch; only the employees listed in Excel are kept on it.
     */
    static final String[][] EMPLOYEE_SOURCE = {
        {"M0R1", "M001"},
    };

    /** Leave empty to upload all branches; otherwise only these branch names. */
    static final List<String> ONLY_BRANCHES = Arrays.asList(
        //"GMC Dagupan - 2H",
        //"LGK San Felipe - Honda"
    );

    static final String TRANS_BRANCH = "M0W1";      // prefix of the new transaction numbers (M0W126000001)

    static final boolean SKIP_EXISTING = true;      // skip branches already uploaded for PERIOD...
    static final String EXISTING_FROM = "M0W1";     // ...by an entry whose sTransNox starts with this
                                                    //    (several: "M0W1,M001"); others are disregarded
    // ====================================================

    static GRider instance = new GRider();
    static BranchIncentiveUploader trans;
    static List<UploadRow> rows;
    static List<BranchResult> result;

    public IncentiveUpload() {
    }

    @BeforeClass
    public static void setUpClass() {
        if (!instance.logUser("gRider", LOGIN_USER)) {
            System.err.println(instance.getMessage() + instance.getErrMsg());
            System.exit(1);
        }

        Map<String, String> loIncentives = new LinkedHashMap<>();
        for (String[] laInc : INCENTIVES) {
            loIncentives.put(laInc[0], laInc[1]);
        }

        Map<String, String> loBranchMap = new HashMap<>();
        for (String[] laMap : BRANCH_MAP) {
            loBranchMap.put(laMap[0], laMap[1]);
        }

        trans = new BranchIncentiveUploader(instance, loIncentives);
        trans.setPeriod(PERIOD);
        trans.setRemarks(REMARKS);
        trans.setCommit(COMMIT);
        trans.setSkipExisting(SKIP_EXISTING);
        trans.setTransBranch(TRANS_BRANCH);
        trans.setExistingFrom(EXISTING_FROM);
        trans.setBypassUser(BYPASS_USER);

        Map<String, String> loEmpSource = new HashMap<>();
        for (String[] laSrc : EMPLOYEE_SOURCE) {
            loEmpSource.put(laSrc[0], laSrc[1]);
        }
        trans.setEmployeeSource(loEmpSource);
        trans.setBranchOverride(loBranchMap);
    }

    @AfterClass
    public static void tearDownClass() {
    }

    @Test
    public void test01ReadExcel() {
        try {
            List<String> laColumns = new ArrayList<>();
            for (String[] laInc : INCENTIVES) {
                laColumns.add(laInc[0]);
            }

            IncentiveExcelReader loReader = new IncentiveExcelReader();
            rows = loReader.read(new File(EXCEL_FILE), SHEET, laColumns);

            if (!loReader.getErrors().isEmpty()) {
                fail("Excel file has problems:\n  " + String.join("\n  ", loReader.getErrors()));
            }

            //upload only selected branches
            if (!ONLY_BRANCHES.isEmpty()) {
                Set<String> loKeep = new HashSet<>();
                for (String lsBranch : ONLY_BRANCHES) {
                    loKeep.add(NameMatcher.normalize(lsBranch));
                }

                List<UploadRow> laSelected = new ArrayList<>();
                for (UploadRow loRow : rows) {
                    if (loKeep.contains(NameMatcher.normalize(loRow.branch))) {
                        laSelected.add(loRow);
                    }
                }
                rows = laSelected;
            }

            assertFalse("No employee rows to upload.", rows.isEmpty());

            Map<String, Double> loTotals = new LinkedHashMap<>();
            Set<String> loBranches = new HashSet<>();
            double lnGrand = 0.00;
            for (UploadRow loRow : rows) {
                loBranches.add(NameMatcher.normalize(loRow.branch));
                lnGrand += loRow.total();
                for (Map.Entry<String, Double> loEntry : loRow.amounts.entrySet()) {
                    Double lnSum = loTotals.get(loEntry.getKey());
                    loTotals.put(loEntry.getKey(), (lnSum == null ? 0.00 : lnSum) + loEntry.getValue());
                }
            }

            System.out.println("----------------------------------------");
            System.out.println("Rows     : " + rows.size());
            System.out.println("Branches : " + loBranches.size());
            for (Map.Entry<String, Double> loEntry : loTotals.entrySet()) {
                System.out.println(String.format("%-20s %,16.2f", loEntry.getKey(), loEntry.getValue()));
            }
            System.out.println(String.format("%-20s %,16.2f", "Total", lnGrand));
            System.out.println("----------------------------------------");
        } catch (Exception e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void test02Prepare() {
        try {
            List<String> laErrors = trans.prepare();
            if (!laErrors.isEmpty()) {
                fail("Setup problems:\n  " + String.join("\n  ", laErrors));
            }

            System.out.println("----------------------------------------");
            System.out.println(COMMIT ? "*** COMMIT MODE: valid branches will be SAVED ***" : "Dry run: nothing will be saved.");
            System.out.println("Transaction numbers: " + trans.getTransBranch() + "... (duplicate check: " + EXISTING_FROM + ")");
            System.out.println("Period " + PERIOD + ", logged in branch " + instance.getBranchCode()
                    + ", user " + instance.getUserID() + (trans.isBypassUser() ? " (permission checks bypassed)" : ""));
            for (String lsLine : trans.describeIncentives()) {
                System.out.println("  " + lsLine);
            }
            System.out.println("----------------------------------------");
        } catch (Exception e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void test03Process() {
        try {
            assertNotNull("Excel was not read.", rows);
            result = trans.process(rows); //runs prepare() itself if test02 did not complete
            assertFalse("No branch processed.", result.isEmpty());
        } catch (Exception e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void test04WriteReport() {
        try {
            assertNotNull("Nothing was processed.", result);

            File loExcel = new File(EXCEL_FILE);
            String lsStamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
            String lsBase = loExcel.getName().replaceAll("\\.[^.]+$", "");
            File loReport = new File(loExcel.getAbsoluteFile().getParentFile(),
                    lsBase + (COMMIT ? "_UPLOAD_" : "_DRYRUN_") + lsStamp + ".csv");

            trans.writeReport(result, loReport);

            File loMissing = new File(loExcel.getAbsoluteFile().getParentFile(),
                    lsBase + (COMMIT ? "_NOT_IMPORTED_" : "_DRYRUN_NOT_IMPORTED_") + lsStamp + ".csv");
            trans.writeNotImported(result, loMissing);

            File loSummary = new File(loExcel.getAbsoluteFile().getParentFile(),
                    lsBase + (COMMIT ? "_UPLOAD_SUMMARY_" : "_DRYRUN_SUMMARY_") + lsStamp + ".xlsx");
            trans.writeSummary(result, loSummary);

            Map<Status, Integer> loCount = new LinkedHashMap<>();
            Map<Status, Double> loAmount = new LinkedHashMap<>();
            for (BranchResult loRes : result) {
                Integer lnCnt = loCount.get(loRes.status);
                Double lnAmt = loAmount.get(loRes.status);
                loCount.put(loRes.status, (lnCnt == null ? 0 : lnCnt) + 1);
                loAmount.put(loRes.status, (lnAmt == null ? 0.00 : lnAmt) + loRes.total);
            }

            System.out.println("----------------------------------------");
            System.out.println("Summary (" + result.size() + " branches)");
            for (Status loSt : loCount.keySet()) {
                System.out.println(String.format("  %-8s %4d branches  %,16.2f", loSt, loCount.get(loSt), loAmount.get(loSt)));
            }
            System.out.println("Report       : " + loReport.getAbsolutePath());
            System.out.println("Summary      : " + loSummary.getAbsolutePath());
            System.out.println("Not imported : " + loMissing.getAbsolutePath());
            System.out.println("----------------------------------------");

            BranchIncentiveUploader.printSaved(result, COMMIT);
            BranchIncentiveUploader.printMoved(result, COMMIT);
            BranchIncentiveUploader.printNotImported(result, COMMIT);
        } catch (Exception e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void test05AllEncoded() {
        assertNotNull("Nothing was processed.", result);

        //every row with an amount must be encoded (now or by an earlier upload)
        List<String> laMissing = new ArrayList<>();
        double lnAmount = 0.00;
        for (BranchIncentiveUploader.NotImported loNI : BranchIncentiveUploader.getNotImported(result)) {
            if (loNI.alreadyEncoded || loNI.separated) continue;   //separated employees are left out on purpose
            lnAmount += loNI.line.row.total();
            laMissing.add("row " + loNI.line.row.excelRow + " " + loNI.branch.branchName + " - "
                    + loNI.line.row.name + String.format(" %,.2f", loNI.line.row.total()) + ": " + loNI.reason);
        }

        if (!laMissing.isEmpty()) {
            fail(laMissing.size() + " employee row(s) " + String.format("(%,.2f)", lnAmount)
                    + (COMMIT ? " NOT imported" : " would NOT be imported") + ":\n  " + String.join("\n  ", laMissing));
        }
    }
}
