package com.bento.crm.payroll;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * What an employee's family records mean, kept pure for the tests.
 * <ul>
 *   <li>Income tax (CGI art. 74-II): the spouse and the children at charge, up to an age limit that a disabled child does
 *       not have. A change counts from the month after it, so a month looks at the family as it was the day before it.</li>
 *   <li>CNSS family allowance: information only, the payroll never pays it.</li>
 * </ul>
 */
final class FamilyRules {

    private FamilyRules() {}

    /** The figures of one month; null: not confirmed yet. */
    record Figures(Integer allowanceAge, Boolean disabledForLife, BigDecimal perChild) {
        static final Figures NONE = new Figures(null, null, null);
    }

    /** What the records replace on the employee; null: the typed value stays. */
    record Situation(Integer dependents, String maritalStatus) {
        static final Situation TYPED = new Situation(null, null);
    }

    // ── Marriages ──

    static boolean marriedOn(FamilyDtos.Record spouse, LocalDate day) {
        return spouse.marriages().stream().anyMatch(m -> !m.startedOn().isAfter(day) && (m.endedOn() == null || m.endedOn().isAfter(day)));
    }

    /** The employee's status on a day, or null when no marriage had begun: the typed status then stays. */
    static String maritalStatus(List<FamilyDtos.Record> family, LocalDate day) {
        List<FamilyDtos.Record> spouses = family.stream().filter(FamilyDtos.Record::spouse).toList();
        if (spouses.stream().anyMatch(s -> marriedOn(s, day))) return "MARRIED";
        return spouses.stream().flatMap(s -> s.marriages().stream()).filter(m -> m.endedOn() != null && !m.endedOn().isAfter(day))
                .max(Comparator.comparing(FamilyDtos.Marriage::endedOn))
                .map(m -> "DEATH".equals(m.endReason()) ? "WIDOWED" : "DIVORCED").orElse(null);
    }

    // ── Income tax ──

    static FamilyDtos.TaxStatus tax(FamilyDtos.Record r, YearMonth month, Integer childMaxAge) {
        LocalDate day = month.atDay(1).minusDays(1);
        if (!r.spouse() && !r.child()) return no("NOT_COVERED");
        if (!r.atCharge()) return no("NOT_AT_CHARGE");
        if (r.spouse()) {
            if (marriedOn(r, day)) return new FamilyDtos.TaxStatus(true, "COUNTED");
            return no(marriedOn(r, month.atEndOfMonth()) ? "NEXT_MONTH" : "MARRIAGE_ENDED");
        }
        if (r.birthDate().isAfter(day)) return no("NEXT_MONTH");
        if (r.disabled()) return new FamilyDtos.TaxStatus(true, "COUNTED");
        if (childMaxAge == null) return no("LIMIT_UNKNOWN");
        return r.birthDate().plusYears(childMaxAge).isBefore(day) ? no("AGE_LIMIT") : new FamilyDtos.TaxStatus(true, "COUNTED");
    }

    private static FamilyDtos.TaxStatus no(String reason) {
        return new FamilyDtos.TaxStatus(false, reason);
    }

    static int counted(List<FamilyDtos.Record> family, YearMonth month, Integer childMaxAge) {
        return (int) family.stream().filter(r -> tax(r, month, childMaxAge).counted()).count();
    }

    /**
     * What the payroll of a month takes from the records. Without a spouse or child, or when the age limit has no value for
     * a child who needs it, the typed number stays.
     */
    static Situation situation(List<FamilyDtos.Record> family, YearMonth month, LocalDate maritalOn, Integer childMaxAge) {
        if (family.stream().noneMatch(r -> r.spouse() || r.child())) return Situation.TYPED;
        boolean unknown = family.stream().anyMatch(r -> "LIMIT_UNKNOWN".equals(tax(r, month, childMaxAge).reason()));
        Integer dependents = unknown ? null : Math.min(PayrollRules.MAX_DEPENDENTS, counted(family, month, childMaxAge));
        return new Situation(dependents, maritalStatus(family, maritalOn));
    }

