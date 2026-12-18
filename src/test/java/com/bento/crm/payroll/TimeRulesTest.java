package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TimeRulesTest {

    private static TimeRules.Day day(String date, String hours, String ot25, String ot50, String ot100, String reason) {
        return new TimeRules.Day(LocalDate.parse(date), new BigDecimal(hours), new BigDecimal(ot25), new BigDecimal(ot50), new BigDecimal(ot100),
                reason, null);
    }

    @Test
    void aWeekStartsOnMonday() {
        assertThat(TimeRules.weekStart(LocalDate.parse("2026-12-13"))).isEqualTo(LocalDate.parse("2026-12-07")); // Sunday
        assertThat(TimeRules.weekStart(LocalDate.parse("2026-12-07"))).isEqualTo(LocalDate.parse("2026-12-07"));
        assertThat(TimeRules.week(LocalDate.parse("2026-12-07"))).hasSize(7).last().isEqualTo(LocalDate.parse("2026-12-13"));
    }

    @Test
    void aDayIsCheckedBeforeItIsSaved() {
        LocalDate monday = LocalDate.parse("2026-12-07");
        TimeRules.check(monday, day("2026-12-08", "8", "2", "0", "0", "Inventaire"));
        assertThatThrownBy(() -> TimeRules.check(monday, day("2026-12-08", "8", "2", "0", "0", " "))).hasMessageContaining("reason");
        assertThatThrownBy(() -> TimeRules.check(monday, day("2026-12-08", "20", "3", "1", "1", "x"))).hasMessageContaining("24 hours");
        assertThatThrownBy(() -> TimeRules.check(monday, day("2026-12-14", "8", "0", "0", "0", null))).hasMessageContaining("outside");
        assertThatThrownBy(() -> TimeRules.check(monday, day("2026-12-08", "-1", "0", "0", "0", null))).hasMessageContaining("negative");
        assertThatThrownBy(() -> TimeRules.check(monday, day("2026-12-08", "7.125", "0", "0", "0", null))).hasMessageContaining("two decimals");
    }

    @Test
    void overtimeIsPaidInTheMonthOfTheDay() {
        List<TimeRules.Day> days = List.of(day("2026-11-30", "8", "1", "0", "0", "a"), day("2026-12-01", "8", "0", "1.5", "0", "b"),
                day("2026-12-06", "0", "0", "0", "3", "c"));
        TimeRules.Overtime dec = TimeRules.inMonth(days, YearMonth.of(2026, 12));
        assertThat(dec.h25()).isEqualByComparingTo("0");
        assertThat(dec.h50()).isEqualByComparingTo("1.5");
        assertThat(dec.h100()).isEqualByComparingTo("3");
        assertThat(TimeRules.inMonth(days, YearMonth.of(2026, 11)).total()).isEqualByComparingTo("1");
        assertThat(TimeRules.months(LocalDate.parse("2026-11-30"))).containsExactly(YearMonth.of(2026, 11), YearMonth.of(2026, 12));
        assertThat(TimeRules.months(LocalDate.parse("2026-12-07"))).containsExactly(YearMonth.of(2026, 12));
    }
}
