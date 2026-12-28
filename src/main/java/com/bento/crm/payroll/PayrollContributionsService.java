package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.payroll.PayrollXlsx.Col;
import com.bento.crm.payroll.PayrollXlsx.Kind;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The social contributions and income tax of a month or a year in Excel: what is due per employee, month and contribution
 * with the employee's and the employer's share, and what was paid as far as Bento records it. Due comes from the validated
 * months; a draft month is only provisional. Paid comes from the payments recorded on the Declarations screen; nothing is guessed.
 */
@Service
@RequiredArgsConstructor
public class PayrollContributionsService {

    private static final String CNSS = "CNSS";
    private static final String IR = "IR";
    private static final String CIMR = "CIMR";

    /** A contribution: what the user ticks to get it, its payslip lines, and the declaration that pays it. */
    enum Item {
        CNSS("CNSS", "CNSS_EMPLOYEE", "CNSS_EMPLOYER", PayrollContributionsService.CNSS),
        AMO("AMO", "AMO_EMPLOYEE", "AMO_EMPLOYER", PayrollContributionsService.CNSS),
        AMO_SOLIDARITY("AMO", null, "AMO_SOLIDARITY", PayrollContributionsService.CNSS),
        CIMR("CIMR", "CIMR_EMPLOYEE", "CIMR_EMPLOYER", PayrollContributionsService.CIMR),
        IR("IR", "IR", null, PayrollContributionsService.IR),
        FAMILY_ALLOWANCE("FAMILY_ALLOWANCE", null, "FAMILY_ALLOWANCE", PayrollContributionsService.CNSS),
        TRAINING_TAX("TRAINING_TAX", null, "TRAINING_TAX", PayrollContributionsService.CNSS);

        final String choice;
        final String employeeCode;
        final String employerCode;
        final String declaration;

        Item(String choice, String employeeCode, String employerCode, String declaration) {
            this.choice = choice;
            this.employeeCode = employeeCode;
            this.employerCode = employerCode;
            this.declaration = declaration;
        }
    }

    /** What is known of the payment of a contribution for a month. */
    enum Pay { PAID, UNPAID, FILED, PARTIAL, NO_AMOUNT, NOT_VALIDATED }

    private final JdbcTemplate jdbc;
    private final PayrollCalcService calcs;
    private final PayrollRunService runs;
    private final PayrollDeclarationService declarations;
    private final PayrollAccountService accounts;
    private final PayrollExcelService excel;
    private final EmployeeService employees;
    private final FamilyService families;
    private final HrService hr;
    private final PayslipPdfService payslips;

    /** A month of the period. status: VALIDATED, DRAFT, TYPED (totals of the payroll provider, no payslips) or NONE. */
    private record Month(YearMonth month, String status, PayrollDtos.CalcRun run, PayrollDtos.Run typed, DeclarationDtos.State cnss,
                         DeclarationDtos.State ir, DeclarationDtos.State cimr, BigDecimal ceiling) {

        boolean calculated() { return run != null; }

        DeclarationDtos.State declaration(String kind) {
            return kind.equals(IR) ? ir : kind.equals(CIMR) ? cimr : cnss;
        }

        Pay pay(Item item) {
            if (!"VALIDATED".equals(status)) return Pay.NOT_VALIDATED;
            DeclarationDtos.State d = declaration(item.declaration);
            if (!"PAID".equals(d.status())) return "FILED".equals(d.status()) ? Pay.FILED : Pay.UNPAID;
            if (d.principal() == null) return Pay.NO_AMOUNT;
            // Less than the declaration's total: which contribution it leaves unpaid is not recorded.
            return d.amount() == null || d.principal().compareTo(d.amount()) >= 0 ? Pay.PAID : Pay.PARTIAL;
        }
    }

    /** One employee's contribution of one month. */
    private record Line(Month month, PayrollDtos.CalcPayslip slip, Item item, BigDecimal base, BigDecimal employeeRate, BigDecimal employee,
                        BigDecimal employerRate, BigDecimal employer) {

        BigDecimal total() { return employee.add(employer); }
    }

    /** Any amount against its payment: due = paid + remaining + not known. */
    private record Settled(BigDecimal amount, Pay pay) {

