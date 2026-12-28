package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.payroll.PayrollXlsx.Col;
import com.bento.crm.payroll.PayrollXlsx.Kind;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Payroll in Excel: a calculated month with every payslip figure, and the employees with what their pay is worked out from. */
@Service
@RequiredArgsConstructor
public class PayrollExcelService {

    private static final MediaType XLSX = MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    /** The lines in the order of the payslip; the organization's own elements come after them. */
    private static final List<String> GROSS_ORDER = List.of("BASE", "UNPAID_LEAVE", "SICK_WAITING", "SICK_CNSS", "CNSS_LEAVE", "SENIORITY",
            "OVERTIME_25", "OVERTIME_50", "OVERTIME_100", "LEAVE_PAYOUT");
    private static final List<String> EMPLOYEE_CONTRIBUTIONS = List.of("CNSS_EMPLOYEE", "AMO_EMPLOYEE", "CIMR_EMPLOYEE");
    private static final List<String> EMPLOYER_CONTRIBUTIONS = List.of("CNSS_EMPLOYER", "AMO_EMPLOYER", "AMO_SOLIDARITY", "CIMR_EMPLOYER",
            "FAMILY_ALLOWANCE", "TRAINING_TAX");
    /** Typed freely for each employee: the label tells them apart, not the code. */
    private static final Set<String> BY_LABEL = Set.of("ALLOWANCE_TAXABLE", "ALLOWANCE_NON_TAXABLE", "BONUS_TAXABLE", "BONUS_NON_TAXABLE",
            "ADVANCE");
    private static final String EXCESS = "_EXCESS";
    private static final Set<String> HOUSING_CODES = Set.of(PayrollElementService.HOUSING_ALLOWANCE, PayrollElementService.HOUSING_BENEFIT,
            PayrollElementService.HOUSING_BENEFIT_BACK);

    private final JdbcTemplate jdbc;
    private final PayrollCalcService calcs;
    private final PayrollAccountService accounts;
    private final PayrollElementService elements;
    private final PayrollParameterService parameters;
    private final PayslipPdfService payslips;
    private final EmployeeService employees;
    private final FamilyService families;
    private final QualificationService qualifications;
    private final HrService hr;

