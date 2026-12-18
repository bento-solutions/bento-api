package com.bento.crm.payroll;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The leave arithmetic, free of the database so it can be tested on its own.
 *
 * <ul>
 *   <li>A leave day is a working day of the organization that is not a public holiday (Code du travail art. 236).</li>
 *   <li>Paid leave accrues per completed month of service: 1.5 days, plus 1.5 days a year per 5 years of service, at
 *       most 30 days a year (art. 231 and 232). The values come from the payroll parameters.</li>
 *   <li>Sick days: the first ones (3) are the waiting days; the CNSS pays from the next one, every calendar day
 *       (dahir 1-72-184, art. 34). An extension continues the same count.</li>
 * </ul>
 */
public final class LeaveRules {

    private LeaveRules() {}

    public static final List<String> WEEK = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");

    /** "MON,TUE,…" as days of the week; refused when empty or unknown. */
    public static Set<DayOfWeek> workingDays(String csv) {
        Set<DayOfWeek> out = EnumSet.noneOf(DayOfWeek.class);
        for (String part : (csv == null ? "" : csv).split(",")) {
            String p = part.trim().toUpperCase(Locale.ROOT);
            if (p.isEmpty()) continue;
            int i = WEEK.indexOf(p);
            if (i < 0) throw new IllegalArgumentException("Unknown day: " + part.trim());
            out.add(DayOfWeek.of(i + 1));
        }
        if (out.isEmpty()) throw new IllegalArgumentException("Choose at least one working day");
        return out;
    }

    /** The days back as "MON,TUE,…" in week order. */
    public static String csv(Collection<DayOfWeek> days) {
        return String.join(",", days.stream().sorted().map(d -> WEEK.get(d.getValue() - 1)).toList());
    }

    public static boolean counted(LocalDate d, Set<DayOfWeek> working, Set<LocalDate> holidays) {
        return working.contains(d.getDayOfWeek()) && !holidays.contains(d);
    }

    /** Working days from one date to another, both included, not counting the excluded ones (sick days during leave). */
    public static int countedDays(LocalDate from, LocalDate to, Set<DayOfWeek> working, Set<LocalDate> holidays,
                                  Set<LocalDate> excluded) {
        int n = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (counted(d, working, holidays) && (excluded == null || !excluded.contains(d))) n++;
        }
        return n;
    }

    public static int countedDays(LocalDate from, LocalDate to, Set<DayOfWeek> working, Set<LocalDate> holidays) {
        return countedDays(from, to, working, holidays, null);
    }

    /**
     * Paid-leave days earned from {@code from} to {@code asOf}: each completed month of service earns a twelfth of the
     * year's right on its last day, that right being 12 × perMonth plus seniorityDays per full seniorityYears of service
     * (counted from {@code seniorityStart}), at most annualMax.
     */
    public static BigDecimal accrued(LocalDate from, LocalDate asOf, LocalDate seniorityStart, BigDecimal perMonth,
                                     BigDecimal seniorityDays, int seniorityYears, BigDecimal annualMax) {
        BigDecimal total = BigDecimal.ZERO;
        if (from == null || asOf == null || asOf.isBefore(from)) return total.setScale(2);
        BigDecimal twelve = BigDecimal.valueOf(12);
        for (int k = 1; ; k++) {
            LocalDate monthEnd = from.plusMonths(k).minusDays(1);
            if (monthEnd.isAfter(asOf)) break;
            total = total.add(monthly(monthEnd, seniorityStart, perMonth, seniorityDays, seniorityYears, annualMax, twelve));
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * The end of the accrual month that contains {@code day} (months run from {@code from}): accruing to it counts a
     * started month as a full one (art. 251).
     */
    public static LocalDate startedPeriodEnd(LocalDate from, LocalDate day) {
        if (day.isBefore(from)) return day;
        for (int k = 1; ; k++) {
            LocalDate end = from.plusMonths(k).minusDays(1);
            if (!end.isBefore(day)) return end;
        }
    }

    /** The year's right on a date: 12 × perMonth plus the seniority days, at most annualMax. */
    public static BigDecimal annualRight(LocalDate on, LocalDate seniorityStart, BigDecimal perMonth, BigDecimal seniorityDays,
                                         int seniorityYears, BigDecimal annualMax) {
        BigDecimal year = perMonth.multiply(BigDecimal.valueOf(12));
        if (seniorityStart != null && seniorityYears > 0 && !on.isBefore(seniorityStart)) {
            long periods = ChronoUnit.YEARS.between(seniorityStart, on) / seniorityYears;
            year = year.add(seniorityDays.multiply(BigDecimal.valueOf(periods)));
        }
        return annualMax == null ? year : year.min(annualMax);
    }

    private static BigDecimal monthly(LocalDate on, LocalDate seniorityStart, BigDecimal perMonth, BigDecimal seniorityDays,
                                      int seniorityYears, BigDecimal annualMax, BigDecimal twelve) {
        return annualRight(on, seniorityStart, perMonth, seniorityDays, seniorityYears, annualMax).divide(twelve, 6, RoundingMode.HALF_UP);
    }

    /** Whether the right to leave is open on a date: months of continuous service since the hire date. */
    public static boolean eligible(LocalDate hireDate, LocalDate on, int months) {
        return hireDate != null && !on.isBefore(hireDate.plusMonths(months));
    }

    /** A sick day: whether it is a waiting day (before the CNSS pays). */
    public enum SickDay { WAITING, CNSS }

    /**
     * Each day of a sick leave from {@code from} to {@code to}, kept within the window, by kind: the first
     * {@code waitingDays} days of the sickness (counted from {@code sicknessStart}, the first leave of the chain) are
     * waiting days, the next ones are paid by the CNSS.
     */
    public static Map<LocalDate, SickDay> sickDays(LocalDate sicknessStart, LocalDate from, LocalDate to, int waitingDays,
                                                   LocalDate windowFrom, LocalDate windowTo) {
        Map<LocalDate, SickDay> out = new LinkedHashMap<>();
        LocalDate a = from.isBefore(windowFrom) ? windowFrom : from;
        LocalDate b = to.isAfter(windowTo) ? windowTo : to;
        for (LocalDate d = a; !d.isAfter(b); d = d.plusDays(1)) {
            long index = ChronoUnit.DAYS.between(sicknessStart, d) + 1;
            out.put(d, index <= waitingDays ? SickDay.WAITING : SickDay.CNSS);
        }
        return out;
    }

    /** The date by which the work-stoppage notice must reach the CNSS. */
    public static LocalDate cnssDeadline(LocalDate sicknessStart, int noticeDays) {
        return sicknessStart.plusDays(noticeDays);
    }

    /** Calendar days between two dates, both included, within a window. */
    public static int overlap(LocalDate from, LocalDate to, LocalDate windowFrom, LocalDate windowTo) {
        LocalDate a = from.isBefore(windowFrom) ? windowFrom : from;
        LocalDate b = to.isAfter(windowTo) ? windowTo : to;
        return a.isAfter(b) ? 0 : (int) ChronoUnit.DAYS.between(a, b) + 1;
    }
}
