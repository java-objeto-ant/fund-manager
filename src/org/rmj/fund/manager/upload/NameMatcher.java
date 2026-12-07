package org.rmj.fund.manager.upload;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Matches an employee name from Excel against the employees loaded by
 * Incentive for a branch.
 *
 * Excel format: Last Name, First Name Suffix Middle Name
 *
 * An Excel name matches an employee when:
 *   - the LAST NAME (text before the comma) equals Client_Master.sLastName, and
 *   - the FIRST WORD after the comma equals the first word of Client_Master.sFrstName.
 * Everything after the first word (rest of the first name, suffix, middle name
 * or initial) is ignored, so "Ocan, Vincent R." matches first name "Vincent Louis".
 *
 * Compared without case, accents (n with tilde = n), punctuation and spaces in
 * the last name ("Dela Cruz" = "Delacruz", "Jumao-as" = "Jumaoas").
 * "Ma." and "Maria" are treated as the same first name.
 * Suffixes (Jr, Sr, II, III, IV) are ignored.
 *
 * Names without a comma are also tried as "Last First ..." and "First ... Last".
 *
 * Only if two employees of the branch have the same last name and first word,
 * the remaining words (second first name, middle name or initial) decide.
 * If that does not decide it, the name is AMBIGUOUS and is never guessed.
 */
public final class NameMatcher {

    public enum MatchType { EXACT, AMBIGUOUS, NOT_FOUND }

    /** one way of reading a name: last name key, first word, remaining words */
    static final class Parsed {
        final String last;      // normalized, no spaces
        final String first;     // first word of the first name
        final String[] rest;    // remaining words (rest of first name, middle)

        Parsed(String fsLast, String fsFirst, String[] faRest) {
            last = fsLast;
            first = fsFirst;
            rest = faRest;
        }
    }

    public static class Candidate {
        public final String employeeId;
        public final String name;       // display name (sCompnyNm)
        final Parsed parsed;

        public Candidate(String fsEmployeeId, String fsName, String fsLastName, String fsFirstName, String fsMiddleName) {
            employeeId = fsEmployeeId;
            name = fsName == null ? "" : fsName;

            String lsLast = lastKey(fsLastName);
            String[] laFirst = words(fsFirstName);

            if (lsLast.isEmpty() || laFirst.length == 0) {
                //no structured name on file: read the display name like an Excel name
                List<Parsed> laList = parse(name);
                parsed = laList.isEmpty() ? new Parsed("", "", new String[0]) : laList.get(0);
            } else {
                List<String> laRest = new ArrayList<>(Arrays.asList(laFirst).subList(1, laFirst.length));
                laRest.addAll(Arrays.asList(words(fsMiddleName)));
                parsed = new Parsed(lsLast, laFirst[0], laRest.toArray(new String[0]));
            }
        }

        /** "last name 'delacruz', first name 'juan'" */
        String describe() {
            return name + " (" + employeeId + ")";
        }
    }

    public static class Result {
        public final MatchType type;
        public final Candidate candidate;  // null unless EXACT
        public final String note;

        Result(MatchType foType, Candidate foCandidate, String fsNote) {
            type = foType;
            candidate = foCandidate;
            note = fsNote;
        }
    }

    private NameMatcher() {
    }

