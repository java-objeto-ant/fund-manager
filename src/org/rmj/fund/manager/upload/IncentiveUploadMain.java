package org.rmj.fund.manager.upload;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.rmj.appdriver.GRider;
import org.rmj.fund.manager.upload.BranchIncentiveUploader.BranchResult;
import org.rmj.fund.manager.upload.BranchIncentiveUploader.Status;
import org.rmj.fund.manager.upload.IncentiveExcelReader.UploadRow;

/**
 * Uploads the monthly branch incentive Excel file as Incentive transactions.
 *
 * Usage:
 *   IncentiveUploadMain <config.properties> <workbook.xlsx> [--commit]
 *
 * Without --commit nothing is saved: every branch is built and validated and a
 * report CSV is written next to the workbook. Review it, then run again with
 * --commit to save.
 */
public class IncentiveUploadMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("Usage: IncentiveUploadMain <config.properties> <workbook.xlsx> [--commit]");
            System.exit(1);
        }

        File loConfig = new File(args[0]);
        File loExcel = new File(args[1]);
        boolean lbCommit = args.length > 2 && args[2].equalsIgnoreCase("--commit");

        Properties loProp = new Properties();
        try (Reader loReader = new InputStreamReader(new FileInputStream(loConfig), StandardCharsets.UTF_8)) {
            loProp.load(loReader);
        }

        //incentive columns: incentive.1.column / incentive.1.code, incentive.2...
        Map<String, String> loIncentives = new LinkedHashMap<>();
        for (int lnCtr = 1; lnCtr <= 20; lnCtr++) {
            String lsCol = loProp.getProperty("incentive." + lnCtr + ".column", "").trim();
            String lsCode = loProp.getProperty("incentive." + lnCtr + ".code", "").trim();
            if (lsCol.isEmpty()) continue;
            if (lsCode.isEmpty()) {
                fail("incentive." + lnCtr + ".code is empty for column '" + lsCol + "'.");
            }
            loIncentives.put(lsCol, lsCode);
        }
        if (loIncentives.isEmpty()) fail("No incentive columns configured (incentive.1.column / incentive.1.code).");

        //read the workbook
        IncentiveExcelReader loReader = new IncentiveExcelReader();
        List<UploadRow> laRows = loReader.read(loExcel, loProp.getProperty("excel.sheet", "").trim(),
                new java.util.ArrayList<>(loIncentives.keySet()));
        if (!loReader.getErrors().isEmpty()) {
            System.out.println("The workbook has problems; nothing was uploaded:");
            for (String lsErr : loReader.getErrors()) System.out.println("  - " + lsErr);
            System.exit(1);
        }
        System.out.println("Read " + laRows.size() + " employee rows from " + loExcel.getName());

        //login
        GRider loApp = new GRider();
        if (!loApp.logUser(loProp.getProperty("login.product", "gRider").trim(),
                loProp.getProperty("login.user", "").trim())) {
            fail("Login failed: " + loApp.getMessage() + " " + loApp.getErrMsg());
        }

        BranchIncentiveUploader loUploader = new BranchIncentiveUploader(loApp, loIncentives);
        loUploader.setPeriod(loProp.getProperty("period", "").trim());
        loUploader.setRemarks(loProp.getProperty("remarks", "").trim());
        loUploader.setCommit(lbCommit);
        loUploader.setSkipExisting(!"false".equalsIgnoreCase(loProp.getProperty("skip.existing", "true").trim()));
        loUploader.setExistingFrom(loProp.getProperty("existing.from", "M001").trim());
        loUploader.setBypassUser(loProp.getProperty("bypass.user", "").trim());

        //employee.source=M0R1:M001,M0R2:M001
        Map<String, String> loEmpSource = new LinkedHashMap<>();
        for (String lsPair : loProp.getProperty("employee.source", "").split(",")) {
            String[] laPair = lsPair.split(":");
            if (laPair.length == 2 && !laPair[0].trim().isEmpty()) loEmpSource.put(laPair[0].trim(), laPair[1].trim());
        }
        loUploader.setEmployeeSource(loEmpSource);

        String lsMapFile = loProp.getProperty("branch.map.file", "").trim();
        if (!lsMapFile.isEmpty()) {
            File loMap = new File(lsMapFile);
            if (!loMap.isAbsolute()) loMap = new File(loConfig.getAbsoluteFile().getParentFile(), lsMapFile);
            loUploader.setBranchOverride(readBranchMap(loMap));
        }

        List<String> laErr = loUploader.prepare();
        if (!laErr.isEmpty()) {
            System.out.println("Setup problems; nothing was uploaded:");
            for (String lsErr : laErr) System.out.println("  - " + lsErr);
            System.exit(1);
        }

        System.out.println(lbCommit
                ? "*** COMMIT MODE: valid branches will be SAVED ***"
                : "Dry run: nothing will be saved. Add --commit to save.");
        System.out.println("Period " + loProp.getProperty("period") + ", logged in branch " + loApp.getBranchCode());
        for (String lsLine : loUploader.describeIncentives()) System.out.println("  " + lsLine);
        System.out.println();

        List<BranchResult> laResult = loUploader.process(laRows);

        //report
        String lsStamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
        String lsBase = loExcel.getName().replaceAll("\\.[^.]+$", "");
        File loReport = new File(loExcel.getAbsoluteFile().getParentFile(),
                lsBase + (lbCommit ? "_UPLOAD_" : "_DRYRUN_") + lsStamp + ".csv");
        loUploader.writeReport(laResult, loReport);

        File loMissing = new File(loExcel.getAbsoluteFile().getParentFile(),
                lsBase + (lbCommit ? "_NOT_IMPORTED_" : "_DRYRUN_NOT_IMPORTED_") + lsStamp + ".csv");
        loUploader.writeNotImported(laResult, loMissing);
        BranchIncentiveUploader.printSaved(laResult, lbCommit);
        BranchIncentiveUploader.printMoved(laResult, lbCommit);
        BranchIncentiveUploader.printNotImported(laResult, lbCommit);

        //summary
        Map<Status, int[]> loCount = new EnumMap<>(Status.class);
        Map<Status, double[]> loAmount = new EnumMap<>(Status.class);
        for (Status loSt : Status.values()) {
            loCount.put(loSt, new int[1]);
            loAmount.put(loSt, new double[1]);
        }
        for (BranchResult loRes : laResult) {
            loCount.get(loRes.status)[0]++;
            loAmount.get(loRes.status)[0] += loRes.total;
        }

        System.out.println();
        System.out.println("Summary (" + laResult.size() + " branches)");
        for (Status loSt : Status.values()) {
            if (loCount.get(loSt)[0] == 0) continue;
            System.out.println(String.format("  %-8s %4d branches  %,16.2f", loSt, loCount.get(loSt)[0], loAmount.get(loSt)[0]));
        }
        System.out.println("Report       : " + loReport.getAbsolutePath());
        System.out.println("Not imported : " + loMissing.getAbsolutePath());

        System.exit(loCount.get(Status.FAILED)[0] > 0 ? 2 : 0);
    }

    /** Lines of "Excel Branch Name = sBranchCd"; # starts a comment. */
    static Map<String, String> readBranchMap(File foFile) throws Exception {
        Map<String, String> loMap = new LinkedHashMap<>();
        if (!foFile.exists()) {
            System.out.println("Branch map file not found (ignored): " + foFile.getAbsolutePath());
            return loMap;
        }
        for (String lsLine : Files.readAllLines(foFile.toPath(), StandardCharsets.UTF_8)) {
            lsLine = lsLine.replace("\uFEFF", "").trim();
            if (lsLine.isEmpty() || lsLine.startsWith("#")) continue;
            int lnPos = lsLine.lastIndexOf('=');
            if (lnPos <= 0) continue;
            loMap.put(lsLine.substring(0, lnPos).trim(), lsLine.substring(lnPos + 1).trim());
        }
        return loMap;
    }

    private static void fail(String fsMessage) {
        System.out.println(fsMessage);
        System.exit(1);
    }
}
