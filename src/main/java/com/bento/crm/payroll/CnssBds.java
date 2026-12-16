package com.bento.crm.payroll;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;

/**
 * The CNSS e-BDS file exchange (DAMANCOM), as the cahier des charges "e-BDS : déclaration des salaires en mode échange
 * de fichiers", version 2 (février 2006, changes up to v1.5), describes it. Pure: no database.
 * <ul>
 *   <li>Préétabli sent by the CNSS: AFFEBDS_[affilié]_[période], records A00 to A03.</li>
 *   <li>BDS sent back: DS_[affilié 7]_[MMAAAA], records B00 to B06; B00 and B01 repeat A00 and A01.</li>
 *   <li>Every record is 260 ASCII characters ended by a line feed (code 10). Amounts in centimes.</li>
 * </ul>
 * [À VÉRIFIER] The cahier does not state how numeric fields are padded; they are written right-aligned with zeros,
 * as its "empty B04" rule writes zeros in numeric fields. Alphanumeric fields are left-aligned with spaces.
 */
public final class CnssBds {

    private CnssBds() {}

    public static final int RECORD = 260;
    /** Situations a line may carry and their rank in the control sum (cahier, règle x). IT and IL are not offered. */
    public static final Map<String, Integer> SITUATIONS = Map.of("SO", 1, "DE", 2, "AT", 5, "CS", 6, "MS", 7, "MP", 8);
    /** Ranks the cahier lists that the current DAMANCOM pages no longer show (they show MT and ML): never written. */
    static final Map<String, Integer> OLD_RANKS = Map.of("IT", 3, "IL", 4);

    // ── Préétabli ──

    public record Insured(String number, String name, int children, long afToPay, long afToDeduct, long afNet) {}

    /** A00 and A01 as received (the BDS repeats them), and the A02 insured. */
    public record Preetabli(String affiliate, String period, String transferId, String a00, String a01, List<Insured> insured) {}