    public static String normalize(String fsValue) {
        if (fsValue == null) return "";
        String lsVal = Normalizer.normalize(fsValue, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        lsVal = lsVal.toLowerCase().replaceAll("[^a-z0-9]+", " ").trim();
        return lsVal;
    }

    /** normalized words without suffixes (jr, sr, ii, iii, iv) */
    static String[] words(String fsValue) {
        String lsVal = (" " + normalize(fsValue) + " ").replaceAll(" (jr|sr|ii|iii|iv)(?= )", "").trim();
        return lsVal.isEmpty() ? new String[0] : lsVal.split(" ");
    }

    /** last name for comparing: normalized, suffix removed, no spaces */
    static String lastKey(String fsValue) {
        return String.join("", words(fsValue));
    }

    /** the possible ways to read an Excel name */
    static List<Parsed> parse(String fsName) {
        List<Parsed> laList = new ArrayList<>();
        if (fsName == null) return laList;

        int lnComma = fsName.indexOf(',');
        if (lnComma >= 0) {
            String lsLast = lastKey(fsName.substring(0, lnComma));
            String[] laRight = words(fsName.substring(lnComma + 1));
            if (!lsLast.isEmpty() && laRight.length > 0) {
                laList.add(new Parsed(lsLast, laRight[0], Arrays.copyOfRange(laRight, 1, laRight.length)));
            }
            return laList;
        }

        //no comma, e.g. "Gutierrez. Teody S", "Tatunay Jimboy Corpuz", "Gio Carlo C. Torreno"
        String[] laTok = words(fsName);
        if (laTok.length < 2) return laList;

        //Last [Last...] First ...
        for (int lnCtr = 1; lnCtr < laTok.length; lnCtr++) {
            laList.add(new Parsed(String.join("", Arrays.copyOfRange(laTok, 0, lnCtr)), laTok[lnCtr],
                    Arrays.copyOfRange(laTok, lnCtr + 1, laTok.length)));
        }
        //First ... Last
        laList.add(new Parsed(laTok[laTok.length - 1], laTok[0], Arrays.copyOfRange(laTok, 1, laTok.length - 1)));
        return laList;
    }

    static boolean sameFirst(String fsA, String fsB) {
        if (fsA.equals(fsB)) return true;
        return isMaria(fsA) && isMaria(fsB);
    }

    private static boolean isMaria(String fsValue) {
        return fsValue.equals("ma") || fsValue.equals("maria");
    }

    /** every candidate with the same last name and first word (no tie-breaking) */
    public static List<Candidate> findAll(String fsName, List<Candidate> foCandidates) {
        List<Candidate> laHits = new ArrayList<>();
        List<Parsed> laReads = parse(fsName);
        for (Candidate loCand : foCandidates) {
            if (loCand.parsed.last.isEmpty()) continue;
            for (Parsed loRead : laReads) {
                if (loRead.last.equals(loCand.parsed.last) && sameFirst(loRead.first, loCand.parsed.first)) {
                    laHits.add(loCand);
                    break;
                }
            }
        }
        return laHits;
    }

    /**
     * Short last-name prefixes (first 3 letters of the last name without spaces or
     * punctuation, accents removed, e.g. "De Vera" -> "dev") to search Client_Master.sLastName
     * (compared the same way, without spaces or punctuation); the results are then
     * checked with findAll().
     */
    public static List<String> lastNamePrefixes(String fsName) {
        List<String> laList = new ArrayList<>();
        for (Parsed loRead : parse(fsName)) {
            String lsPfx = loRead.last.length() > 3 ? loRead.last.substring(0, 3) : loRead.last;
            if (!lsPfx.isEmpty() && !laList.contains(lsPfx)) laList.add(lsPfx);
        }
        return laList;
    }

    /** "last name 'gabad' + first name 'kevin'" */
    public static String describeName(String fsName) {
        List<Parsed> laReads = parse(fsName);
        if (laReads.isEmpty()) return "name not in 'Last Name, First Name' format";
        return "last name '" + laReads.get(0).last + "' + first name '" + laReads.get(0).first + "'";
    }

    public static Result match(String fsName, List<Candidate> foCandidates) {
        List<Parsed> laReads = parse(fsName);
        if (laReads.isEmpty()) {
            return new Result(MatchType.NOT_FOUND, null, "name is not in 'Last Name, First Name' format");
        }

        //employees with the same last name and first word
        List<Candidate> laHits = new ArrayList<>();
        List<Parsed> laHitRead = new ArrayList<>();
        for (Candidate loCand : foCandidates) {
            if (loCand.parsed.last.isEmpty()) continue;
            for (Parsed loRead : laReads) {
                if (loRead.last.equals(loCand.parsed.last) && sameFirst(loRead.first, loCand.parsed.first)) {
                    laHits.add(loCand);
                    laHitRead.add(loRead);
                    break;
                }
            }
        }

        if (laHits.size() == 1) return new Result(MatchType.EXACT, laHits.get(0), "");

        if (laHits.isEmpty()) {
            return new Result(MatchType.NOT_FOUND, null, hint(laReads, foCandidates));
        }

        //same last name and first word: the remaining words decide
        int lnBest = 0;
        List<Candidate> laBest = new ArrayList<>();
        for (int lnCtr = 0; lnCtr < laHits.size(); lnCtr++) {
            int lnScore = score(laHitRead.get(lnCtr).rest, laHits.get(lnCtr).parsed.rest);
            if (lnScore > lnBest) {
                lnBest = lnScore;
                laBest.clear();
            }
            if (lnScore == lnBest && lnScore > 0) laBest.add(laHits.get(lnCtr));
        }
        if (laBest.size() == 1) {
            return new Result(MatchType.EXACT, laBest.get(0), "same last and first name as another employee; matched by middle name");
        }

        StringBuilder loSB = new StringBuilder("same last name and first name as ");
        for (int lnCtr = 0; lnCtr < laHits.size(); lnCtr++) {
            if (lnCtr > 0) loSB.append(" / ");
            loSB.append(laHits.get(lnCtr).describe());
        }
        return new Result(MatchType.AMBIGUOUS, null, loSB.toString());
    }

    /** how many of the Excel's remaining words match the employee's (whole word or initial) */
    private static int score(String[] faExcel, String[] faEmp) {
        boolean[] laUsed = new boolean[faEmp.length];
        int lnScore = 0;
        for (String lsTok : faExcel) {
            for (int lnCtr = 0; lnCtr < faEmp.length; lnCtr++) {
                if (laUsed[lnCtr]) continue;
                String lsEmp = faEmp[lnCtr];
                if (lsEmp.equals(lsTok)
                        || (lsTok.length() == 1 && lsEmp.startsWith(lsTok))
                        || (lsEmp.length() == 1 && lsTok.startsWith(lsEmp))) {
                    laUsed[lnCtr] = true;
                    lnScore++;
                    break;
                }
            }
        }
        return lnScore;
    }

    /** explains a NOT_FOUND: what was compared, and employees with the same last name */
    private static String hint(List<Parsed> faReads, List<Candidate> foCandidates) {
        Parsed loRead = faReads.get(0);
        List<String> laSameLast = new ArrayList<>();
        for (Candidate loCand : foCandidates) {
            for (Parsed loR : faReads) {
                if (loR.last.equals(loCand.parsed.last)) {
                    laSameLast.add(loCand.name + " (first name '" + loCand.parsed.first + "')");
                    break;
                }
            }
        }

        String lsLooked = "looked for last name '" + loRead.last + "' + first name '" + loRead.first + "'";
        if (laSameLast.isEmpty()) {
            return lsLooked + "; no active employee of this branch has that last name"
                    + " (may be assigned to another branch, resigned, or the last name is spelled differently)";
        }
        return lsLooked + "; same last name in this branch: " + String.join(" / ", laSameLast);
    }
}
