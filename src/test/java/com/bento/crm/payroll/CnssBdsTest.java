package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The CNSS e-BDS file as the cahier des charges describes it: 260-character records, control sums, totals. */
class CnssBdsTest {

    static String pad(String s, int n) { return s + " ".repeat(n - s.length()); }

    /** A préétabli of December 2026 for affiliate 1234567 with two insured; the test helper the flow test reuses. */
    static String preetabli(String period6, String... insured) {
        StringBuilder b = new StringBuilder();
        b.append(pad("A00" + "00000000004242" + "A0", 260)).append('\n');
        b.append("A01" + "1234567" + period6 + pad("ATLAS TEST SARL", 40) + pad("COMMERCE", 40) + pad("12 RUE DE FES CASABLANCA", 120)
                + pad("CASABLANCA", 20) + pad("20000", 6) + "07" + "20270101" + "20270110").append('\n');
        for (String i : insured) b.append(pad(i, 260)).append('\n');
        b.append(pad("A03" + "1234567" + period6 + "000002", 260)).append('\n');
        return b.toString();
    }

    static String a02(String period6, String number, String name, String children, String afPay, String afDeduct, String afNet) {
        return "A02" + "1234567" + period6 + number + pad(name, 60) + children + afPay + afDeduct + afNet;
    }

    private static final String PRE = preetabli("202612",
            a02("202612", "123456785", "BERRADA SALMA", "02", "060000", "000000", "060000"),
            a02("202612", "112345676", "TAZI OMAR", "00", "000000", "000000", "000000"));

    @Test
    void readsThePreetabliAndWritesTheBdsTheCahierDescribes() {
        CnssBds.Preetabli pre = CnssBds.read(PRE.getBytes(StandardCharsets.US_ASCII));
        assertThat(pre.affiliate()).isEqualTo("1234567");
        assertThat(pre.period()).isEqualTo("2026-12");
        assertThat(pre.transferId()).isEqualTo("00000000004242");
        assertThat(pre.insured()).extracting(CnssBds.Insured::number).containsExactly("123456785", "112345676");
        assertThat(pre.insured().get(0).afNet()).isEqualTo(60000); // centimes

        List<CnssBds.Line> lines = List.of(
                new CnssBds.Line(false, "123456785", null, "BERRADA SALMA", 2, new BigDecimal("600.00"), BigDecimal.ZERO,
                        new BigDecimal("600.00"), BigDecimal.ZERO, 26, new BigDecimal("9100.00"), new BigDecimal("6000.00"), null),
                new CnssBds.Line(false, "112345676", null, "TAZI OMAR", 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        0, BigDecimal.ZERO, BigDecimal.ZERO, "SO"),
                new CnssBds.Line(true, null, "BE700285", "AMRANI KHADIJA", 0, null, null, null, null, 23, new BigDecimal("6603.77"),
                        new BigDecimal("6000.00"), null));
        String file = new String(CnssBds.write(pre, lines), StandardCharsets.US_ASCII);
        assertThat(file).endsWith("\n").doesNotContain("\r");
        List<String> records = List.of(file.split("\n"));
        assertThat(records).allSatisfy(r -> assertThat(r).hasSize(260));
        assertThat(records).extracting(r -> r.substring(0, 3)).containsExactly("B00", "B01", "B02", "B02", "B03", "B04", "B05", "B06");

        // B00 and B01 repeat A00 and A01.
        String[] pl = PRE.split("\n");
        assertThat(records.get(0)).isEqualTo("B00" + pl[0].substring(3, 17) + "B0" + pl[0].substring(19));
        assertThat(records.get(1).substring(3)).isEqualTo(pl[1].substring(3));

        // B02: number, name, children, AF, days, salaries in centimes, situation, control sum (règle x).
        String b02 = records.get(2);
        assertThat(b02.substring(16, 25)).isEqualTo("123456785");
        assertThat(b02.substring(25, 85).trim()).isEqualTo("BERRADA SALMA");
        assertThat(b02.substring(111, 113)).isEqualTo("26");
        assertThat(b02.substring(113, 126)).isEqualTo("0000000910000");
        assertThat(b02.substring(126, 135)).isEqualTo("000600000");
        assertThat(b02.substring(135, 137)).isEqualTo("  ");
        long ctr1 = 123456785L + 0 + 26 + 910000 + 600000;
        assertThat(Long.parseLong(b02.substring(137, 156))).isEqualTo(ctr1);
        String b02so = records.get(3);
        assertThat(b02so.substring(135, 137)).isEqualTo("SO");
        long ctr2 = 112345676L + 1; // rank of SO
        assertThat(Long.parseLong(b02so.substring(137, 156))).isEqualTo(ctr2);

        // B03 totals of the B02 (règles a to k).
        String b03 = records.get(4);
        assertThat(b03.substring(16, 22)).isEqualTo("000002");
        assertThat(Long.parseLong(b03.substring(22, 28))).isEqualTo(2); // children
        assertThat(Long.parseLong(b03.substring(64, 79))).isEqualTo(123456785L + 112345676L);
        assertThat(Long.parseLong(b03.substring(125, 144))).isEqualTo(ctr1 + ctr2);

        // B04: the entrant known by CIN, with 0 as insured number (règle z), and B05/B06 totals.
        String b04 = records.get(5);
        assertThat(b04.substring(16, 25)).isEqualTo("000000000");
        assertThat(b04.substring(85, 93)).isEqualTo("BE700285");
        long ctr3 = 23 + 660377 + 600000;
        assertThat(Long.parseLong(b04.substring(117, 136))).isEqualTo(ctr3);
        String b06 = records.get(7);
        assertThat(b06.substring(16, 22)).isEqualTo("000003");
        assertThat(Long.parseLong(b06.substring(43, 58))).isEqualTo(910000 + 660377);
        assertThat(Long.parseLong(b06.substring(71, 90))).isEqualTo(ctr1 + ctr2 + ctr3);
        assertThat(CnssBds.fileName("1234567", "2026-12")).isEqualTo("DS_1234567_122026.txt");
    }

