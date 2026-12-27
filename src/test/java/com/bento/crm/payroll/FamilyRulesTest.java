package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What the family records mean for the income tax, the insurance and the family allowance information. */
class FamilyRulesTest {

    private static final YearMonth JUNE = YearMonth.of(2026, 6);
    private static final LocalDate TODAY = LocalDate.of(2026, 6, 15);
    private static final Integer LIMIT = 27;

    private static LocalDate d(String iso) {
        return LocalDate.parse(iso);
    }

    private static FamilyDtos.Record spouse(Boolean cover, FamilyDtos.Marriage... marriages) {
        return new FamilyDtos.Record(UUID.randomUUID(), "SPOUSE", "Conjoint", null, null, null, true, List.of(marriages), null, cover, null,
                false, null, null, null, false);
    }

    private static FamilyDtos.Record child(String birth, boolean atCharge, boolean disabled, String approved, UUID parent, String custody,
                                           String decided, boolean isFinal) {
        return new FamilyDtos.Record(UUID.randomUUID(), "CHILD", "Enfant", null, d(birth), null, atCharge, List.of(), null, null, parent,
                disabled, approved == null ? null : d(approved), custody, decided == null ? null : d(decided), isFinal);
    }

    private static FamilyDtos.Record child(String birth) {
        return child(birth, true, false, null, null, null, null, false);
    }

    private static FamilyDtos.Marriage married(String from) {
        return new FamilyDtos.Marriage(d(from), null, null);
    }

    private static FamilyDtos.Marriage ended(String from, String to, String reason) {
        return new FamilyDtos.Marriage(d(from), d(to), reason);
    }

    private static Map<YearMonth, FamilyRules.Figures> figures(Integer age, Boolean life, String amount) {
        Map<YearMonth, FamilyRules.Figures> m = new HashMap<>();
        for (YearMonth y = YearMonth.of(2025, 1); !y.isAfter(JUNE); y = y.plusMonths(1)) {
            m.put(y, new FamilyRules.Figures(age, life, amount == null ? null : new BigDecimal(amount)));
        }
        return m;
    }

    // ── Income tax ──

    @Test
    void dependantsAreTheSpouseAndTheChildrenAtCharge() {
        FamilyDtos.Record mother = new FamilyDtos.Record(UUID.randomUUID(), "OTHER", "Mère", null, null, null, false, List.of(), null, null,
                null, false, null, null, null, false);
        List<FamilyDtos.Record> family = List.of(spouse(null, married("2015-05-01")), child("2017-01-01"), child("2019-01-01"),
                child("2005-01-01", false, false, null, null, null, null, false), mother);
        assertThat(FamilyRules.counted(family, JUNE, LIMIT)).isEqualTo(3);
        assertThat(FamilyRules.situation(family, JUNE, TODAY, LIMIT)).isEqualTo(new FamilyRules.Situation(3, "MARRIED"));
        assertThat(FamilyRules.tax(family.get(3), JUNE, LIMIT).reason()).isEqualTo("NOT_AT_CHARGE");
        assertThat(FamilyRules.tax(mother, JUNE, LIMIT).reason()).isEqualTo("NOT_COVERED");
    }

    @Test
    void aChangeCountsFromTheMonthAfterIt() {
        FamilyDtos.Record newborn = child("2026-06-02");
        assertThat(FamilyRules.tax(newborn, JUNE, LIMIT).reason()).isEqualTo("NEXT_MONTH");
        assertThat(FamilyRules.tax(newborn, JUNE.plusMonths(1), LIMIT).counted()).isTrue();
        FamilyDtos.Record justMarried = spouse(null, married("2026-06-01"));
        assertThat(FamilyRules.tax(justMarried, JUNE, LIMIT).reason()).isEqualTo("NEXT_MONTH");
        assertThat(FamilyRules.tax(justMarried, JUNE.plusMonths(1), LIMIT).counted()).isTrue();
        FamilyDtos.Record divorced = spouse(null, ended("2015-05-01", "2026-06-10", "DIVORCE"));
        assertThat(FamilyRules.tax(divorced, JUNE, LIMIT).counted()).isTrue();
        assertThat(FamilyRules.tax(divorced, JUNE.plusMonths(1), LIMIT).reason()).isEqualTo("MARRIAGE_ENDED");
    }

