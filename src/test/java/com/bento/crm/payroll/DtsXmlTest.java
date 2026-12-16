package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The DTS (ex 9421) XML as the Simpl-IR EDI cahier V5.1 and its example lay it out. */
class DtsXmlTest {

    private static BigDecimal d(String v) { return new BigDecimal(v); }

    private static String text(Document doc, String tag) {
        return doc.getElementsByTagName(tag).item(0).getTextContent();
    }

    @Test
    void writesHeaderTotalsEmployeesInternsAndPayments() throws Exception {
        DtsXml.Header h = new DtsXml.Header("12345678", "Atlas & Fils SARL", 2026, "141.00.00", "12 rue de Fès", "1234567", "98765", "55555",
                "0522000000", "rh@example.test", 3);
        DtsXml.Permanent salma = new DtsXml.Permanent("BERRADA", "Salma", "Casablanca", "BE100200", "123456785", d("109200"), d("120000"), 312,
                d("4800"), BigDecimal.ZERO, 2, BigDecimal.ZERO, BigDecimal.ZERO, d("115200"), d("40320"), d("3225.60"), d("2600"),
                d("69054.40"), d("46145.60"), d("9000"), "M", "TPP.35.2009", List.of(new DtsXml.Exempt("NAT_ELEM_EXO_14", d("4800"))));
        DtsXml.Intern stg = new DtsXml.Intern("TAZI", "Omar", null, "BK300400", null, d("12000"), d("600"), BigDecimal.ZERO, d("12000"), 120);
        DtsXml.Payment jan = new DtsXml.Payment(1, "REF-01", d("750"), null, null, LocalDate.of(2026, 2, 20), "SIR", "Q-001");

        byte[] xml = DtsXml.write(h, List.of(salma), List.of(stg), List.of(jan));
        String s = new String(xml, StandardCharsets.UTF_8);
        assertThat(s).startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<TraitementEtSalaire ")
                .contains("xsi:noNamespaceSchemaLocation=\"traitementSalaire.xsd\"")
                .contains("Atlas &amp; Fils SARL");

        var f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        Element root = doc.getDocumentElement();
        assertThat(root.getTagName()).isEqualTo("TraitementEtSalaire");
        assertThat(text(doc, "identifiantFiscal")).isEqualTo("12345678");
        assertThat(text(doc, "exerciceFiscalDu")).isEqualTo("2026-01-01");
        assertThat(text(doc, "exerciceFiscalAu")).isEqualTo("2026-12-31");
        assertThat(((Element) doc.getElementsByTagName("commune").item(0)).getElementsByTagName("code").item(0).getTextContent())
                .isEqualTo("141.00.00");
        assertThat(text(doc, "nbrPersoPermanent")).isEqualTo("1");
        assertThat(text(doc, "nbrStagiaires")).isEqualTo("1");
        assertThat(text(doc, "totalMtRevenuBrutImposablePP")).isEqualTo("115200.00");
        assertThat(text(doc, "totalMtIrPrelevePP")).isEqualTo("9000.00");
        assertThat(text(doc, "totalMtBrutIndemnitesSTG")).isEqualTo("600.00");
        assertThat(text(doc, "montantPermanent")).isEqualTo("120000.00");
        assertThat(text(doc, "montantStagiaire")).isEqualTo("12600.00");
        assertThat(text(doc, "totalSommePayeRTS")).isEqualTo("132600.00");

        Element pp = (Element) doc.getElementsByTagName("PersonnelPermanent").item(0);
        assertThat(pp.getElementsByTagName("mtFraisProfess").item(0).getTextContent()).isEqualTo("40320.00");
        assertThat(((Element) pp.getElementsByTagName("refSituationFamiliale").item(0)).getTextContent().trim()).isEqualTo("M");
        assertThat(((Element) pp.getElementsByTagName("refTaux").item(0)).getTextContent().trim()).isEqualTo("TPP.35.2009");
        Element ex = (Element) pp.getElementsByTagName("ElementExonerePP").item(0);
        assertThat(ex.getElementsByTagName("montantExonere").item(0).getTextContent()).isEqualTo("4800.00");
        assertThat(ex.getElementsByTagName("code").item(0).getTextContent()).isEqualTo("NAT_ELEM_EXO_14");

        Element v = (Element) doc.getElementsByTagName("VersementTraitementSalaire").item(0);
        assertThat(v.getElementsByTagName("mois").item(0).getTextContent()).isEqualTo("1");
        assertThat(v.getElementsByTagName("totalVersement").item(0).getTextContent()).isEqualTo("750.00");
        assertThat(v.getElementsByTagName("dateVersement").item(0).getTextContent()).isEqualTo("2026-02-20");
        assertThat(v.getElementsByTagName("numQuittance").item(0).getTextContent()).isEqualTo("Q-001");
        assertThat(DtsXml.fileName("1234-5678", 2026)).isEqualTo("DTS_12345678_2026.xml");
    }

    @Test
    void leavesOutEmptyListsButKeepsThePermanentOne() {
        DtsXml.Header h = new DtsXml.Header("1", "X", 2026, "141.00.00", null, null, null, null, null, null, 0);
        String s = new String(DtsXml.write(h, List.of(), List.of(), List.of()), StandardCharsets.UTF_8);
        assertThat(s).contains("<listPersonnelPermanent").doesNotContain("listStagiaires").doesNotContain("listVersements")
                .doesNotContain("listElementsExonere");
    }
}