    @Test
    void withoutEntrantsOneEmptyB04IsWritten() {
        CnssBds.Preetabli pre = CnssBds.read(PRE.getBytes(StandardCharsets.US_ASCII));
        String file = new String(CnssBds.write(pre, List.of()), StandardCharsets.US_ASCII);
        String b04 = file.split("\n")[3];
        assertThat(b04).startsWith("B04" + "1234567" + "202612" + "         ");
        assertThat(b04.substring(25, 93).trim()).isEmpty();
        assertThat(b04.substring(93, 136)).matches("0+");
        assertThat(b04.substring(136).trim()).isEmpty();
        assertThat(file.split("\n")[4].substring(16, 22)).isEqualTo("000000");
    }

    @Test
    void checksKeysAndRefusesWhatIsNotAPreetabli() {
        assertThat(CnssBds.validAffiliate("1234567")).isTrue();
        assertThat(CnssBds.validAffiliate("1234568")).isFalse();
        assertThat(CnssBds.validInsured("123456785")).isTrue();
        assertThat(CnssBds.validInsured("112345676")).isTrue();
        assertThat(CnssBds.validInsured("223456785")).isFalse(); // must start with 1
        assertThat(CnssBds.validInsured("123456786")).isFalse();
        assertThat(CnssBds.ascii("Benjelloun-Éloïse d'Anfa")).isEqualTo("BENJELLOUN ELOISE D ANFA");
        assertThatThrownBy(() -> CnssBds.read("hello\n".getBytes())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("260");
        assertThatThrownBy(() -> CnssBds.read((pad("A03", 260) + "\n").getBytes())).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("A00");
        assertThatThrownBy(() -> CnssBds.n(12345, 4)).isInstanceOf(IllegalArgumentException.class);
    }
}