    // ── Insurance ──

    /** A spouse with their own cover is not declared on the employee's insurance. */
    static String insurance(FamilyDtos.Record r, LocalDate today) {
        if (!r.spouse() || !marriedOn(r, today)) return null;
        return r.socialCover() == null ? "TO_CHECK" : r.socialCover() ? "COVERED_ELSEWHERE" : "DECLARE";
    }

    // ── Family allowance (information) ──

    /** The day the couple divorced, or null when they did not or are married again. */
    static LocalDate divorcedOn(FamilyDtos.Record parent, LocalDate today) {
        if (parent == null || marriedOn(parent, today)) return null;
        return parent.marriages().stream().filter(m -> m.endedOn() != null && !m.endedOn().isAfter(today))
                .max(Comparator.comparing(FamilyDtos.Marriage::endedOn)).filter(m -> "DIVORCE".equals(m.endReason()))
                .map(FamilyDtos.Marriage::endedOn).orElse(null);
    }

    private static boolean approved(FamilyDtos.Record child, YearMonth month) {
        return child.disabledApproved() && !child.disabilityApprovedOn().isAfter(month.atEndOfMonth());
    }

    /** TRUE or FALSE, or null while a figure that decides it is missing. The month the limit is reached still counts. */
    static Boolean allowed(FamilyDtos.Record child, YearMonth month, Figures f) {
        if (child.birthDate().isAfter(month.atEndOfMonth())) return false;
        if (approved(child, month)) {
            if (f.disabledForLife() == null) return null;
            if (f.disabledForLife()) return true;
        }
        if (f.allowanceAge() == null) return null;
        return !child.birthDate().plusYears(f.allowanceAge()).isBefore(month.atDay(1));
    }

    static FamilyDtos.Allowance allowance(FamilyDtos.Record child, FamilyDtos.Record otherParent, LocalDate today,
                                          Map<YearMonth, Figures> figures) {
        YearMonth now = YearMonth.from(today);
        Figures current = figures.getOrDefault(now, Figures.NONE);
        Boolean allowed = allowed(child, now, current);
        boolean decided = child.custodyHolder() != null && child.custodyFinal();
        LocalDate divorce = divorcedOn(otherParent, today);
        int months = 0;
        BigDecimal amount = BigDecimal.ZERO;
        if (divorce != null) {
            // From the month of the divorce to this one, or to the month before the final decision.
            YearMonth last = decided ? YearMonth.from(child.custodyDecidedOn()).minusMonths(1) : now;
            for (YearMonth m = YearMonth.from(divorce); !m.isAfter(last); m = m.plusMonths(1)) {
                Figures f = figures.getOrDefault(m, Figures.NONE);
                Boolean ok = allowed(child, m, f);
                if (Boolean.FALSE.equals(ok)) continue;
                months++;
                amount = ok == null || amount == null || f.perChild() == null ? null : amount.add(f.perChild());
            }
        }
        boolean held = divorce != null && !decided && months > 0;
        boolean forLife = approved(child, now) && Boolean.TRUE.equals(current.disabledForLife());
        String status = held ? "HELD" : allowed == null ? "TO_CONFIRM" : allowed ? "ELIGIBLE" : "STOPPED";
        String payee = held ? null : decided ? child.custodyHolder() : "EMPLOYEE";
        return new FamilyDtos.Allowance(status, payee, forLife || current.allowanceAge() == null ? null
                : child.birthDate().plusYears(current.allowanceAge()), forLife, months > 0 ? divorce : null, months,
                months > 0 ? amount : null, months > 0 && decided, current.perChild());
    }

    static FamilyDtos.Record find(List<FamilyDtos.Record> family, UUID id) {
        return id == null ? null : family.stream().filter(r -> Objects.equals(r.id(), id)).findFirst().orElse(null);
    }
}
