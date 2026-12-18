package com.bento.crm.payroll;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/**
 * The annual déclaration des traitements et salaires (ex 9421, CGI art. 79) as a Simpl-IR EDI XML file, following the
 * DGI "Cahier des charges EDI Simpl-IR DTS" V5.1 (juillet 2026), its Annexe 1 (tag meanings) and its example file:
 * same root, same tags, same order. Pure: no database.
 * <p>
 * [À VÉRIFIER] The DGI does not publish the XSD (traitementSalaire.xsd) the file refers to, so tags that do not apply
 * (CFC, savings plans, stock options, occasional staff) are left out, and the file is checked only by Simpl-IR when it
 * is uploaded.
 */
public final class DtsXml {

    private DtsXml() {}

    public record Header(String fiscalId, String companyName, int year, String communeCode, String address, String cnss, String rc,
                         String tp, String phone, String email, int headcount) {}

    public record Exempt(String natureCode, BigDecimal amount) {}

    /** One permanent employee's year. Money in MAD. */
    public record Permanent(String lastName, String firstName, String address, String cin, String cnss, BigDecimal baseAnnual,
                            BigDecimal gross, int days, BigDecimal exempt, BigDecimal instalments, int reductions,
                            BigDecimal indemnities, BigDecimal benefits, BigDecimal grossTaxable, BigDecimal proExpenses,
                            BigDecimal pension, BigDecimal otherDeductions, BigDecimal netTaxable, BigDecimal totalDeductions,
                            BigDecimal ir, String maritalCode, String rateCode, List<Exempt> exempts) {}

    public record Intern(String lastName, String firstName, String address, String cin, String cnss, BigDecimal gross,
                         BigDecimal indemnities, BigDecimal deductions, BigDecimal netTaxable, int days) {}

    /** The IR paid for one month (CGI art. 174-I), as <listVersements> carries it. */
    public record Payment(int month, String reference, BigDecimal principal, BigDecimal penalty, BigDecimal surcharge, LocalDate date,
                          String method, String receipt) {
        BigDecimal total() { return z(principal).add(z(penalty)).add(z(surcharge)); }
    }

    public static String fileName(String fiscalId, int year) {
        return "DTS_" + (fiscalId == null ? "" : fiscalId.replaceAll("[^0-9A-Za-z]", "")) + "_" + year + ".xml";
    }