    @Test
    void theAgeLimitStopsAChildExceptADisabledOne() {
        FamilyDtos.Record child = child("1999-06-10");
        assertThat(FamilyRules.tax(child, JUNE, LIMIT).counted()).as("27 on 10 June: June still counts").isTrue();
        assertThat(FamilyRules.tax(child, JUNE.plusMonths(1), LIMIT).reason()).isEqualTo("AGE_LIMIT");
        FamilyDtos.Record disabled = child("1990-01-01", true, true, null, null, null, null, false);
        assertThat(FamilyRules.tax(disabled, JUNE, LIMIT).counted()).isTrue();
    }

    @Test
    void withoutARecordOrALimitTheTypedNumberStays() {
        assertThat(FamilyRules.situation(List.of(), JUNE, TODAY, LIMIT)).isEqualTo(FamilyRules.Situation.TYPED);
        List<FamilyDtos.Record> family = List.of(spouse(null, married("2015-05-01")), child("2017-01-01"));
        assertThat(FamilyRules.situation(family, JUNE, TODAY, null)).isEqualTo(new FamilyRules.Situation(null, "MARRIED"));
        assertThat(FamilyRules.situation(List.of(child("2017-01-01")), JUNE, TODAY, LIMIT)).isEqualTo(new FamilyRules.Situation(1, null));
    }

    @Test
    void noMoreThanSixDependants() {
        List<FamilyDtos.Record> family = java.util.stream.IntStream.range(0, 8).mapToObj(i -> child("201" + i + "-01-01")).toList();
        assertThat(FamilyRules.counted(family, JUNE, LIMIT)).isEqualTo(8);
        assertThat(FamilyRules.situation(family, JUNE, TODAY, LIMIT).dependents()).isEqualTo(6);
    }

    @Test
    void theMaritalStatusFollowsTheMarriages() {
        FamilyDtos.Record first = spouse(null, ended("2005-01-01", "2010-01-01", "DIVORCE"));
        assertThat(FamilyRules.maritalStatus(List.of(first), TODAY)).isEqualTo("DIVORCED");
        FamilyDtos.Record second = spouse(null, ended("2011-01-01", "2020-01-01", "DEATH"));
        assertThat(FamilyRules.maritalStatus(List.of(first, second), TODAY)).isEqualTo("WIDOWED");
        FamilyDtos.Record third = spouse(null, married("2021-01-01"));
        assertThat(FamilyRules.maritalStatus(List.of(first, second, third), TODAY)).isEqualTo("MARRIED");
        assertThat(FamilyRules.maritalStatus(List.of(third), d("2020-12-31"))).isNull();
        FamilyDtos.Record again = spouse(null, ended("2005-01-01", "2010-01-01", "DIVORCE"), married("2012-01-01"));
        assertThat(FamilyRules.maritalStatus(List.of(again), TODAY)).as("the same couple again").isEqualTo("MARRIED");
        assertThat(FamilyRules.divorcedOn(again, TODAY)).isNull();
    }

    @Test
    void aSpouseCoveredElsewhereIsNotDeclaredOnTheInsurance() {
        assertThat(FamilyRules.insurance(spouse(true, married("2015-01-01")), TODAY)).isEqualTo("COVERED_ELSEWHERE");
        assertThat(FamilyRules.insurance(spouse(false, married("2015-01-01")), TODAY)).isEqualTo("DECLARE");
        assertThat(FamilyRules.insurance(spouse(null, married("2015-01-01")), TODAY)).isEqualTo("TO_CHECK");
        assertThat(FamilyRules.insurance(spouse(false, ended("2015-01-01", "2020-01-01", "DIVORCE")), TODAY)).isNull();
    }

    // ── Family allowance ──

    @Test
    void theAllowanceStopsAtTheLimitAndGoesOnForAnApprovedDisabledChild() {
        var f = figures(21, true, "300");
        FamilyDtos.Allowance a = FamilyRules.allowance(child("2005-06-10"), null, TODAY, f);
        assertThat(a.status()).as("the month of the birthday still counts").isEqualTo("ELIGIBLE");
        assertThat(a.payee()).isEqualTo("EMPLOYEE");
        assertThat(a.endsOn()).isEqualTo(d("2026-06-10"));
        assertThat(FamilyRules.allowance(child("2005-05-31"), null, TODAY, f).status()).isEqualTo("STOPPED");
        FamilyDtos.Record approved = child("1990-01-01", true, true, "2000-01-01", null, null, null, false);
        assertThat(FamilyRules.allowance(approved, null, TODAY, f)).matches(x -> x.status().equals("ELIGIBLE") && x.forLife() && x.endsOn() == null);
        FamilyDtos.Record notApproved = child("1990-01-01", true, true, null, null, null, null, false);
        assertThat(FamilyRules.allowance(notApproved, null, TODAY, f).status()).isEqualTo("STOPPED");
    }