    /** Reads a préétabli; refuses anything that is not one (wrong record length, missing record types). */
    public static Preetabli read(byte[] content) {
        String text = new String(content, StandardCharsets.ISO_8859_1);
        String a00 = null, a01 = null;
        List<Insured> insured = new ArrayList<>();
        int n = 0;
        for (String raw : text.split("\n", -1)) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.isBlank()) continue;
            n++;
            if (line.length() != RECORD) {
                throw new IllegalArgumentException("Line " + n + " of the préétabli has " + line.length() + " characters instead of " + RECORD);
            }
            switch (line.substring(0, 3)) {
                case "A00" -> a00 = line;
                case "A01" -> a01 = line;
                case "A02" -> insured.add(new Insured(line.substring(16, 25), line.substring(25, 85).trim(), num(line, 85, 87),
                        num(line, 87, 93), num(line, 93, 99), num(line, 99, 105)));
                case "A03" -> { }
                default -> throw new IllegalArgumentException("Line " + n + " of the préétabli has an unknown record type: "
                        + line.substring(0, 3));
            }
        }
        if (a00 == null || a01 == null) throw new IllegalArgumentException("This is not a CNSS préétabli: records A00 and A01 are missing");
        String affiliate = a01.substring(3, 10);
        String period = a01.substring(10, 16);
        return new Preetabli(affiliate, period.substring(0, 4) + "-" + period.substring(4, 6), a00.substring(3, 17), a00, a01, insured);
    }

    private static int num(String line, int from, int to) {
        String s = line.substring(from, to).trim();
        if (s.isEmpty()) return 0;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("A number of the préétabli is not one: '" + s + "'");
        }
    }

    // ── BDS ──

    /** A line of the declaration. Money in MAD; written in centimes. insuredNumber null for an entrant known only by CIN. */
    public record Line(boolean entrant, String insuredNumber, String cin, String name, int children, BigDecimal afToPay,
                       BigDecimal afToDeduct, BigDecimal afNet, BigDecimal afToReturn, int days, BigDecimal salaryReal,
                       BigDecimal salaryCapped, String situation) {}

    /** DS_[affilié]_[MMAAAA]: the name the DAMANCOM portal checks (^DS_[0-9]{7}_[0-9]{6}$). */
    public static String fileName(String affiliate, String period) {
        return "DS_" + affiliate + "_" + period.substring(5, 7) + period.substring(0, 4) + ".txt";
    }

    /** The main BDS of the month, from its préétabli and its lines. */
    public static byte[] write(Preetabli pre, List<Line> lines) {
        String aff = pre.affiliate();
        String per = pre.period().replace("-", "");
        StringBuilder out = new StringBuilder();
        record("B00" + pre.a00().substring(3, 17) + "B0" + pre.a00().substring(19), out);
        record("B01" + pre.a01().substring(3), out);

        long count = 0, children = 0, afPay = 0, afDeduct = 0, afNet = 0, imma = 0, afReturn = 0, days = 0, real = 0, capped = 0, ctr = 0;
        for (Line l : lines) {
            if (l.entrant()) continue;
            long number = Long.parseLong(l.insuredNumber());
            long ret = cents(l.afToReturn()), r = cents(l.salaryReal()), c = cents(l.salaryCapped());
            long sum = number + ret + l.days() + r + c + rank(l.situation());
            record("B02" + n(aff, 7) + n(per, 6) + n(l.insuredNumber(), 9) + a(l.name(), 60) + n(l.children(), 2)
                    + n(cents(l.afToPay()), 6) + n(cents(l.afToDeduct()), 6) + n(cents(l.afNet()), 6) + n(ret, 6) + n(l.days(), 2)
                    + n(r, 13) + n(c, 9) + a(l.situation(), 2) + n(sum, 19) + a("", 104), out);
            count++; children += l.children(); afPay += cents(l.afToPay()); afDeduct += cents(l.afToDeduct()); afNet += cents(l.afNet());
            imma += number; afReturn += ret; days += l.days(); real += r; capped += c; ctr += sum;
        }
        record("B03" + n(aff, 7) + n(per, 6) + n(count, 6) + n(children, 6) + n(afPay, 12) + n(afDeduct, 12) + n(afNet, 12) + n(imma, 15)
                + n(afReturn, 12) + n(days, 6) + n(real, 15) + n(capped, 13) + n(ctr, 19) + a("", 116), out);

        long eCount = 0, eImma = 0, eDays = 0, eReal = 0, eCapped = 0, eCtr = 0;
        for (Line l : lines) {
            if (!l.entrant()) continue;
            long number = l.insuredNumber() == null || l.insuredNumber().isBlank() ? 0 : Long.parseLong(l.insuredNumber());
            long r = cents(l.salaryReal()), c = cents(l.salaryCapped());
            long sum = number + l.days() + r + c;
            record("B04" + n(aff, 7) + n(per, 6) + n(number, 9) + a(l.name(), 60) + a(l.cin(), 8) + n(l.days(), 2) + n(r, 13) + n(c, 9)
                    + n(sum, 19) + a("", 124), out);
            eCount++; eImma += number; eDays += l.days(); eReal += r; eCapped += c; eCtr += sum;
        }
        if (eCount == 0) {
            // No entrant: one B04 with 9 spaces as insured number, zeros in the numbers, spaces in the text (v1.4).
            record("B04" + n(aff, 7) + n(per, 6) + a("", 9) + a("", 60) + a("", 8) + n(0, 2) + n(0, 13) + n(0, 9) + n(0, 19) + a("", 124), out);
        }
        record("B05" + n(aff, 7) + n(per, 6) + n(eCount, 6) + n(eImma, 15) + n(eDays, 6) + n(eReal, 15) + n(eCapped, 13) + n(eCtr, 19)
                + a("", 170), out);
        record("B06" + n(aff, 7) + n(per, 6) + n(count + eCount, 6) + n(imma + eImma, 15) + n(days + eDays, 6) + n(real + eReal, 15)
                + n(capped + eCapped, 13) + n(ctr + eCtr, 19) + a("", 170), out);
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static void record(String r, StringBuilder out) {
        if (r.length() != RECORD) throw new IllegalStateException("A " + r.substring(0, 3) + " record has " + r.length() + " characters");
        out.append(r).append('\n');
    }

    static int rank(String situation) {
        if (situation == null || situation.isBlank()) return 0;
        Integer r = SITUATIONS.get(situation);
        if (r == null) throw new IllegalArgumentException("Unknown CNSS situation: " + situation);
        return r;
    }

    static long cents(BigDecimal v) {
        return v == null ? 0 : v.setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact();
    }

    /** A numeric field: right-aligned zeros; refuses a value too long for it rather than cutting it. */
    static String n(Object value, int width) {
        String s = String.valueOf(value);
        if (!s.matches("[0-9]*")) throw new IllegalArgumentException("Not a number for the CNSS file: " + s);
        if (s.length() > width) throw new IllegalArgumentException("The value " + s + " does not fit in " + width + " digits");
        return "0".repeat(width - s.length()) + s;
    }

    /** A text field: ASCII capitals, digits and spaces only (the cahier's accepted characters), left-aligned, cut to width. */
    static String a(String value, int width) {
        String s = ascii(value);
        if (s.length() > width) s = s.substring(0, width);
        return s + " ".repeat(width - s.length());
    }

    public static String ascii(String value) {
        if (value == null) return "";
        String s = Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toUpperCase(Locale.ROOT);
        return s.replaceAll("[^A-Z0-9 ]", " ").replaceAll(" +", " ").trim();
    }

    // ── Check digits (cahier, §"Contrôle des clés") ──

    /** The 7-digit affiliate number: C7 = 10 − units digit of ((C2+C4+C6)×2 + C1+C3+C5), 0 when that is 10. */
    public static boolean validAffiliate(String s) {
        if (s == null || !s.matches("[0-9]{7}")) return false;
        int[] c = digits(s);
        int k = (10 - ((c[1] + c[3] + c[5]) * 2 + c[0] + c[2] + c[4]) % 10) % 10;
        return k == c[6];
    }

    /** The 9-digit insured number: starts with 1; C9 = 10 − units digit of ((C2+C4+C6+C8)×2 + C3+C5+C7), 0 when 10. */
    public static boolean validInsured(String s) {
        if (s == null || !s.matches("1[0-9]{8}")) return false;
        int[] c = digits(s);
        int k = (10 - ((c[1] + c[3] + c[5] + c[7]) * 2 + c[2] + c[4] + c[6]) % 10) % 10;
        return k == c[8];
    }

    private static int[] digits(String s) {
        int[] out = new int[s.length()];
        for (int i = 0; i < s.length(); i++) out[i] = s.charAt(i) - '0';
        return out;
    }
}