        BigDecimal due() { return pay == Pay.NOT_VALIDATED ? null : amount; }

        BigDecimal provisional() { return pay == Pay.NOT_VALIDATED ? amount : null; }

        BigDecimal paid() { return pay == Pay.PAID ? amount : unpaid() ? BigDecimal.ZERO : null; }

        BigDecimal remaining() { return pay == Pay.PAID ? BigDecimal.ZERO : unpaid() ? amount : null; }

        BigDecimal unknown() { return pay == Pay.PARTIAL || pay == Pay.NO_AMOUNT ? amount : null; }

        private boolean unpaid() { return pay == Pay.UNPAID || pay == Pay.FILED; }
    }

    /**
     * period: YYYY-MM or YYYY. contributions: CNSS, AMO, CIMR, IR, FAMILY_ALLOWANCE, TRAINING_TAX (none: all). family: add the
     * relatives of the employees. ledger: whether the reader may see the ledger, for the payments posted on the accounts.
     */
    public PayslipPdfService.File file(String period, Collection<String> contributions, boolean family, String lang, boolean ledger) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        PayrollExportTexts w = new PayrollExportTexts(lang);
        List<Item> items = items(contributions);
        boolean wholeYear = period != null && period.trim().matches("\\d{4}");
        YearMonth first = wholeYear ? YearMonth.of(PayrollDeclarationService.year(period), 1) : PayrollCalcService.period(period);
        List<Month> months = months(orgId, first, wholeYear ? 12 : 1);
        List<Line> lines = lines(months, items);

        String chosen = items.stream().filter(i -> i.name().equals(i.choice)).map(i -> w.t("item." + i)).collect(Collectors.joining(", "));
        String when = wholeYear ? String.valueOf(first.getYear()) : monthName(w, first);
        List<String> titles = List.of(payslips.employer(orgId).name(), w.t("title.contributions") + " " + chosen + " – " + when, w.t("title.mad"));
        Map<UUID, PayrollDtos.Employee> staff = employees.list(true).stream().collect(Collectors.toMap(PayrollDtos.Employee::id, e -> e));
        Map<UUID, FamilyDtos.Family> relatives = families.families(orgId);