    @Test
    void withoutConfirmedFiguresNothingIsInvented() {
        FamilyDtos.Allowance a = FamilyRules.allowance(child("2015-01-01"), null, TODAY, figures(null, null, null));
        assertThat(a.status()).isEqualTo("TO_CONFIRM");
        assertThat(a.monthly()).isNull();
        FamilyDtos.Record approved = child("1990-01-01", true, true, "2000-01-01", null, null, null, false);
        assertThat(FamilyRules.allowance(approved, null, TODAY, figures(21, null, "300")).status()).isEqualTo("TO_CONFIRM");
        assertThat(FamilyRules.allowance(approved, null, TODAY, figures(21, false, "300")).status()).isEqualTo("STOPPED");
        FamilyDtos.Record ex = spouse(null, ended("2010-01-01", "2026-02-20", "DIVORCE"));
        FamilyDtos.Allowance held = FamilyRules.allowance(child("2015-01-01"), ex, TODAY, figures(null, null, null));
        assertThat(held.status()).isEqualTo("HELD");
        assertThat(held.heldMonths()).isEqualTo(5);
        assertThat(held.heldAmount()).isNull();
    }

    @Test
    void afterADivorceItAccumulatesUntilTheFinalCustodyDecision() {
        var f = figures(21, true, "300");
        FamilyDtos.Record ex = spouse(null, ended("2010-01-01", "2026-02-20", "DIVORCE"));
        FamilyDtos.Allowance none = FamilyRules.allowance(child("2015-01-01"), ex, TODAY, f);
        assertThat(none.status()).isEqualTo("HELD");
        assertThat(none.payee()).isNull();
        assertThat(none.heldSince()).isEqualTo(d("2026-02-20"));
        assertThat(none.heldAmount()).as("February to June").isEqualByComparingTo("1500");

        FamilyDtos.Record provisional = child("2015-01-01", true, false, null, null, "OTHER_PARENT", "2026-04-10", false);
        assertThat(FamilyRules.allowance(provisional, ex, TODAY, f).status()).as("a provisional decision releases nothing").isEqualTo("HELD");

        FamilyDtos.Record decided = child("2015-01-01", true, false, null, null, "OTHER_PARENT", "2026-05-10", true);
        FamilyDtos.Allowance paid = FamilyRules.allowance(decided, ex, TODAY, f);
        assertThat(paid.status()).isEqualTo("ELIGIBLE");
        assertThat(paid.payee()).isEqualTo("OTHER_PARENT");
        assertThat(paid.released()).isTrue();
        assertThat(paid.heldMonths()).as("February to April; May is paid normally").isEqualTo(3);
        assertThat(paid.heldAmount()).isEqualByComparingTo("900");
    }

    @Test
    void theAccumulationSkipsTheMonthsAfterTheAgeLimitAndADeathHoldsNothing() {
        var f = figures(21, true, "300");
        FamilyDtos.Record ex = spouse(null, ended("2004-01-01", "2026-02-20", "DIVORCE"));
        FamilyDtos.Allowance a = FamilyRules.allowance(child("2005-03-10"), ex, TODAY, f);
        assertThat(a.status()).isEqualTo("HELD");
        assertThat(a.heldMonths()).as("February and March").isEqualTo(2);
        FamilyDtos.Record late = spouse(null, ended("2010-01-01", "2026-02-20", "DEATH"));
        assertThat(FamilyRules.allowance(child("2015-01-01"), late, TODAY, f)).matches(x -> x.status().equals("ELIGIBLE") && x.heldMonths() == 0);
    }

    @Test
    void theLastYearWrittenOnACvIsTheYearObtained() {
        assertThat(QualificationService.lastYear("2016 - 2019")).isEqualTo(2019);
        assertThat(QualificationService.lastYear("juin 2018")).isEqualTo(2018);
        assertThat(QualificationService.lastYear("en cours")).isNull();
        assertThat(QualificationService.lastYear("120195")).isNull();
        assertThat(QualificationService.lastYear(null)).isNull();
    }
}
