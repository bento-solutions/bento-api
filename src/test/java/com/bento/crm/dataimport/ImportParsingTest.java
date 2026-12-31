package com.bento.crm.dataimport;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Reading a file and its cells: separators, quotes, encodings, and the ways dates, times and figures are written. */
class ImportParsingTest {

    private static ImportFileReader.Table csv(String text) {
        return ImportFileReader.read("f.csv", text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void theSeparatorIsTheOneOfTheTitleLine() {
        assertThat(csv("a;b;c\n1;2,5;3\n").lines().get(0).cells()).containsExactly("1", "2,5", "3");
        assertThat(csv("a,b,c\n1,\"2,5\",3\n").lines().get(0).cells()).containsExactly("1", "2,5", "3");
        assertThat(csv("a\tb\n1\t2;3\n").lines().get(0).cells()).containsExactly("1", "2;3");
        assertThat(csv("only\nvalue\n").headers()).containsExactly("only");
    }

    @Test
    void quotedCellsKeepSeparatorsQuotesAndLineBreaks() {
        ImportFileReader.Table t = csv("name;note\r\n\"Dupont; fils\";\"said \"\"yes\"\"\nthen left\"\r\n");
        assertThat(t.lines()).hasSize(1);
        assertThat(t.lines().get(0).cells()).containsExactly("Dupont; fils", "said \"yes\"\nthen left");
    }

    @Test
    void emptyLinesAreSkippedAndLineNumbersAreThoseOfTheFile() {
        ImportFileReader.Table t = csv("\n\nname;city\n\nAtlas;Rabat\n;;\nBeta;Fès\n");
        assertThat(t.headers()).containsExactly("name", "city");
        assertThat(t.lines()).extracting(ImportFileReader.Line::number).containsExactly(5, 7);
        assertThat(t.lines().get(1).cell(1)).isEqualTo("Fès");
        assertThat(t.lines().get(1).cell(9)).isEmpty();
    }

    @Test
    void filesWithNothingToImportAreRefused() {
        assertThatThrownBy(() -> csv("")).isInstanceOf(ImportException.class).hasMessage("emptyFile");
        assertThatThrownBy(() -> csv("name;city\n")).isInstanceOf(ImportException.class).hasMessage("noRows");
        assertThatThrownBy(() -> ImportFileReader.read("f.pdf", new byte[] {1})).isInstanceOf(ImportException.class).hasMessage("fileType");
        StringBuilder big = new StringBuilder("name\n");
        for (int i = 0; i <= ImportFileReader.MAX_ROWS; i++) big.append("n").append(i).append('\n');
        assertThatThrownBy(() -> csv(big.toString())).isInstanceOf(ImportException.class).hasMessage("tooManyRows");
    }

    @Test
    void aSeparatorLineIsObeyedAndIsNotTheTitleLine() {
        ImportFileReader.Table t = csv("sep=;\r\nname;city\r\nAtlas, SARL;Rabat\r\n");
        assertThat(t.headers()).containsExactly("name", "city");
        assertThat(t.lines().get(0).cells()).containsExactly("Atlas, SARL", "Rabat");
        assertThat(t.lines().get(0).number()).isEqualTo(3);
        // It wins over what the title line looks like, whatever its case, quotes or trailing separators.
        assertThat(csv("SEP=,\nname;x,city\nAtlas,Rabat\n").headers()).containsExactly("name;x", "city");
        assertThat(csv("\"sep=;\";;\nname;city\nAtlas;Rabat\n").headers()).containsExactly("name", "city");
        assertThat(csv("sep=\t\nname\tcity\nAtlas\tRabat\n").lines().get(0).cells()).containsExactly("Atlas", "Rabat");
        // With a byte order mark in front, as Excel's own "CSV UTF-8" has.
        assertThat(csv("\uFEFFsep=;\nname;city\nAtlas;Rabat\n").headers()).containsExactly("name", "city");
        // Only a first line: a cell that merely starts with those letters is data.
        assertThat(csv("name;city\nsep=;\n").lines().get(0).cells().get(0)).isEqualTo("sep=");
        assertThat(csv("separator;city\nAtlas;Rabat\n").headers()).containsExactly("separator", "city");
    }

    @Test
    void theFilesHandedOutAreUtf16WithTabsAndReadBackAsTheyWere() {
        List<String> titles = List.of("Nom", "Société", "الملاحظات");
        List<List<String>> rows = List.of(
                List.of("Hôtel \"Les Amandiers\"", "Atlas; Négoce, SARL", "محمد العلوي"),
                List.of("two\nlines", "a\tb", ""));
        byte[] file = ImportFileWriter.csv(titles, rows, false);

        // What Excel needs to open it in columns on any PC: the UTF-16 byte order mark, then tabs between quoted cells.
        assertThat(java.util.Arrays.copyOf(file, 2)).containsExactly(0xFF, 0xFE);
        assertThat(ImportFileWriter.written(file)).isTrue();
        assertThat(ImportFileWriter.written("\uFEFFNom;x".getBytes(StandardCharsets.UTF_8))).isFalse();
        String text = new String(file, StandardCharsets.UTF_16LE);
        assertThat(text).startsWith("\uFEFF\"Nom\"\t\"Société\"\t\"الملاحظات\"\r\n").doesNotContain(";\"").doesNotContain("sep=");

        ImportFileReader.Table back = ImportFileReader.read("sample.csv", file);
        assertThat(back.headers()).containsExactlyElementsOf(titles);
        assertThat(back.lines().get(0).cells()).containsExactlyElementsOf(rows.get(0));
        // A tab inside a cell would open as one more column: it is written as a space.
        assertThat(back.lines().get(1).cells()).containsExactly("two\nlines", "a b", "");
    }

    @Test
    void theFileExcelSavesBackIsRead() {
        // Excel keeps UTF-16 and tabs on a plain Save, and quotes only the cells that need it.
        String saved = "Nom\tSociété\tNotes\r\nSalma Bénnani\t\"Atlas; SARL, Fès\"\tمحمد\r\n";
        byte[] bytes = ("\uFEFF" + saved).getBytes(StandardCharsets.UTF_16LE);
        ImportFileReader.Table t = ImportFileReader.read("sample.csv", bytes);
        assertThat(t.headers()).containsExactly("Nom", "Société", "Notes");
        assertThat(t.lines().get(0).cells()).containsExactly("Salma Bénnani", "Atlas; SARL, Fès", "محمد");
    }

    @Test
    void theGuardOfAnErrorFileIsPutBackOnTheWayOut() {
        byte[] file = ImportFileWriter.csv(List.of("Phone"), List.of(List.of("+212 600"), List.of("=SUM(A1)"), List.of("Abbas")), true);
        assertThat(new String(file, StandardCharsets.UTF_16LE)).contains("\"'+212 600\"").contains("\"'=SUM(A1)\"").contains("\"Abbas\"");
        assertThat(ImportFileReader.read("e.csv", file).lines().get(0).cells()).containsExactly("+212 600");
    }

    @Test
    void theGuardOfAnErrorFileIsTakenOffAgain() {
        assertThat(ImportFileReader.clean("'+212 600 000 000")).isEqualTo("+212 600 000 000");
        assertThat(ImportFileReader.clean("'=SUM(A1)")).isEqualTo("=SUM(A1)");
        assertThat(ImportFileReader.clean("'Abbas")).isEqualTo("'Abbas");
        assertThat(ImportFileReader.clean("  x\u00A0")).isEqualTo("x");
    }

    @Test
    void encodings() {
        assertThat(ImportFileReader.decode("Fès".getBytes(StandardCharsets.UTF_8))).isEqualTo("Fès");
        assertThat(ImportFileReader.decode("Fès".getBytes(java.nio.charset.Charset.forName("windows-1252")))).isEqualTo("Fès");
        byte[] utf16 = "\uFEFFFès".getBytes(StandardCharsets.UTF_16LE);
        assertThat(ImportFileReader.decode(utf16)).isEqualTo("Fès");
    }

    @Test
    void dates() {
        LocalDate d = LocalDate.of(2027, 1, 15);
        for (String s : List.of("15/01/2027", "15-01-2027", "15.01.2027", "15/1/27", "2027-01-15", "2027-01-15 09:30", "2027-1-15")) {
            assertThat(ImportRow.parseDate(s)).as(s).isEqualTo(d);
        }
        for (String s : List.of("31/02/2027", "2027-13-01", "15 janvier", "01/2027", "tomorrow")) {
            assertThat(ImportRow.parseDate(s)).as(s).isNull();
        }
    }

    @Test
    void times() {
        assertThat(ImportRow.parseTime("14:30")).isEqualTo(LocalTime.of(14, 30));
        assertThat(ImportRow.parseTime("9:05")).isEqualTo(LocalTime.of(9, 5));
        assertThat(ImportRow.parseTime("14h30")).isEqualTo(LocalTime.of(14, 30));
        assertThat(ImportRow.parseTime("14h")).isEqualTo(LocalTime.of(14, 0));
        assertThat(ImportRow.parseTime("14:30:00")).isEqualTo(LocalTime.of(14, 30));
        assertThat(ImportRow.parseTime("2:30 pm")).isEqualTo(LocalTime.of(14, 30));
        assertThat(ImportRow.parseTime("12:15 AM")).isEqualTo(LocalTime.of(0, 15));
        assertThat(ImportRow.parseTime("2027-01-15 09:30")).isEqualTo(LocalTime.of(9, 30));
        for (String s : List.of("25:00", "10:75", "noon", "14", "13:00 pm")) assertThat(ImportRow.parseTime(s)).as(s).isNull();
    }

    @Test
    void figures() {
        assertThat(ImportRow.parseNumber("1234.5")).isEqualByComparingTo("1234.5");
        assertThat(ImportRow.parseNumber("1 234,50")).isEqualByComparingTo("1234.50");
        assertThat(ImportRow.parseNumber("1\u202F234,50 MAD")).isEqualByComparingTo("1234.50");
        assertThat(ImportRow.parseNumber("1.234,50")).isEqualByComparingTo("1234.50");
        assertThat(ImportRow.parseNumber("1,234.50")).isEqualByComparingTo("1234.50");
        assertThat(ImportRow.parseNumber("12,5")).isEqualByComparingTo("12.5");
        assertThat(ImportRow.parseNumber("-3")).isEqualByComparingTo(new BigDecimal("-3"));
        assertThat(ImportRow.parseNumber("20 %")).isEqualByComparingTo("20");
        for (String s : List.of("douze", "1,2,3", "12.5.1", "", "MAD")) assertThat(ImportRow.parseNumber(s)).as(s).isNull();
    }

    @Test
    void columnTitlesAreRecognisedWhateverTheirCaseAccentsOrLanguage() {
        ImportColumn phone = ImportColumn.text("phone", false, 50, "Phone", "Téléphone", "الهاتف", "tel");
        for (String h : List.of("Phone", "TELEPHONE", "téléphone ", "Tel.", "الهاتف", "phone")) assertThat(phone.named(h)).as(h).isTrue();
        for (String h : List.of("", "Phone 2", "Mobile")) assertThat(phone.named(h)).as(h).isFalse();
    }
}