        PayrollXlsx x = new PayrollXlsx(w.rightToLeft());
        dueSheet(x, w, titles, months, items, lines);
        summarySheet(x, w, titles, months, items, lines);
        employeeSheet(x, w, titles, months, items, lines);
        detailSheet(x, w, titles, orgId, items, lines, staff, relatives);
        declarationSheet(x, w, titles, months, items);
        monthSheet(x, w, titles, months);
        if (ledger) paymentSheet(x, w, titles, orgId, items, first, months.get(months.size() - 1).month());
        if (family) {
            PayrollExcelService.familySheet(x, w, titles, lines.stream().map(l -> l.slip().employeeId()).distinct().map(staff::get)
                    .filter(Objects::nonNull).toList(), relatives);
        }
        return new PayslipPdfService.File("contributions-" + (wholeYear ? String.valueOf(first.getYear()) : first.toString()) + ".xlsx", x.bytes());
    }

    static List<Item> items(Collection<String> asked) {
        Set<String> known = Arrays.stream(Item.values()).map(i -> i.choice).collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> wanted = asked == null ? Set.of() : asked.stream().map(s -> s.trim().toUpperCase(Locale.ROOT)).filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        for (String s : wanted) if (!known.contains(s)) throw new IllegalArgumentException("Contributions: " + String.join(", ", known));
        return Arrays.stream(Item.values()).filter(i -> wanted.isEmpty() || wanted.contains(i.choice)).toList();
    }

    // ── What the period holds ──

    private List<Month> months(UUID orgId, YearMonth first, int count) {
        Map<String, UUID> calculated = new HashMap<>();
        calcs.list(first.getYear()).forEach(r -> calculated.put(r.period(), r.id()));
        Map<String, PayrollDtos.Run> typed = runs.list(first.getYear()).stream().collect(Collectors.toMap(PayrollDtos.Run::period, r -> r, (a, b) -> a));
        Map<String, DeclarationDtos.Month> declared = declarations.overview(first.getYear()).months().stream()
                .collect(Collectors.toMap(DeclarationDtos.Month::period, m -> m));
        // The ceiling each month was calculated with, not today's.
        Map<String, BigDecimal> ceilings = new HashMap<>();
        jdbc.query("""
                SELECT period, parameters_snapshot -> 'values' ->> ? AS ceiling FROM payroll_calc_run
                WHERE organization_id = ? AND deleted_at IS NULL AND period LIKE ?
                """, rs -> {
            if (rs.getString("ceiling") != null) ceilings.put(rs.getString("period"), new BigDecimal(rs.getString("ceiling")));
        }, PayrollParameters.CNSS_PS_CEILING_MONTH, orgId, first.getYear() + "-%");
        List<Month> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            YearMonth ym = first.plusMonths(i);
            String p = ym.toString();
            PayrollDtos.CalcRun run = calculated.containsKey(p) ? calcs.get(calculated.get(p)) : null;
            boolean validated = run != null && "VALIDATED".equals(run.status());
            // The run a validated month posts repeats its own totals.
            PayrollDtos.Run totals = validated ? null : typed.get(p);
            String status = run != null ? run.status() : totals != null ? "TYPED" : "NONE";
            DeclarationDtos.Month d = declared.get(p);
            out.add(new Month(ym, status, run, totals, d == null ? null : d.cnss(), d == null ? null : d.ir(), d == null ? null : d.cimr(),
                    ceilings.get(p)));
        }
        return out;
    }

    private static List<Line> lines(List<Month> months, List<Item> items) {
        List<Line> out = new ArrayList<>();
        for (Month m : months) {
            if (!m.calculated()) continue;
            for (PayrollDtos.CalcPayslip s : m.run().payslips()) for (Item i : items) {
                PayrollDtos.PayslipLine ee = line(s, i.employeeCode);
                PayrollDtos.PayslipLine er = line(s, i.employerCode);
                if (ee == null && er == null && i == Item.CIMR) continue; // Not affiliated.
                out.add(new Line(m, s, i, ee != null ? ee.base() : er != null ? er.base() : null, ee == null ? null : ee.rate(), amount(ee),
                        er == null ? null : er.rate(), amount(er)));
            }
        }
        return out;
    }

    private static PayrollDtos.PayslipLine line(PayrollDtos.CalcPayslip s, String code) {
        return code == null ? null : s.lines().stream().filter(l -> l.code().equals(code)).findFirst().orElse(null);
    }

    private static BigDecimal amount(PayrollDtos.PayslipLine l) {
        return l == null ? BigDecimal.ZERO : l.amount();
    }

    // ── The sheets ──

    /** Each contribution of each month: due, paid, remaining. */
    private void dueSheet(PayrollXlsx x, PayrollExportTexts w, List<String> titles, List<Month> months, List<Item> items, List<Line> lines) {
        record Row(Month month, Item item, BigDecimal employee, BigDecimal employer, Settled settled) {}
        List<Row> rows = new ArrayList<>();
        for (Month m : months) {
            if (!m.calculated()) {
                rows.add(new Row(m, null, null, null, null));
                continue;
            }
            for (Item i : items) {
                List<Line> of = lines.stream().filter(l -> l.month() == m && l.item() == i).toList();
                if (of.isEmpty() && i == Item.CIMR) continue;
                BigDecimal ee = sum(of, Line::employee), er = sum(of, Line::employer);
                rows.add(new Row(m, i, ee, er, new Settled(ee.add(er), m.pay(i))));
            }
        }
        List<Col<Row>> c = new ArrayList<>();
        c.add(Col.of(null, w.t("month"), Kind.MONTH, r -> r.month().month().atDay(1)));
        c.add(PayrollExcelService.text(w, "monthStatus", r -> w.t("monthStatus." + r.month().status())));
        c.add(PayrollExcelService.text(w, "contribution", r -> r.item() == null ? null : w.t("item." + r.item())));
        c.add(Col.money(null, w.t("band.employeePart"), Row::employee));
        c.add(Col.money(null, w.t("band.employerPart"), Row::employer));
        c.addAll(settled(w, null, r -> r.settled()));
        c.add(PayrollExcelService.text(w, "payStatus", r -> r.settled() == null ? null : w.t("pay." + r.settled().pay())));
        c.add(Col.of(null, w.t("dueDate"), Kind.DATE, r -> r.item() == null || r.month().declaration(r.item().declaration) == null ? null
                : r.month().declaration(r.item().declaration).dueDate()));
        c.add(Col.of(null, w.t("paidOn"), Kind.DATE, r -> r.item() == null || r.month().declaration(r.item().declaration) == null ? null
                : r.month().declaration(r.item().declaration).paidOn()));
        List<String> t = new ArrayList<>(titles);
        t.add(w.t("title.paidSource"));
        if (rows.stream().anyMatch(r -> r.settled() != null && r.settled().unknown() != null)) t.add(w.t("title.unknownSource"));
        if (rows.stream().anyMatch(r -> "DRAFT".equals(r.month().status()))) t.add(w.t("title.draftSource"));
        x.table(w.t("sheet.due"), t, c, rows, w.t("total"));
    }

    private static <T> List<Col<T>> settled(PayrollExportTexts w, String band, Function<T, Settled> of) {
        List<Col<T>> c = new ArrayList<>();
        Map<String, Function<Settled, BigDecimal>> parts = new LinkedHashMap<>();
        parts.put("due", Settled::due);
        parts.put("duePaid", Settled::paid);
        parts.put("remaining", Settled::remaining);
        parts.put("unknown", Settled::unknown);
        parts.put("provisional", Settled::provisional);
        parts.forEach((key, part) -> c.add(Col.money(band, w.t(key), r -> of.apply(r) == null ? null : part.apply(of.apply(r)))));
        return c;
    }

    /** The contributions down, the months across. */
    private void summarySheet(PayrollXlsx x, PayrollExportTexts w, List<String> titles, List<Month> months, List<Item> items, List<Line> lines) {
        List<Col<Item>> c = new ArrayList<>();
        c.add(PayrollExcelService.text(w, "contribution", i -> w.t("item." + i)));
        if (months.size() > 1) c.addAll(shares(w, w.t("band.period"), lines, null));
        for (Month m : months) {
            String band = monthName(w, m.month()) + ("VALIDATED".equals(m.status()) ? "" : " – " + w.t("monthStatus." + m.status()));
            c.addAll(shares(w, band, lines.stream().filter(l -> l.month() == m).toList(), m.calculated() ? null : w.t("monthStatus." + m.status())));
        }
        x.table(w.t("sheet.summary"), titles, c, items, w.t("total"));
    }

    /** absent: what to write instead of amounts, for a month without payslips. */
    private static List<Col<Item>> shares(PayrollExportTexts w, String band, List<Line> lines, String absent) {
        Map<Item, List<Line>> by = lines.stream().collect(Collectors.groupingBy(Line::item));
        List<Col<Item>> c = new ArrayList<>();
        Map<String, Function<Line, BigDecimal>> parts = new LinkedHashMap<>();
        parts.put("band.employeePart", Line::employee);
        parts.put("band.employerPart", Line::employer);
        parts.put("bothAmount", Line::total);
        parts.forEach((key, part) -> c.add(new Col<>(band, w.t(key), Kind.MONEY,
                i -> absent != null ? absent : sum(by.getOrDefault(i, List.of()), part), rows -> absent != null ? null : sum(lines, part))));
        return c;
    }

    /** Each employee over the period: a group of columns per contribution, then the months. */
    private void employeeSheet(PayrollXlsx x, PayrollExportTexts w, List<String> titles, List<Month> months, List<Item> items, List<Line> lines) {
        Map<UUID, List<Line>> by = new LinkedHashMap<>();
        lines.forEach(l -> by.computeIfAbsent(l.slip().employeeId(), k -> new ArrayList<>()).add(l));
        List<List<Line>> rows = by.values().stream().sorted(java.util.Comparator.comparing(r -> last(r).employeeName(), String.CASE_INSENSITIVE_ORDER)).toList();
        List<Col<List<Line>>> c = new ArrayList<>();
        String b = w.t("band.identity");
        c.add(Col.of(b, w.t("name"), Kind.TEXT, r -> last(r).employeeName()));
        c.add(Col.of(b, w.t("cin"), Kind.TEXT, r -> last(r).cin()));
        c.add(Col.of(b, w.t("cnss"), Kind.TEXT, r -> last(r).cnssNumber()));
        c.add(Col.of(b, w.t("cimr"), Kind.TEXT, r -> last(r).cimrNumber()));
        for (Item i : items) {
            Function<Function<Line, BigDecimal>, Function<List<Line>, BigDecimal>> of = part -> r -> {
                List<Line> mine = r.stream().filter(l -> l.item() == i).toList();
                return mine.isEmpty() ? null : sum(mine, part);
            };
            if (i.employeeCode != null) c.add(Col.money(w.t("item." + i), w.t("band.employeePart"), of.apply(Line::employee)));
            if (i.employerCode != null) c.add(Col.money(w.t("item." + i), w.t("band.employerPart"), of.apply(Line::employer)));
            if (i.employeeCode != null && i.employerCode != null) c.add(Col.money(w.t("item." + i), w.t("bothAmount"), of.apply(Line::total)));
        }
        b = w.t("band.period");
        c.add(Col.money(b, w.t("band.employeePart"), r -> sum(r, Line::employee)));
        c.add(Col.money(b, w.t("band.employerPart"), r -> sum(r, Line::employer)));
        c.add(Col.money(b, w.t("bothAmount"), r -> sum(r, Line::total)));
        c.addAll(settledSums(w, w.t("band.payment")));
        if (months.size() > 1) for (Month m : months) {
            String absent = m.calculated() ? null : w.t("monthStatus." + m.status());
            c.add(new Col<>(w.t("band.byMonth"), monthName(w, m.month()), Kind.MONEY, r -> {
                if (absent != null) return absent;
                List<Line> mine = r.stream().filter(l -> l.month() == m).toList();
                return mine.isEmpty() ? null : sum(mine, Line::total);
            }, all -> absent != null ? null : sum(lines.stream().filter(l -> l.month() == m).toList(), Line::total)));
        }
        x.table(w.t("sheet.byEmployee"), titles, c, rows, w.t("total"));
    }

    private static List<Col<List<Line>>> settledSums(PayrollExportTexts w, String band) {
        List<Col<List<Line>>> c = new ArrayList<>();
        Map<String, Function<Settled, BigDecimal>> parts = new LinkedHashMap<>();
        parts.put("due", Settled::due);
        parts.put("duePaid", Settled::paid);
        parts.put("remaining", Settled::remaining);
        parts.put("unknown", Settled::unknown);
        parts.put("provisional", Settled::provisional);
        parts.forEach((key, part) -> c.add(Col.money(band, w.t(key), r -> sum(r, l -> part.apply(settled(l))))));
        return c;
    }

    private static Settled settled(Line l) {
        return new Settled(l.total(), l.month().pay(l.item()));
    }

    private static PayrollDtos.CalcPayslip last(List<Line> lines) {
        return lines.get(lines.size() - 1).slip();
    }

    /** One row per employee, month and contribution. */
    private void detailSheet(PayrollXlsx x, PayrollExportTexts w, List<String> titles, UUID orgId, List<Item> items, List<Line> lines,
                             Map<UUID, PayrollDtos.Employee> staff, Map<UUID, FamilyDtos.Family> relatives) {
        Map<UUID, HrDtos.Profile> profiles = hr.profiles(orgId, null);
        Map<UUID, String> centers = excel.costCenters(orgId);
        List<Col<Line>> c = new ArrayList<>();
        String b = w.t("band.identity");
        c.add(Col.of(b, w.t("name"), Kind.TEXT, l -> l.slip().employeeName()));
        c.add(Col.of(b, w.t("cin"), Kind.TEXT, l -> l.slip().cin()));
        c.add(Col.of(b, w.t("cnss"), Kind.TEXT, l -> l.slip().cnssNumber()));
        c.add(Col.of(b, w.t("cimr"), Kind.TEXT, l -> l.slip().cimrNumber()));
        c.add(Col.of(b, w.t("hireDate"), Kind.DATE, l -> l.slip().hireDate()));
        c.add(Col.of(b, w.t("exitDate"), Kind.DATE, l -> staff.containsKey(l.slip().employeeId()) ? staff.get(l.slip().employeeId()).exitDate() : null));
        c.add(Col.of(b, w.t("contract"), Kind.TEXT, l -> w.code("contract", l.slip().contractType())));
        c.add(Col.of(b, w.t("job"), Kind.TEXT, l -> l.slip().jobTitle()));
        c.add(Col.of(b, w.t("department"), Kind.TEXT, l -> l.slip().department()));
        c.add(Col.of(b, w.t("unit"), Kind.TEXT, l -> PayrollExcelService.unit(profiles.get(l.slip().employeeId()))));
        c.add(Col.of(b, w.t("grade"), Kind.TEXT, l -> PayrollExcelService.grade(profiles.get(l.slip().employeeId()))));
        c.add(Col.of(b, w.t("costCenter"), Kind.TEXT, l -> centers.get(l.slip().costCenterId())));

        b = w.t("band.family");
        c.add(Col.of(b, w.t("marital"), Kind.TEXT, l -> w.code("marital", l.slip().maritalStatus())));
        c.add(Col.of(b, w.t("dependents"), Kind.NUMBER, l -> l.slip().dependents()));
        c.add(Col.of(b, w.t("spouseNow"), Kind.TEXT, l -> !relatives.containsKey(l.slip().employeeId()) ? null
                : relatives.get(l.slip().employeeId()).relatives().stream().filter(FamilyDtos.Relative::currentSpouse)
                .map(FamilyDtos.Relative::name).collect(Collectors.joining(", "))));
        c.add(Col.of(b, w.t("childrenNow"), Kind.NUMBER, l -> !relatives.containsKey(l.slip().employeeId()) ? null
                : relatives.get(l.slip().employeeId()).children()));

        b = w.t("band.month");
        c.add(Col.of(b, w.t("month"), Kind.MONTH, l -> l.month().month().atDay(1)));
        c.add(Col.of(b, w.t("monthStatus"), Kind.TEXT, l -> w.t("monthStatus." + l.month().status())));
        c.add(Col.of(b, w.t("daysWorked"), Kind.NUMBER, l -> l.slip().daysWorked()));
        c.add(Col.of(b, w.t("contribution"), Kind.TEXT, l -> w.t("item." + l.item())));

        b = w.t("band.bases");
        c.add(Col.of(b, w.t("grossTotal"), Kind.MONEY, l -> l.slip().gross().add(l.slip().nonTaxable())));
        c.add(Col.of(b, w.t("taxableGross"), Kind.MONEY, l -> l.slip().gross()));
        c.add(Col.of(b, w.t("contributionBase"), Kind.MONEY, Line::base));
        if (items.contains(Item.CNSS)) {
            c.add(Col.of(b, w.t("ceiling"), Kind.MONEY, l -> l.item() == Item.CNSS ? l.month().ceiling() : null));
            c.add(Col.of(b, w.t("ceilingApplied"), Kind.TEXT, l -> l.item() != Item.CNSS || l.base() == null ? null
                    : w.yesNo(l.base().compareTo(l.slip().grossCnss()) < 0)));
        }
        b = w.t("band.employeePart");
        c.add(Col.of(b, w.t("empRate"), Kind.PERCENT, Line::employeeRate));
        c.add(Col.money(b, w.t("eeAmount"), l -> l.item().employeeCode == null ? null : l.employee()));
        b = w.t("band.employerPart");
        c.add(Col.of(b, w.t("erRate"), Kind.PERCENT, Line::employerRate));
        c.add(Col.money(b, w.t("erAmount"), l -> l.item().employerCode == null ? null : l.employer()));
        c.add(Col.money(w.t("total"), w.t("bothAmount"), Line::total));

        if (items.contains(Item.IR)) {
            b = w.t("band.tax");
            c.add(tax(b, w.t("proExpenses"), PayrollDtos.CalcPayslip::proExpenses));
            c.add(tax(b, w.t("netTaxable"), PayrollDtos.CalcPayslip::netTaxable));
            c.add(Col.of(b, w.t("marginalRate"), Kind.PERCENT, l -> {
                PayrollDtos.PayslipLine before = l.item() == Item.IR ? line(l.slip(), "IR_BEFORE_FAMILY") : null;
                return before == null ? null : before.rate();
            }));
            c.add(tax(b, w.t("irBefore"), PayrollDtos.CalcPayslip::irBeforeFamily));
            c.add(tax(b, w.t("familyDeduction"), PayrollDtos.CalcPayslip::familyDeduction));
            c.add(tax(b, w.t("ir"), PayrollDtos.CalcPayslip::ir));
        }
        b = w.t("band.payment");
        c.addAll(settled(w, b, PayrollContributionsService::settled));
        c.add(Col.of(b, w.t("payStatus"), Kind.TEXT, l -> w.t("pay." + l.month().pay(l.item()))));
        c.add(Col.of(b, w.t("paidOn"), Kind.DATE, l -> l.month().declaration(l.item().declaration) == null ? null
                : l.month().declaration(l.item().declaration).paidOn()));
        x.table(w.t("sheet.detail"), titles, c, lines, w.t("total"));
    }

    private static Col<Line> tax(String band, String header, Function<PayrollDtos.CalcPayslip, BigDecimal> of) {
        return Col.money(band, header, l -> l.item() == Item.IR ? of.apply(l.slip()) : null);
    }

    /** The CNSS and IR declarations and the CIMR payment of the months, as the Declarations screen has them. */
    private void declarationSheet(PayrollXlsx x, PayrollExportTexts w, List<String> titles, List<Month> months, List<Item> items) {
        record Row(Month month, String kind, DeclarationDtos.State state) {}
        List<String> kinds = items.stream().map(i -> i.declaration).distinct().toList();
        if (kinds.isEmpty()) return;
        List<Row> rows = months.stream().filter(m -> "VALIDATED".equals(m.status()))
                .flatMap(m -> kinds.stream().map(k -> new Row(m, k, m.declaration(k))))
                // A month without anyone affiliated has no CIMR to pay.
                .filter(r -> !r.kind().equals(CIMR) || r.state().amount() != null && r.state().amount().signum() > 0).toList();
        List<Col<Row>> c = new ArrayList<>();
        c.add(Col.of(null, w.t("month"), Kind.MONTH, r -> r.month().month().atDay(1)));
        c.add(PayrollExcelService.text(w, "declaration", r -> w.t("declaration." + r.kind())));
        c.add(PayrollExcelService.text(w, "covers", r -> Arrays.stream(Item.values()).filter(i -> r.kind().equals(i.declaration))
                .map(i -> w.t("item." + i)).collect(Collectors.joining(", "))));
        c.add(PayrollExcelService.text(w, "declarationStatus", r -> w.t(r.kind().equals(CIMR) && !"PAID".equals(r.state().status()) ? "pay.UNPAID"
                : "declared." + r.state().status())));
        c.add(Col.of(null, w.t("dueDate"), Kind.DATE, r -> r.state().dueDate()));
        c.add(PayrollExcelService.text(w, "overdue", r -> r.state().dueDate() == null ? null : w.yesNo(r.state().overdue())));
        c.add(Col.money(null, w.t("declarationDue"), r -> r.state().amount()));
        c.add(Col.money(null, w.t("principal"), r -> r.state().principal()));
        c.add(Col.money(null, w.t("difference"), r -> r.state().amount() == null || "PAID".equals(r.state().status()) && r.state().principal() == null
                ? null : r.state().amount().subtract(r.state().principal() == null ? BigDecimal.ZERO : r.state().principal())));
        c.add(Col.money(null, w.t("penalty"), r -> r.state().penalty()));
        c.add(Col.money(null, w.t("surcharge"), r -> r.state().surcharge()));
        c.add(Col.of(null, w.t("filedOn"), Kind.DATE, r -> r.state().filedOn()));
        c.add(Col.of(null, w.t("paidOn"), Kind.DATE, r -> r.state().paidOn()));
        c.add(PayrollExcelService.text(w, "method", r -> w.code("method", r.state().paymentMethod())));
        c.add(PayrollExcelService.text(w, "reference", r -> r.state().paymentReference()));
        c.add(PayrollExcelService.text(w, "receipt", r -> r.state().receiptNumber()));
        c.add(PayrollExcelService.text(w, "note", r -> r.state().note()));
        x.table(w.t("sheet.declarations"), titles, c, rows, w.t("total"));
    }

    /** What each month is made from; the totals typed for a month without payslips can't be split by contribution. */
    private void monthSheet(PayrollXlsx x, PayrollExportTexts w, List<String> titles, List<Month> months) {
        List<Col<Month>> c = new ArrayList<>();
        c.add(Col.of(null, w.t("month"), Kind.MONTH, m -> m.month().atDay(1)));
        c.add(PayrollExcelService.text(w, "monthStatus", m -> w.t("monthStatus." + m.status())));
        c.add(Col.of(null, w.t("headcount"), Kind.NUMBER, m -> m.run() == null ? null : m.run().payslips().size()));
        c.add(Col.of(null, w.t("grossTotal"), Kind.MONEY, m -> m.run() != null ? m.run().grossSalaries() : m.typed() != null ? m.typed().grossSalaries() : null));
        String b = w.t("band.typed");
        c.add(Col.of(b, w.t("typedEmployee"), Kind.MONEY, m -> m.typed() == null ? null : m.typed().employeeSocial()));
        c.add(Col.of(b, w.t("typedEmployer"), Kind.MONEY, m -> m.typed() == null ? null : m.typed().employerSocial()));
        c.add(Col.of(b, w.t("typedTax"), Kind.MONEY, m -> m.typed() == null ? null : m.typed().incomeTax()));
        x.table(w.t("sheet.months"), titles, c, months, null);
    }

    /** The payments posted on the accounts these contributions are owed on (bank lines, manual entries), without the reversed ones. */
    private void paymentSheet(PayrollXlsx x, PayrollExportTexts w, List<String> titles, UUID orgId, List<Item> items, YearMonth first, YearMonth last) {
        Map<String, String> owed = new HashMap<>();
        accounts.mapping().forEach(m -> owed.put(m.elementCode(), m.creditAccount()));
        Map<String, List<String>> onAccount = new TreeMap<>();
        for (Item i : items) {
            if (owed.get(i.name()) != null) onAccount.computeIfAbsent(owed.get(i.name()), k -> new ArrayList<>()).add(w.t("item." + i));
        }
        record Payment(LocalDate date, String account, String name, String description, BigDecimal amount) {}
        List<Payment> rows = onAccount.isEmpty() ? List.of() : jdbc.query("""
                SELECT e.entry_date, a.code, a.name, coalesce(nullif(l.label, ''), e.description) AS description, l.debit
                FROM ledger_entry_line l
                JOIN ledger_entry e ON e.id = l.entry_id
                JOIN ledger_account a ON a.id = l.account_id
                WHERE l.organization_id = ? AND l.debit > 0 AND l.deleted_at IS NULL AND e.deleted_at IS NULL
                  AND e.reversed_by_id IS NULL AND e.reversal_of_id IS NULL AND e.source_type IS DISTINCT FROM ?
                  AND a.code = ANY (string_to_array(?, ',')) AND e.entry_date BETWEEN ? AND ?
                ORDER BY e.entry_date, a.code, e.number, l.line_no
                """, (rs, n) -> new Payment(rs.getObject("entry_date", LocalDate.class), rs.getString("code"), rs.getString("name"),
                rs.getString("description"), rs.getBigDecimal("debit")), orgId, PayrollRunService.SOURCE, String.join(",", onAccount.keySet()),
                first.atDay(1), last.plusMonths(1).atEndOfMonth());
        List<Col<Payment>> c = new ArrayList<>();
        c.add(Col.of(null, w.t("date"), Kind.DATE, Payment::date));
        c.add(PayrollExcelService.text(w, "account", Payment::account));
        c.add(PayrollExcelService.text(w, "accountName", Payment::name));
        c.add(PayrollExcelService.text(w, "settles", p -> String.join(", ", onAccount.get(p.account()))));
        c.add(PayrollExcelService.text(w, "description", Payment::description));
        c.add(Col.money(null, w.t("amount"), Payment::amount));
        List<String> t = new ArrayList<>(titles);
        t.add(w.t("title.paymentsSource"));
        x.table(w.t("sheet.payments"), t, c, rows, w.t("total"));
    }

    private static <T> BigDecimal sum(Collection<T> rows, Function<T, BigDecimal> of) {
        return rows.stream().map(of).filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static String monthName(PayrollExportTexts w, YearMonth m) {
        return DateTimeFormatter.ofPattern("LLLL yyyy", w.locale()).format(m);
    }
}