    static ResponseEntity<byte[]> response(PayslipPdfService.File f) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(f.name()).build().toString())
                .contentType(XLSX).body(f.content());
    }

    // ── A month ──

    public PayslipPdfService.File month(UUID runId, String lang) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        PayrollExportTexts w = new PayrollExportTexts(lang);
        PayrollDtos.CalcRun run = calcs.get(runId);
        List<PayrollCoreDtos.BreakdownRow> breakdown = accounts.breakdown(runId).rows();
        String month = DateTimeFormatter.ofPattern("LLLL yyyy", w.locale()).format(YearMonth.parse(run.period()));
        List<String> titles = List.of(payslips.employer(orgId).name(), w.t("title.payroll") + " " + month + " – " + w.t("status." + run.status()),
                w.t("title.paidOn") + " " + day(run.paymentDate()) + " – " + w.t("title.mad"));
        PayrollXlsx x = new PayrollXlsx(w.rightToLeft());
        x.table(w.t("sheet.payroll"), titles, monthColumns(w, orgId, run), run.payslips(), w.t("total"));

        record Line(PayrollDtos.CalcPayslip slip, PayrollDtos.PayslipLine line) {}
        List<Line> lines = run.payslips().stream().flatMap(s -> s.lines().stream().map(l -> new Line(s, l))).toList();
        List<Col<Line>> c = new ArrayList<>();
        c.add(text(w, "employee", l -> l.slip().employeeName()));
        c.add(text(w, "cin", l -> l.slip().cin()));
        c.add(text(w, "code", l -> l.line().code()));
        c.add(text(w, "label", l -> l.line().label()));
        c.add(text(w, "side", l -> w.t("EMPLOYER".equals(l.line().section()) || "EMPLOYER_TOTAL".equals(l.line().code())
                ? "side.employer" : "side.employee")));
        c.add(text(w, "type", l -> w.code("type", l.line().section())));
        c.add(Col.of(null, w.t("base"), Kind.MONEY, l -> l.line().base()));
        c.add(Col.of(null, w.t("rate"), Kind.PERCENT, l -> l.line().rate()));
        c.add(Col.of(null, w.t("quantity"), Kind.NUMBER, l -> l.line().quantity()));
        c.add(Col.of(null, w.t("amount"), Kind.MONEY, l -> l.line().amount()));
        x.table(w.t("sheet.lines"), titles, c, lines, null);

        if (!breakdown.isEmpty()) x.table(w.t("sheet.breakdown"), titles, breakdownColumns(w, orgId), breakdown.stream()
                .sorted(java.util.Comparator.comparing(PayrollCoreDtos.BreakdownRow::costCenterCode,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))).toList(), w.t("total"));
        return new PayslipPdfService.File("payroll-" + run.period() + ".xlsx", x.bytes());
    }

    private List<Col<PayrollDtos.CalcPayslip>> monthColumns(PayrollExportTexts w, UUID orgId, PayrollDtos.CalcRun run) {
        Map<UUID, HrDtos.Profile> profiles = hr.profiles(orgId, null);
        Map<UUID, String> centers = costCenters(orgId);
        List<Col<PayrollDtos.CalcPayslip>> c = new ArrayList<>();
        String b = w.t("band.identity");
        c.add(Col.of(b, w.t("name"), Kind.TEXT, PayrollDtos.CalcPayslip::employeeName));
        c.add(Col.of(b, w.t("cin"), Kind.TEXT, PayrollDtos.CalcPayslip::cin));
        c.add(Col.of(b, w.t("cnss"), Kind.TEXT, PayrollDtos.CalcPayslip::cnssNumber));
        c.add(Col.of(b, w.t("cimr"), Kind.TEXT, PayrollDtos.CalcPayslip::cimrNumber));
        c.add(Col.of(b, w.t("job"), Kind.TEXT, PayrollDtos.CalcPayslip::jobTitle));
        c.add(Col.of(b, w.t("department"), Kind.TEXT, PayrollDtos.CalcPayslip::department));
        c.add(Col.of(b, w.t("unit"), Kind.TEXT, s -> unit(profiles.get(s.employeeId()))));
        c.add(Col.of(b, w.t("grade"), Kind.TEXT, s -> grade(profiles.get(s.employeeId()))));
        c.add(Col.of(b, w.t("costCenter"), Kind.TEXT, s -> centers.get(s.costCenterId())));
        c.add(Col.of(b, w.t("contract"), Kind.TEXT, s -> w.code("contract", s.contractType())));
        c.add(Col.of(b, w.t("hireDate"), Kind.DATE, PayrollDtos.CalcPayslip::hireDate));
        c.add(Col.of(b, w.t("seniorityYears"), Kind.NUMBER, PayrollDtos.CalcPayslip::seniorityYears));
        c.add(Col.of(b, w.t("marital"), Kind.TEXT, s -> w.code("marital", s.maritalStatus())));

        b = w.t("band.time");
        c.add(Col.of(b, w.t("daysWorked"), Kind.NUMBER, PayrollDtos.CalcPayslip::daysWorked));
        c.add(Col.of(b, w.t("daysInMonth"), Kind.NUMBER, PayrollDtos.CalcPayslip::daysInMonth));
        c.add(Col.of(b, w.t("daysPresent"), Kind.NUMBER, PayrollDtos.CalcPayslip::daysPresent));
        c.add(Col.of(b, w.t("paidLeave"), Kind.NUMBER, PayrollDtos.CalcPayslip::paidLeaveDays));
        c.add(Col.of(b, w.t("sickDays"), Kind.NUMBER, PayrollExcelService::sickDays));
        c.add(Col.of(b, w.t("otherAbsence"), Kind.NUMBER, PayrollDtos.CalcPayslip::otherAbsenceDays));

        // What each group of lines holds this month, one column each.
        Map<String, String> catalogue = elementLabels(orgId);
        b = w.t("band.pay");
        c.add(Col.money(b, w.t("baseSalary"), PayrollDtos.CalcPayslip::baseSalary));
        c.addAll(lineColumns(w, b, run, catalogue, l -> PayrollEngine.G_GROSS.equals(group(l)), GROSS_ORDER, List.of("BASE")));
        c.add(Col.money(b, w.t("taxableGross"), PayrollDtos.CalcPayslip::gross));
        b = w.t("band.nonTaxable");
        c.addAll(lineColumns(w, b, run, catalogue, l -> PayrollEngine.G_ADD_TO_NET.equals(group(l)), List.of(), List.of()));
        c.add(Col.money(b, w.t("grossTotal"), s -> s.gross().add(s.nonTaxable()), run.grossSalaries()));

        b = w.t("band.contributions");
        c.add(Col.money(b, w.t("grossCnss"), PayrollDtos.CalcPayslip::grossCnss));
        c.addAll(lineColumns(w, b, run, catalogue, l -> EMPLOYEE_CONTRIBUTIONS.contains(l.code()), EMPLOYEE_CONTRIBUTIONS, EMPLOYEE_CONTRIBUTIONS));
        c.add(Col.money(b, w.t("socialTotal"), s -> s.cnssEmployee().add(s.amoEmployee()).add(s.cimrEmployee()), run.employeeSocial()));

        b = w.t("band.tax");
        c.add(Col.money(b, w.t("proExpenses"), PayrollDtos.CalcPayslip::proExpenses));
        List<String> deducted = List.of("IR_HOME_LOAN", "IR_PENSION");
        c.addAll(lineColumns(w, b, run, catalogue, l -> deducted.contains(l.code()), deducted, List.of()));
        c.add(Col.money(b, w.t("netTaxable"), PayrollDtos.CalcPayslip::netTaxable));
        c.add(Col.money(b, w.t("irBefore"), PayrollDtos.CalcPayslip::irBeforeFamily));
        c.add(Col.of(b, w.t("dependents"), Kind.NUMBER, PayrollDtos.CalcPayslip::dependents));
        c.add(Col.money(b, w.t("familyDeduction"), PayrollDtos.CalcPayslip::familyDeduction));
        c.add(Col.money(b, w.t("ir"), PayrollDtos.CalcPayslip::ir, run.incomeTax()));

        b = w.t("band.net");
        c.addAll(lineColumns(w, b, run, catalogue, l -> PayrollEngine.G_DEDUCT_FROM_NET.equals(group(l)), List.of(), List.of()));
        c.add(Col.money(b, w.t("deductionsTotal"), PayrollDtos.CalcPayslip::advances, run.advances()));
        c.add(Col.money(b, w.t("netPay"), PayrollDtos.CalcPayslip::netPay, run.netPay()));

        b = w.t("band.employer");
        c.addAll(lineColumns(w, b, run, catalogue, l -> "EMPLOYER".equals(l.section()), EMPLOYER_CONTRIBUTIONS, EMPLOYER_CONTRIBUTIONS));
        c.add(Col.money(b, w.t("employerTotal"), PayrollDtos.CalcPayslip::employerTotal, run.employerSocial()));
        return c;
    }

    /** One money column per kind of line found in the month: first those of `order`, then the others as they come. */
    private static List<Col<PayrollDtos.CalcPayslip>> lineColumns(PayrollExportTexts w, String band, PayrollDtos.CalcRun run,
                                                                  Map<String, String> catalogue,
                                                                  java.util.function.Predicate<PayrollDtos.PayslipLine> wanted,
                                                                  List<String> order, List<String> always) {
        Map<String, String> headers = new LinkedHashMap<>();
        Map<String, Map<UUID, BigDecimal>> amounts = new HashMap<>();
        for (PayrollDtos.CalcPayslip s : run.payslips()) for (PayrollDtos.PayslipLine l : s.lines()) {
            if (!wanted.test(l)) continue;
            String key = BY_LABEL.contains(l.code()) ? l.code() + "|" + l.label().trim().toLowerCase(Locale.ROOT) : l.code();
            headers.putIfAbsent(key, header(w, catalogue, l));
            amounts.computeIfAbsent(key, k -> new HashMap<>()).merge(s.id(), l.amount(), BigDecimal::add);
        }
        List<String> keys = new ArrayList<>(order.stream().filter(k -> headers.containsKey(k) || always.contains(k)).toList());
        headers.keySet().stream().filter(k -> !order.contains(k)).forEach(keys::add);
        List<Col<PayrollDtos.CalcPayslip>> out = new ArrayList<>();
        for (String k : keys) {
            Map<UUID, BigDecimal> of = amounts.getOrDefault(k, Map.of());
            out.add(Col.money(band, headers.containsKey(k) ? headers.get(k) : w.t("line." + k), s -> of.getOrDefault(s.id(), BigDecimal.ZERO)));
        }
        return out;
    }

    /** Bento's own lines in the language asked; the organization's elements, allowances and bonuses by their name. */
    private static String header(PayrollExportTexts w, Map<String, String> catalogue, PayrollDtos.PayslipLine l) {
        if (w.has("line." + l.code())) return w.t("line." + l.code());
        if (BY_LABEL.contains(l.code())) return l.label();
        if (catalogue.containsKey(l.code())) return catalogue.get(l.code());
        String element = l.code().endsWith(EXCESS) ? catalogue.get(l.code().substring(0, l.code().length() - EXCESS.length())) : null;
        return element == null ? l.label() : element + " (" + w.t("aboveCap") + ")";
    }

    /** Payslips calculated before the pay elements (V63) have no group on their lines. */
    private static String group(PayrollDtos.PayslipLine l) {
        return l.group() != null ? l.group() : PayrollEngine.Lines.groupOf(l.code(), l.section());
    }

    private static Object sickDays(PayrollDtos.CalcPayslip s) {
        if (s.sickDaysEmployer() == null && s.sickDaysCnss() == null && s.sickDaysUnpaid() == null) return null;
        return zero(s.sickDaysEmployer()) + zero(s.sickDaysCnss()) + zero(s.sickDaysUnpaid());
    }

    private static int zero(Integer v) {
        return v == null ? 0 : v;
    }

    /** By cost center, as the breakdown on screen: what is paid, what is deducted, and the employer's share. */
    private List<Col<PayrollCoreDtos.BreakdownRow>> breakdownColumns(PayrollExportTexts w, UUID orgId) {
        Map<UUID, String> centers = costCenters(orgId);
        Set<String> paid = Set.of(PayrollEngine.G_GROSS, PayrollEngine.G_ADD_TO_NET);
        List<Col<PayrollCoreDtos.BreakdownRow>> c = new ArrayList<>();
        c.add(text(w, "costCenter", r -> centers.get(r.costCenterId())));
        c.add(text(w, "department", PayrollCoreDtos.BreakdownRow::department));
        c.add(text(w, "employee", PayrollCoreDtos.BreakdownRow::employeeName));
        c.add(text(w, "code", PayrollCoreDtos.BreakdownRow::elementCode));
        c.add(text(w, "label", PayrollCoreDtos.BreakdownRow::label));
        c.add(text(w, "group", r -> w.code("group", r.group())));
        c.add(Col.of(null, w.t("base"), Kind.MONEY, PayrollCoreDtos.BreakdownRow::base));
        c.add(Col.of(null, w.t("quantity"), Kind.NUMBER, PayrollCoreDtos.BreakdownRow::quantity));
        c.add(Col.of(null, w.t("empRate"), Kind.PERCENT, PayrollCoreDtos.BreakdownRow::employeeRate));
        c.add(Col.money(null, w.t("paid"), r -> paid.contains(r.group()) ? r.employeeAmount() : null));
        c.add(Col.money(null, w.t("deducted"), r -> paid.contains(r.group()) ? null : r.employeeAmount()));
        c.add(Col.of(null, w.t("erRate"), Kind.PERCENT, PayrollCoreDtos.BreakdownRow::employerRate));
        c.add(Col.money(null, w.t("erShare"), PayrollCoreDtos.BreakdownRow::employerAmount));
        c.add(text(w, "debit", PayrollCoreDtos.BreakdownRow::debitAccount));
        c.add(text(w, "credit", PayrollCoreDtos.BreakdownRow::creditAccount));
        c.add(text(w, "erCredit", PayrollCoreDtos.BreakdownRow::employerCreditAccount));
        return c;
    }

    // ── The employees ──

    /** ids: which employees, in this order (null: all); payroll: whether the reader may see the payroll elements. */
    public PayslipPdfService.File employees(List<UUID> ids, String lang, boolean payroll) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        PayrollExportTexts w = new PayrollExportTexts(lang);
        LocalDate today = HrLeaveService.today();
        List<PayrollDtos.Employee> staff = employees.list(true);
        if (ids != null) {
            Map<UUID, PayrollDtos.Employee> byId = staff.stream().collect(Collectors.toMap(PayrollDtos.Employee::id, e -> e));
            staff = ids.stream().distinct().map(byId::get).filter(java.util.Objects::nonNull).toList();
        }
        Map<UUID, FamilyDtos.Family> family = families.families(orgId);
        List<String> titles = List.of(payslips.employer(orgId).name(), w.t("title.employees") + " " + day(today), w.t("title.mad"));
        PayrollXlsx x = new PayrollXlsx(w.rightToLeft());
        x.table(w.t("sheet.employees"), titles, employeeColumns(w, orgId, staff, family, today, payroll), staff, w.t("total"));

        familySheet(x, w, titles, staff, family);

        record Held(PayrollDtos.Employee employee, QualificationDtos.Qualification q) {}
        Map<UUID, List<QualificationDtos.Qualification>> held = qualifications.byEmployee(orgId, null);
        List<Col<Held>> q = new ArrayList<>();
        q.add(text(w, "employee", h -> fullName(h.employee())));
        q.add(text(w, "employeeCin", h -> h.employee().cin()));
        q.add(text(w, "qualification", h -> h.q().title()));
        q.add(text(w, "category", h -> w.code("category", h.q().category())));
        q.add(text(w, "school", h -> h.q().school()));
        q.add(text(w, "level", h -> h.q().level()));
        q.add(text(w, "specialty", h -> h.q().specialty()));
        q.add(text(w, "mention", h -> h.q().mention()));
        q.add(Col.of(null, w.t("obtainedOn"), Kind.DATE, h -> h.q().obtainedOn()));
        q.add(Col.of(null, w.t("obtainedYear"), Kind.NUMBER, h -> h.q().obtainedYear()));
        q.add(text(w, "proof", h -> h.q().documentTitle()));
        q.add(text(w, "comment", h -> h.q().comment()));
        x.table(w.t("sheet.qualifications"), titles, q, staff.stream()
                .flatMap(e -> held.getOrDefault(e.id(), List.of()).stream().map(o -> new Held(e, o))).toList(), null);
        return new PayslipPdfService.File("employees-" + today + ".xlsx", x.bytes());
    }

    /** One row per relative of these employees. */
    static void familySheet(PayrollXlsx x, PayrollExportTexts w, List<String> titles, List<PayrollDtos.Employee> staff,
                            Map<UUID, FamilyDtos.Family> family) {
        record Kin(PayrollDtos.Employee employee, FamilyDtos.Relative r) {
            FamilyDtos.Marriage last() {
                return r.marriages().isEmpty() ? null : r.marriages().get(r.marriages().size() - 1);
            }
        }
        List<Kin> kin = staff.stream().filter(e -> family.containsKey(e.id()))
                .flatMap(e -> family.get(e.id()).relatives().stream().map(r -> new Kin(e, r))).toList();
        List<Col<Kin>> f = new ArrayList<>();
        f.add(text(w, "employee", k -> fullName(k.employee())));
        f.add(text(w, "employeeCin", k -> k.employee().cin()));
        f.add(text(w, "relationship", k -> w.code("relationship", k.r().relationship())));
        f.add(text(w, "name", k -> k.r().name()));
        f.add(text(w, "cin", k -> k.r().cin()));
        f.add(Col.of(null, w.t("birthDate"), Kind.DATE, k -> k.r().birthDate()));
        f.add(Col.of(null, w.t("age"), Kind.NUMBER, k -> k.r().age()));
        f.add(text(w, "atCharge", k -> w.yesNo(k.r().atCharge())));
        f.add(text(w, "tax", k -> w.code("tax", k.r().tax().reason())));
        f.add(Col.of(null, w.t("married"), Kind.DATE, k -> k.last() == null ? null : k.last().startedOn()));
        f.add(Col.of(null, w.t("ended"), Kind.DATE, k -> k.last() == null ? null : k.last().endedOn()));
        f.add(text(w, "endReason", k -> k.last() == null ? null : w.code("end", k.last().endReason())));
        f.add(text(w, "earlier", k -> k.r().marriages().size() < 2 ? null : k.r().marriages().subList(0, k.r().marriages().size() - 1).stream()
                .map(m -> day(m.startedOn()) + " – " + day(m.endedOn())).collect(Collectors.joining(", "))));
        f.add(text(w, "work", k -> w.code("work", k.r().workStatus())));
        f.add(text(w, "cover", k -> w.yesNo(k.r().socialCover())));
        f.add(text(w, "otherParent", k -> k.r().otherParentName()));
        f.add(text(w, "disabled", k -> k.r().relationship().contains("CHILD") ? w.yesNo(k.r().disabled()) : null));
        f.add(Col.of(null, w.t("approved"), Kind.DATE, k -> k.r().disabilityApprovedOn()));
        f.add(text(w, "custody", k -> w.code("custody", k.r().custodyHolder())));
        f.add(Col.of(null, w.t("custodyDate"), Kind.DATE, k -> k.r().custodyDecidedOn()));
        f.add(text(w, "custodyFinal", k -> k.r().custodyHolder() == null ? null : w.yesNo(k.r().custodyFinal())));
        f.add(text(w, "note", k -> k.r().note()));
        x.table(w.t("sheet.family"), titles, f, kin, null);
    }

    private List<Col<PayrollDtos.Employee>> employeeColumns(PayrollExportTexts w, UUID orgId, List<PayrollDtos.Employee> staff,
                                                            Map<UUID, FamilyDtos.Family> family, LocalDate today, boolean payroll) {
        List<Col<PayrollDtos.Employee>> c = new ArrayList<>();
        String b = w.t("band.identity");
        c.add(Col.of(b, w.t("lastName"), Kind.TEXT, PayrollDtos.Employee::lastName));
        c.add(Col.of(b, w.t("firstName"), Kind.TEXT, PayrollDtos.Employee::firstName));
        c.add(Col.of(b, w.t("cin"), Kind.TEXT, PayrollDtos.Employee::cin));
        c.add(Col.of(b, w.t("email"), Kind.TEXT, PayrollDtos.Employee::email));
        c.add(Col.of(b, w.t("phone"), Kind.TEXT, PayrollDtos.Employee::phone));
        c.add(profile(b, w.t("address"), Kind.TEXT, HrDtos.Profile::address));

        b = w.t("band.contract");
        c.add(Col.of(b, w.t("employed"), Kind.TEXT, e -> w.yesNo(e.active())));
        c.add(Col.of(b, w.t("contract"), Kind.TEXT, e -> w.code("contract", e.contractType())));
        c.add(Col.of(b, w.t("hireDate"), Kind.DATE, PayrollDtos.Employee::hireDate));
        c.add(Col.of(b, w.t("seniorityDate"), Kind.DATE, PayrollExcelService::seniorityFrom));
        c.add(Col.of(b, w.t("seniorityYears"), Kind.NUMBER, e -> seniorityYears(e, today)));
        c.add(Col.of(b, w.t("exitDate"), Kind.DATE, PayrollDtos.Employee::exitDate));
        c.add(profile(b, w.t("weeklyHours"), Kind.NUMBER, HrDtos.Profile::weeklyHours));
        c.add(profile(b, w.t("workMode"), Kind.TEXT, p -> w.code("mode", p.workMode())));

        b = w.t("band.organisation");
        c.add(Col.of(b, w.t("job"), Kind.TEXT, PayrollDtos.Employee::jobTitle));
        c.add(Col.of(b, w.t("department"), Kind.TEXT, PayrollDtos.Employee::department));
        c.add(Col.of(b, w.t("unit"), Kind.TEXT, e -> unit(e.profile())));
        c.add(profile(b, w.t("manager"), Kind.TEXT, HrDtos.Profile::managerName));
        c.add(Col.of(b, w.t("grade"), Kind.TEXT, e -> grade(e.profile())));
        c.add(profile(b, w.t("bracketMin"), Kind.MONEY, p -> p.bracket() == null ? null : p.bracket().min()));
        c.add(profile(b, w.t("bracketMid"), Kind.MONEY, p -> p.bracket() == null ? null : p.bracket().mid()));
        c.add(profile(b, w.t("bracketMax"), Kind.MONEY, p -> p.bracket() == null ? null : p.bracket().max()));
        c.add(profile(b, w.t("bracketStatus"), Kind.TEXT, p -> w.code("bracket", p.bracketStatus())));
        c.add(Col.of(b, w.t("costCenter"), Kind.TEXT, e -> e.costCenterCode() == null ? null : e.costCenterCode() + " · " + e.costCenterName()));

        b = w.t("band.salary");
        c.add(Col.money(b, w.t("baseSalary"), PayrollDtos.Employee::monthlyGross));
        Recurring recurring = payroll ? recurring(orgId, staff, today) : new Recurring(Map.of(), Map.of());
        if (payroll) c.add(Col.money(b, w.t("fullGross"), e -> recurring.gross().get(e.id())));

        b = w.t("band.advantages");
        // The allowances typed on the employees, one column per name.
        Map<String, String> names = new LinkedHashMap<>();
        BiFunction<PayrollDtos.AllowanceDto, String, String> keyOf = (a, suffix) -> a.label().trim().toLowerCase(Locale.ROOT) + suffix;
        for (PayrollDtos.Employee e : staff) for (PayrollDtos.AllowanceDto a : e.allowances()) {
            names.putIfAbsent(keyOf.apply(a, "|" + a.taxable()), a.label().trim() + (a.taxable() ? "" : " (" + w.t("nonTaxable") + ")"));
        }
        for (Map.Entry<String, String> n : names.entrySet()) {
            c.add(Col.money(b, n.getValue(), e -> sum(e.allowances().stream()
                    .filter(a -> keyOf.apply(a, "|" + a.taxable()).equals(n.getKey())).map(PayrollDtos.AllowanceDto::amount).toList())));
        }
        c.addAll(elementColumns(b, orgId, staff, recurring, false));
        c.add(profile(b, w.t("housing"), Kind.TEXT, p -> w.code("housing", p.housing())));
        c.add(new Col<>(b, w.t("housingAmount"), Kind.MONEY, PayrollExcelService::housingAmount, rows -> sum(rows.stream()
                .map(PayrollExcelService::housingAmount).toList())));
        c.addAll(elementColumns(w.t("band.deductions"), orgId, staff, recurring, true));

        b = w.t("band.calculation");
        c.add(Col.of(b, w.t("marital"), Kind.TEXT, e -> w.code("marital", e.maritalStatus())));
        c.add(Col.of(b, w.t("dependents"), Kind.NUMBER, PayrollDtos.Employee::dependents));
        c.add(Col.of(b, w.t("fromFamily"), Kind.TEXT, e -> w.yesNo(e.dependentsFromFamily())));
        c.add(Col.of(b, w.t("cnss"), Kind.TEXT, PayrollDtos.Employee::cnssNumber));
        c.add(Col.of(b, w.t("cimr"), Kind.TEXT, PayrollDtos.Employee::cimrNumber));
        c.add(Col.of(b, w.t("cimrEmployee"), Kind.PERCENT, PayrollDtos.Employee::cimrEmployeeRate));
        c.add(Col.of(b, w.t("cimrEmployer"), Kind.PERCENT, PayrollDtos.Employee::cimrEmployerRate));
        c.add(profile(b, w.t("insurer"), Kind.TEXT, HrDtos.Profile::insuranceProvider));
        c.add(profile(b, w.t("policy"), Kind.TEXT, HrDtos.Profile::insuranceNumber));
        c.add(Col.money(b, w.t("homeLoan"), PayrollDtos.Employee::irHomeLoanInterest));
        c.add(Col.money(b, w.t("pension"), PayrollDtos.Employee::irVoluntaryPension));

        b = w.t("band.bank");
        c.add(profile(b, w.t("bank"), Kind.TEXT, HrDtos.Profile::bankName));
        c.add(profile(b, w.t("rib"), Kind.TEXT, HrDtos.Profile::rib));

        b = w.t("band.family");
        c.add(Col.of(b, w.t("spouse"), Kind.TEXT, e -> !family.containsKey(e.id()) ? null : family.get(e.id()).relatives().stream()
                .filter(FamilyDtos.Relative::currentSpouse).map(FamilyDtos.Relative::name).collect(Collectors.joining(", "))));
        c.add(Col.of(b, w.t("children"), Kind.NUMBER, e -> family.containsKey(e.id()) ? family.get(e.id()).children() : null));
        c.add(Col.of(b, w.t("counted"), Kind.NUMBER, e -> family.containsKey(e.id()) ? family.get(e.id()).counted() : null));
        c.add(Col.of(null, w.t("notes"), Kind.TEXT, PayrollDtos.Employee::notes));
        return c;
    }

    /** elements: each employee's recurring elements; gross: a full month's, for those employed. */
    private record Recurring(Map<UUID, List<PayrollEngine.Element>> elements, Map<UUID, BigDecimal> gross) {}

    private Recurring recurring(UUID orgId, List<PayrollDtos.Employee> staff, LocalDate today) {
        YearMonth month = YearMonth.from(today);
        PayrollParameters p = parameters.at(orgId, month.atEndOfMonth());
        // As if employed the whole month: the exit date and the day of hiring only prorate the month they fall in.
        List<PayrollEngine.EmployeeInput> inputs = staff.stream().map(e -> new PayrollEngine.EmployeeInput(e.id(), fullName(e), e.cin(),
                e.cnssNumber(), e.jobTitle(), e.maritalStatus(), e.dependents(), e.hireDate().isAfter(month.atDay(1)) ? month.atDay(1) : e.hireDate(),
                null, seniorityFrom(e), e.contractType(), e.costCenterId(), e.monthlyGross(), e.allowances().stream()
                .map(a -> new PayrollEngine.Allowance(a.label(), a.amount(), a.taxable(), a.cnssSubject(),
                        a.inSeniorityBase() == null ? a.taxable() : a.inSeniorityBase(),
                        a.inOvertimeBase() == null ? a.taxable() : a.inOvertimeBase())).toList())).toList();
        // No calculated month: the recurring elements only, without a month's variables.
        Map<UUID, List<PayrollEngine.Element>> all = elements.resolve(orgId, new UUID(0, 0), inputs, elements.definitions(orgId), p,
                hr.departments(orgId), hr.housing(orgId));
        Map<UUID, BigDecimal> gross = new HashMap<>();
        for (int i = 0; i < staff.size(); i++) {
            PayrollDtos.Employee e = staff.get(i);
            if (!e.active() || e.monthlyGross() == null || e.monthlyGross().signum() <= 0) continue;
            p.reset();
            PayrollEngine.Result r;
            try {
                r = PayrollEngine.calculate(inputs.get(i), List.of(), all.getOrDefault(e.id(), List.of()).stream()
                        .filter(x -> !PayrollEngine.G_DEDUCT_FROM_NET.equals(x.group())).toList(), p, month);
            } catch (IllegalArgumentException refused) {
                continue; // The month itself would refuse this employee: no figure rather than a wrong one.
            }
            // Without a confirmed seniority scale the gross would leave the bonus out.
            if (r != null && !p.missing().contains(PayrollParameters.SENIORITY_SCALE)) gross.put(e.id(), r.totalPay());
        }
        return new Recurring(all, gross);
    }

    /** One column per recurring element; the housing of the profile has its own. */
    private List<Col<PayrollDtos.Employee>> elementColumns(String band, UUID orgId, List<PayrollDtos.Employee> staff, Recurring recurring,
                                                           boolean deductions) {
        if (recurring.elements().isEmpty()) return List.of();
        Map<String, String> catalogue = elementLabels(orgId);
        Map<String, Map<UUID, BigDecimal>> amounts = new LinkedHashMap<>();
        for (PayrollDtos.Employee e : staff) for (PayrollEngine.Element el : recurring.elements().getOrDefault(e.id(), List.of())) {
            if (PayrollEngine.G_DEDUCT_FROM_NET.equals(el.group()) != deductions) continue;
            if (HOUSING_CODES.contains(el.code()) && housingAmount(e) != null) continue;
            amounts.computeIfAbsent(el.code(), k -> new HashMap<>()).merge(e.id(), el.amount(), BigDecimal::add);
        }
        List<Col<PayrollDtos.Employee>> out = new ArrayList<>();
        amounts.forEach((code, of) -> out.add(Col.money(band, catalogue.getOrDefault(code, code), e -> of.get(e.id()))));
        return out;
    }

    // ── Helpers ──

    static <T> Col<T> text(PayrollExportTexts w, String key, Function<T, Object> value) {
        return Col.of(null, w.t(key), Kind.TEXT, value);
    }

    private static Col<PayrollDtos.Employee> profile(String band, String header, Kind kind, Function<HrDtos.Profile, Object> value) {
        return Col.of(band, header, kind, e -> e.profile() == null ? null : value.apply(e.profile()));
    }

    /** What the housing adds to the pay each month; null when it adds nothing. */
    private static BigDecimal housingAmount(PayrollDtos.Employee e) {
        return e.profile() == null || !Set.of("BENEFIT", "ALLOWANCE").contains(String.valueOf(e.profile().housing())) ? null
                : e.profile().housingAmount();
    }

    private static LocalDate seniorityFrom(PayrollDtos.Employee e) {
        return e.seniorityDate() != null ? e.seniorityDate() : e.hireDate();
    }

    private static int seniorityYears(PayrollDtos.Employee e, LocalDate today) {
        LocalDate until = e.exitDate() != null && e.exitDate().isBefore(today) ? e.exitDate() : today;
        return Math.max(0, (int) ChronoUnit.YEARS.between(seniorityFrom(e), until));
    }

    private static BigDecimal sum(List<BigDecimal> amounts) {
        List<BigDecimal> known = amounts.stream().filter(java.util.Objects::nonNull).toList();
        return known.isEmpty() ? null : known.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    static String fullName(PayrollDtos.Employee e) {
        return e.firstName() + " " + e.lastName();
    }

    /** From the top of the organization down to the employee's unit. */
    static String unit(HrDtos.Profile p) {
        if (p == null || p.orgUnitPath() == null || p.orgUnitPath().isEmpty()) return null;
        return String.join(" / ", p.orgUnitPath());
    }

    static String grade(HrDtos.Profile p) {
        if (p == null || p.gradeCode() == null) return null;
        return p.gradeName() == null || p.gradeName().equals(p.gradeCode()) ? p.gradeCode() : p.gradeCode() + " · " + p.gradeName();
    }

    static String day(LocalDate d) {
        return d == null ? "" : d.format(DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ROOT));
    }

    Map<UUID, String> costCenters(UUID orgId) {
        Map<UUID, String> out = new HashMap<>();
        jdbc.query("SELECT id, code, name FROM ledger_cost_center WHERE organization_id = ?", rs -> {
            out.put(rs.getObject("id", UUID.class), rs.getString("code") + " · " + rs.getString("name"));
        }, orgId);
        return out;
    }

    /** The names of the pay elements, those removed since included (an older month may hold them). */
    private Map<String, String> elementLabels(UUID orgId) {
        Map<String, String> out = new HashMap<>();
        jdbc.query("SELECT code, label FROM payroll_element WHERE organization_id = ? ORDER BY deleted_at DESC NULLS FIRST", rs -> {
            out.putIfAbsent(rs.getString("code"), rs.getString("label"));
        }, orgId);
        return out;
    }
}
