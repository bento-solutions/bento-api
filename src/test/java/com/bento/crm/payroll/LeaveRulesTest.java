package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** HR plan step 3: leave days counted, paid leave earned, and the waiting and CNSS days of a sick leave. */
class LeaveRulesTest {

    private static final BigDecimal PER_MONTH = new BigDecimal("1.5");
    private static final BigDecimal SENIORITY = new BigDecimal("1.5");
    private static final BigDecimal MAX = new BigDecimal("30");
    private static final Set<DayOfWeek> MON_SAT = LeaveRules.workingDays("MON,TUE,WED,THU,FRI,SAT");

    @Test
    void workingDaysAreReadAndWrittenInWeekOrder() {
        assertThat(LeaveRules.csv(LeaveRules.workingDays("fri, mon ,TUE"))).isEqualTo("MON,TUE,FRI");
        assertThatThrownBy(() -> LeaveRules.workingDays("MON,XYZ")).hasMessageContaining("Unknown day");
        assertThatThrownBy(() -> LeaveRules.workingDays(" ")).hasMessageContaining("at least one");
    }

    @Test
    void aLeaveCountsWorkingDaysOnlyNotRestDaysHolidaysOrSickDays() {
        LocalDate from = LocalDate.of(2026, 12, 14); // Monday
        LocalDate to = LocalDate.of(2026, 12, 26);   // Saturday; Sunday the 20th is a rest day
        assertThat(LeaveRules.countedDays(from, to, MON_SAT, Set.of())).isEqualTo(12);
        assertThat(LeaveRules.countedDays(from, to, MON_SAT, Set.of(LocalDate.of(2026, 12, 18)))).isEqualTo(11);
        assertThat(LeaveRules.countedDays(from, to, MON_SAT, Set.of(LocalDate.of(2026, 12, 18)), Set.of(LocalDate.of(2026, 12, 15))))
                .isEqualTo(10);
        assertThat(LeaveRules.countedDays(from, to, LeaveRules.workingDays("MON,TUE,WED,THU,FRI"), Set.of())).isEqualTo(10);
    }

    @Test
    void paidLeaveAccruesOneAndAHalfDaysPerCompletedMonth() {
        LocalDate jan1 = LocalDate.of(2026, 1, 1);
        assertThat(LeaveRules.accrued(jan1, LocalDate.of(2026, 12, 31), jan1, PER_MONTH, SENIORITY, 5, MAX)).isEqualByComparingTo("18.00");
        assertThat(LeaveRules.accrued(jan1, LocalDate.of(2026, 12, 30), jan1, PER_MONTH, SENIORITY, 5, MAX)).isEqualByComparingTo("16.50");
        assertThat(LeaveRules.accrued(jan1, LocalDate.of(2025, 12, 31), jan1, PER_MONTH, SENIORITY, 5, MAX)).isEqualByComparingTo("0");
    }

    @Test
    void seniorityAddsOneAndAHalfDaysAYearPerFiveYearsUpToThirtyDays() {
        LocalDate jan1 = LocalDate.of(2026, 1, 1);
        LocalDate dec31 = LocalDate.of(2026, 12, 31);
        // 9 years in January and February (19.5 days a year), 10 years from March (21 days a year).
        assertThat(LeaveRules.accrued(jan1, dec31, LocalDate.of(2016, 3, 1), PER_MONTH, SENIORITY, 5, MAX)).isEqualByComparingTo("20.75");
        assertThat(LeaveRules.annualRight(dec31, LocalDate.of(2016, 3, 1), PER_MONTH, SENIORITY, 5, MAX)).isEqualByComparingTo("21");
        // 46 years would give 31.5 days: capped at 30.
        assertThat(LeaveRules.accrued(jan1, dec31, LocalDate.of(1980, 1, 1), PER_MONTH, SENIORITY, 5, MAX)).isEqualByComparingTo("30.00");
    }

    @Test
    void theRightToLeaveOpensAfterSixMonthsOfService() {
        LocalDate hired = LocalDate.of(2026, 6, 15);
        assertThat(LeaveRules.eligible(hired, LocalDate.of(2026, 12, 14), 6)).isFalse();
        assertThat(LeaveRules.eligible(hired, LocalDate.of(2026, 12, 15), 6)).isTrue();
    }

    @Test
    void theFirstThreeSickDaysAreWaitingDaysAndAnExtensionContinuesTheCount() {
        LocalDate dec1 = LocalDate.of(2026, 12, 1);
        LocalDate dec31 = LocalDate.of(2026, 12, 31);
        LocalDate start = LocalDate.of(2026, 12, 10);
        Map<LocalDate, LeaveRules.SickDay> first = LeaveRules.sickDays(start, start, LocalDate.of(2026, 12, 16), 3, dec1, dec31);
        assertThat(first.values().stream().filter(d -> d == LeaveRules.SickDay.WAITING).count()).isEqualTo(3);
        assertThat(first.values().stream().filter(d -> d == LeaveRules.SickDay.CNSS).count()).isEqualTo(4);
        Map<LocalDate, LeaveRules.SickDay> extension = LeaveRules.sickDays(start, LocalDate.of(2026, 12, 17), LocalDate.of(2026, 12, 20), 3,
                dec1, dec31);
        assertThat(extension.values()).hasSize(4).containsOnly(LeaveRules.SickDay.CNSS);
        // A sickness from 29 November: in December, the 1st is its third (waiting) day, the 2nd and 3rd are paid by the CNSS.
        Map<LocalDate, LeaveRules.SickDay> across = LeaveRules.sickDays(LocalDate.of(2026, 11, 29), LocalDate.of(2026, 11, 29),
                LocalDate.of(2026, 12, 3), 3, dec1, dec31);
        assertThat(across).containsEntry(dec1, LeaveRules.SickDay.WAITING).hasSize(3);
        assertThat(LeaveRules.cnssDeadline(start, 30)).isEqualTo(LocalDate.of(2027, 1, 9));
        assertThat(LeaveRules.overlap(LocalDate.of(2026, 11, 29), LocalDate.of(2026, 12, 3), dec1, dec31)).isEqualTo(3);
    }
}
