package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** HR plan step 2: the promotion date, raises, bracket position and the salary a month's payroll reads. */
class HrRulesTest {

    private static final HrDtos.Bracket CJ = new HrDtos.Bracket(null, LocalDate.of(2026, 1, 1), new BigDecimal("9000"),
            new BigDecimal("11000"), new BigDecimal("13000"));

    @Test
    void aPromotionAppliesOnTheFirstOfTheFollowingMonth() {
        assertThat(HrService.promotionDate(LocalDate.of(2026, 3, 14))).isEqualTo(LocalDate.of(2026, 4, 1));
        assertThat(HrService.promotionDate(LocalDate.of(2026, 12, 31))).isEqualTo(LocalDate.of(2027, 1, 1));
        assertThat(HrService.promotionDate(LocalDate.of(2026, 5, 1))).isEqualTo(LocalDate.of(2026, 6, 1));
    }

    @Test
    void raisesAreAnAmountOrAPercentage() {
        assertThat(HrService.raised(new BigDecimal("8000"), "PERCENT", new BigDecimal("0.08"))).isEqualByComparingTo("8640.00");
        assertThat(HrService.raised(new BigDecimal("8000"), "AMOUNT", new BigDecimal("1500"))).isEqualByComparingTo("9500.00");
        assertThat(HrService.raised(new BigDecimal("7333.33"), "PERCENT", new BigDecimal("0.05"))).isEqualByComparingTo("7700.00");
    }

    @Test
    void thePositionInTheBracketGoesFromZeroAtTheMinimumToHundredAtTheMaximum() {
        assertThat(HrService.position(new BigDecimal("12000"), CJ)).isEqualByComparingTo("75.0");
        assertThat(HrService.position(new BigDecimal("9000"), CJ)).isEqualByComparingTo("0");
        assertThat(HrService.position(new BigDecimal("8000"), CJ)).isEqualByComparingTo("-25.0");
        assertThat(HrService.position(new BigDecimal("8000"), null)).isNull();
        assertThat(HrService.bracketStatus(new BigDecimal("8999.99"), CJ)).isEqualTo("BELOW");
        assertThat(HrService.bracketStatus(new BigDecimal("13000"), CJ)).isEqualTo("INSIDE");
        assertThat(HrService.bracketStatus(new BigDecimal("13000.01"), CJ)).isEqualTo("ABOVE");
        assertThat(HrService.bracketStatus(new BigDecimal("13000.01"), null)).isEqualTo("NO_BRACKET");
    }

    @Test
    void theBracketInForceIsTheLatestFromItsDate() {
        HrDtos.Bracket y2027 = new HrDtos.Bracket(null, LocalDate.of(2027, 1, 1), new BigDecimal("9500"), new BigDecimal("11500"),
                new BigDecimal("13500"));
        List<HrDtos.Bracket> newestFirst = List.of(y2027, CJ);
        assertThat(HrService.bracketAt(newestFirst, LocalDate.of(2026, 12, 31))).isSameAs(CJ);
        assertThat(HrService.bracketAt(newestFirst, LocalDate.of(2027, 1, 1))).isSameAs(y2027);
        assertThat(HrService.bracketAt(newestFirst, LocalDate.of(2025, 6, 1))).isNull();
    }

    @Test
    void aMonthsPayrollReadsTheSalaryInForceAtItsEnd() {
        UUID cj = UUID.randomUUID(), cc = UUID.randomUUID();
        LocalDate dec = LocalDate.of(2026, 12, 31), jan = LocalDate.of(2027, 1, 31);
        // Applied on 1 January: December is recalculated with the salary before.
        List<HrService.Change> applied = List.of(new HrService.Change(LocalDate.of(2027, 1, 1), "APPLIED", cj, cc,
                new BigDecimal("12000"), new BigDecimal("14000")));
        assertThat(HrService.at(cc, new BigDecimal("14000"), applied, dec)).containsExactly(cj, new BigDecimal("12000"));
        assertThat(HrService.at(cc, new BigDecimal("14000"), applied, jan)).containsExactly(cc, new BigDecimal("14000"));
        // Still planned (January calculated before the 1st): its new salary.
        List<HrService.Change> planned = List.of(new HrService.Change(LocalDate.of(2027, 1, 1), "PLANNED", cj, cc,
                new BigDecimal("12000"), new BigDecimal("14000")));
        assertThat(HrService.at(cj, new BigDecimal("12000"), planned, jan)).containsExactly(cc, new BigDecimal("14000"));
        assertThat(HrService.at(cj, new BigDecimal("12000"), planned, dec)).containsExactly(cj, new BigDecimal("12000"));
        // Cancelled promotions and the hire line change nothing.
        List<HrService.Change> other = List.of(
                new HrService.Change(LocalDate.of(2027, 1, 1), "CANCELLED", cj, cc, new BigDecimal("12000"), new BigDecimal("14000")),
                new HrService.Change(LocalDate.of(2025, 1, 1), "APPLIED", null, cj, null, new BigDecimal("12000")));
        assertThat(HrService.at(cj, new BigDecimal("12000"), other, dec)).containsExactly(cj, new BigDecimal("12000"));
        // Two later changes: the earliest one's "before" is what the month had.
        List<HrService.Change> two = List.of(
                new HrService.Change(LocalDate.of(2027, 3, 1), "APPLIED", cc, cc, new BigDecimal("14000"), new BigDecimal("15000")),
                new HrService.Change(LocalDate.of(2027, 1, 1), "APPLIED", cj, cc, new BigDecimal("12000"), new BigDecimal("14000")));
        assertThat(HrService.at(cc, new BigDecimal("15000"), two, dec)).containsExactly(cj, new BigDecimal("12000"));
        assertThat(HrService.at(cc, new BigDecimal("15000"), two, LocalDate.of(2027, 2, 28))).containsExactly(cc, new BigDecimal("14000"));
    }

    @Test
    void monthsInGradeCountWholeMonths() {
        assertThat(HrService.monthsBetween(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1))).isEqualTo(12);
        assertThat(HrService.monthsBetween(LocalDate.of(2026, 10, 1), LocalDate.of(2027, 1, 1))).isEqualTo(3);
        assertThat(HrService.monthsBetween(LocalDate.of(2027, 1, 1), LocalDate.of(2026, 10, 1))).isZero();
    }
}