    public static byte[] write(Header h, List<Permanent> staff, List<Intern> interns, List<Payment> payments) {
        BigDecimal ppGrossTaxable = ZERO, ppNet = ZERO, ppDeductions = ZERO, ppIr = ZERO, ppPaid = ZERO;
        for (Permanent p : staff) {
            ppGrossTaxable = ppGrossTaxable.add(z(p.grossTaxable()));
            ppNet = ppNet.add(z(p.netTaxable()));
            ppDeductions = ppDeductions.add(z(p.totalDeductions()));
            ppIr = ppIr.add(z(p.ir()));
            ppPaid = ppPaid.add(z(p.gross()));
        }
        BigDecimal stgGross = ZERO, stgIndemnities = ZERO, stgDeductions = ZERO, stgNet = ZERO;
        for (Intern i : interns) {
            stgGross = stgGross.add(z(i.gross()));
            stgIndemnities = stgIndemnities.add(z(i.indemnities()));
            stgDeductions = stgDeductions.add(z(i.deductions()));
            stgNet = stgNet.add(z(i.netTaxable()));
        }
        BigDecimal stgPaid = stgGross.add(stgIndemnities);

        X x = new X();
        x.raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        x.raw("<TraitementEtSalaire xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:noNamespaceSchemaLocation=\"traitementSalaire.xsd\">\n");
        x.tag(1, "identifiantFiscal", h.fiscalId());
        x.tag(1, "nom", "");
        x.tag(1, "prenom", "");
        x.tag(1, "raisonSociale", h.companyName());
        x.tag(1, "exerciceFiscalDu", h.year() + "-01-01");
        x.tag(1, "exerciceFiscalAu", h.year() + "-12-31");
        x.tag(1, "annee", String.valueOf(h.year()));
        x.open(1, "commune");
        x.tag(2, "code", h.communeCode());
        x.close(1, "commune");
        x.tag(1, "adresse", h.address());
        x.tag(1, "numeroCIN", "");
        x.tag(1, "numeroCNSS", h.cnss());
        x.tag(1, "numeroCE", "");
        x.tag(1, "numeroRC", h.rc());
        x.tag(1, "identifiantTP", h.tp());
        x.tag(1, "numeroFax", "");
        x.tag(1, "numeroTelephone", h.phone());
        x.tag(1, "email", h.email());
        x.tag(1, "effectifTotal", String.valueOf(h.headcount()));
        x.tag(1, "nbrPersoPermanent", String.valueOf(staff.size()));
        x.tag(1, "nbrPersoOccasionnel", "0");
        x.tag(1, "nbrStagiaires", String.valueOf(interns.size()));
        x.tag(1, "totalMtRevenuBrutImposablePP", m(ppGrossTaxable));
        x.tag(1, "totalMtRevenuNetImposablePP", m(ppNet));
        x.tag(1, "totalMtTotalDeductionPP", m(ppDeductions));
        x.tag(1, "totalMtIrPrelevePP", m(ppIr));
        x.tag(1, "totalMtBrutSommesPO", m(ZERO));
        x.tag(1, "totalIrPrelevePO", m(ZERO));
        x.tag(1, "totalMtBrutTraitSalaireSTG", m(stgGross));
        x.tag(1, "totalMtBrutIndemnitesSTG", m(stgIndemnities));
        x.tag(1, "totalMtRetenuesSTG", m(stgDeductions));
        x.tag(1, "totalMtRevenuNetImpSTG", m(stgNet));
        x.tag(1, "totalSommePayeRTS", m(ppPaid.add(stgPaid)));
        x.tag(1, "totalmtAnuuelRevenuSalarial", m(ZERO));
        x.tag(1, "totalmtAbondement", m(ZERO));
        x.tag(1, "montantPermanent", m(ppPaid));
        x.tag(1, "montantOccasionnel", m(ZERO));
        x.tag(1, "montantStagiaire", m(stgPaid));

        x.open(1, "listPersonnelPermanent");
        for (Permanent p : staff) {
            x.open(2, "PersonnelPermanent");
            x.tag(3, "nom", p.lastName());
            x.tag(3, "prenom", p.firstName());
            x.tag(3, "adressePersonnelle", p.address());
            x.tag(3, "numCNI", p.cin());
            x.tag(3, "numCE", "");
            x.tag(3, "numPPR", "");
            x.tag(3, "numCNSS", p.cnss());
            x.tag(3, "ifu", "");
            x.tag(3, "salaireBaseAnnuel", m(p.baseAnnual()));
            x.tag(3, "mtBrutTraitementSalaire", m(p.gross()));
            x.tag(3, "periode", String.valueOf(p.days()));
            x.tag(3, "mtExonere", m(p.exempt()));
            x.tag(3, "mtEcheances", m(p.instalments()));
            x.tag(3, "nbrReductions", String.valueOf(p.reductions()));
            x.tag(3, "mtIndemnite", m(p.indemnities()));
            x.tag(3, "mtAvantages", m(p.benefits()));
            x.tag(3, "mtRevenuBrutImposable", m(p.grossTaxable()));
            x.tag(3, "mtFraisProfess", m(p.proExpenses()));
            x.tag(3, "mtCotisationAssur", m(p.pension()));
            x.tag(3, "mtAutresRetenues", m(p.otherDeductions()));
            x.tag(3, "mtRevenuNetImposable", m(p.netTaxable()));
            x.tag(3, "mtTotalDeduction", m(p.totalDeductions()));
            x.tag(3, "irPreleve", m(p.ir()));
            x.tag(3, "casSportif", "false");
            x.tag(3, "numMatricule", "");
            x.open(3, "refSituationFamiliale");
            x.tag(4, "code", p.maritalCode());
            x.close(3, "refSituationFamiliale");
            x.open(3, "refTaux");
            x.tag(4, "code", p.rateCode());
            x.close(3, "refTaux");
            if (!p.exempts().isEmpty()) {
                x.open(3, "listElementsExonere");
                for (Exempt e : p.exempts()) {
                    x.open(4, "ElementExonerePP");
                    x.tag(5, "montantExonere", m(e.amount()));
                    x.open(5, "refNatureElementExonere");
                    x.tag(6, "code", e.natureCode());
                    x.close(5, "refNatureElementExonere");
                    x.close(4, "ElementExonerePP");
                }
                x.close(3, "listElementsExonere");
            }
            x.close(2, "PersonnelPermanent");
        }
        x.close(1, "listPersonnelPermanent");

        if (!interns.isEmpty()) {
            x.open(1, "listStagiaires");
            for (Intern i : interns) {
                x.open(2, "Stagiaire");
                x.tag(3, "nom", i.lastName());
                x.tag(3, "prenom", i.firstName());
                x.tag(3, "adressePersonnelle", i.address());
                x.tag(3, "numCNI", i.cin());
                x.tag(3, "numCE", "");
                x.tag(3, "numCNSS", i.cnss());
                x.tag(3, "ifu", "");
                x.tag(3, "mtBrutTraitementSalaire", m(i.gross()));
                x.tag(3, "mtBrutIndemnites", m(i.indemnities()));
                x.tag(3, "mtRetenues", m(i.deductions()));
                x.tag(3, "mtRevenuNetImposable", m(i.netTaxable()));
                x.tag(3, "periode", String.valueOf(i.days()));
                x.close(2, "Stagiaire");
            }
            x.close(1, "listStagiaires");
        }

        if (!payments.isEmpty()) {
            x.open(1, "listVersements");
            for (Payment p : payments) {
                x.open(2, "VersementTraitementSalaire");
                x.tag(3, "mois", String.valueOf(p.month()));
                x.tag(3, "totalVersement", m(p.total()));
                x.tag(3, "dateDerniereVersment", p.date() == null ? "" : p.date().toString());
                x.open(3, "listDetailPaiement");
                x.open(4, "DetailPaiementTraitementSalaire");
                x.tag(5, "reference", p.reference());
                x.tag(5, "totalVerse", m(p.total()));
                x.tag(5, "principal", m(p.principal()));
                x.tag(5, "penalite", m(p.penalty()));
                x.tag(5, "majorations", m(p.surcharge()));
                x.tag(5, "dateVersement", p.date() == null ? "" : p.date().toString());
                x.open(5, "refMoyenPaiement");
                x.tag(6, "code", p.method());
                x.close(5, "refMoyenPaiement");
                x.tag(5, "numQuittance", p.receipt());
                x.close(4, "DetailPaiementTraitementSalaire");
                x.close(3, "listDetailPaiement");
                x.close(2, "VersementTraitementSalaire");
            }
            x.close(1, "listVersements");
        }
        x.raw("</TraitementEtSalaire>\n");
        return x.out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

    static BigDecimal z(BigDecimal v) { return v == null ? ZERO : v; }

    /** Amounts as the example writes them: a point and two decimals. */
    static String m(BigDecimal v) { return z(v).setScale(2, RoundingMode.HALF_UP).toPlainString(); }

    private static final class X {
        final StringBuilder out = new StringBuilder();
        void raw(String s) { out.append(s); }
        void open(int depth, String name) { out.append("\t".repeat(depth)).append('<').append(name).append(">\n"); }
        void close(int depth, String name) { out.append("\t".repeat(depth)).append("</").append(name).append(">\n"); }
        void tag(int depth, String name, String value) {
            out.append("\t".repeat(depth)).append('<').append(name).append('>').append(escape(value)).append("</").append(name).append(">\n");
        }
    }

    static String escape(String v) {
        if (v == null) return "";
        StringBuilder b = new StringBuilder(v.length());
        for (char c : v.toCharArray()) {
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&apos;");
                default -> { if (c >= 0x20 || c == '\t' || c == '\n') b.append(c); }
            }
        }
        return b.toString().trim();
    }
}
