package com.bento.crm.payroll;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * HR plan step 4: the rules of a weekly timesheet, apart from the database. A week starts on Monday; each day has normal
 * hours and overtime at +25, +50 or +100 % (Code du travail art. 201, the rate chosen by the person who knows when the
 * hours were worked); overtime needs a reason; a day holds at most 24 hours. Overtime is paid in the month of the day it
 * was worked, so a week across two months pays each part in its own month.
 */
public final class TimeRules {

    private TimeRules() {}

    public static final BigDecimal DAY_MAX = new BigDecimal("24");

    /** One day of a timesheet. */
    public record Day(LocalDate date, BigDecimal hours, BigDecimal ot25, BigDecimal ot50, BigDecimal ot100, String reason, String note) {
        public BigDecimal overtime() { return nz(ot25).add(nz(ot50)).add(nz(ot100)); }
        public BigDecimal total() { return nz(hours).add(overtime()); }
        public boolean empty() { return total().signum() == 0 && (note == null || note.isBlank()); }
    }

    /** Overtime hours at each majoration. */
    public record Overtime(BigDecimal h25, BigDecimal h50, BigDecimal h100) {
        public static final Overtime NONE = new Overtime(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        public Overtime plus(Day d) { return new Overtime(h25.add(nz(d.ot25())), h50.add(nz(d.ot50())), h100.add(nz(d.ot100()))); }
        public Overtime plus(Overtime o) { return new Overtime(h25.add(o.h25), h50.add(o.h50), h100.add(o.h100)); }
        public BigDecimal total() { return h25.add(h50).add(h100); }
    }

    /** The Monday of the date's week. */
    public static LocalDate weekStart(LocalDate date) {
        return date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    /** The week's seven days, Monday first. */
    public static List<LocalDate> week(LocalDate monday) {
        List<LocalDate> out = new ArrayList<>(7);
        for (int i = 0; i < 7; i++) out.add(monday.plusDays(i));
        return out;
    }

    /** Refuses a day outside the week, a negative or over-long day, or overtime without a reason. */
    public static void check(LocalDate monday, Day d) {
        if (d.date() == null || d.date().isBefore(monday) || d.date().isAfter(monday.plusDays(6))) {
            throw new IllegalArgumentException("A day is outside the week of " + monday);
        }
        for (BigDecimal v : new BigDecimal[]{d.hours(), d.ot25(), d.ot50(), d.ot100()}) {
            if (v != null && v.signum() < 0) throw new IllegalArgumentException("Hours can't be negative (" + d.date() + ")");
            if (v != null && v.scale() > 2 && v.stripTrailingZeros().scale() > 2) {
                throw new IllegalArgumentException("Hours take two decimals at most (" + d.date() + ")");
            }
        }
        if (d.total().compareTo(DAY_MAX) > 0) throw new IllegalArgumentException("A day holds 24 hours at most (" + d.date() + ")");
        if (d.overtime().signum() > 0 && (d.reason() == null || d.reason().isBlank())) {
            throw new IllegalArgumentException("Give the reason for the overtime of " + d.date());
        }
    }

    /** The overtime of the days that fall in the month. */
    public static Overtime inMonth(Collection<Day> days, YearMonth month) {
        Overtime o = Overtime.NONE;
        for (Day d : days) if (YearMonth.from(d.date()).equals(month)) o = o.plus(d);
        return o;
    }

    /** The months a week touches (one, or two when it crosses a month end). */
    public static List<YearMonth> months(LocalDate monday) {
        YearMonth a = YearMonth.from(monday);
        YearMonth b = YearMonth.from(monday.plusDays(6));
        return a.equals(b) ? List.of(a) : List.of(a, b);
    }

    static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
