package com.bento.crm.bank.statement;

import com.bento.crm.ai.AiProperties;
import com.bento.crm.ai.ClaudeClient;
import com.bento.crm.ai.DocumentExtraction;
import com.bento.crm.ai.LlmDocumentExtractor;
import com.bento.crm.ai.PdfLayout;
import com.bento.crm.ai.PdfLayoutTest;
import com.bento.crm.ai.TextModel;
import com.bento.crm.ai.UnreadableDocumentException;
import com.bento.crm.bank.model.BankAccount;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PDF statements and invoices read by the text model alone: a server with one AI key, and it is not Claude's. */
class TextStatementReaderTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /** Answers each request with what the script returns for its text, and keeps what it was sent. */
    private static final class Scripted implements TextModel {
        final List<String> asked = new CopyOnWriteArrayList<>();
        final Function<String, Answer> script;

        Scripted(Function<String, Answer> script) { this.script = script; }

        @Override public boolean configured() { return true; }

        @Override public String modelName() { return "scripted"; }

        @Override public Answer json(String system, String user) {
            asked.add(user);
            return script.apply(user);
        }
    }

    private static TextModel.Answer answer(String json) {
        return new TextModel.Answer(json, false, 100, 50);
    }

    private PdfStatementReader reader(TextModel model) {
        AiProperties props = new AiProperties();
        return new PdfStatementReader(new ClaudeClient(props), props, mapper, new TextStatementReader(model, mapper));
    }

    @Test
    void aBankPdfIsReadWithoutClaude() throws Exception {
        byte[] pdf = PdfLayoutTest.statement(new String[][]{
                {"02/11", "VIREMENT RECU CLIENT ATLAS", "02/11", "", "4 800,00"},
                {"05/11", "PRELEVEMENT MAROC TELECOM", "05/11", "500,00", ""},
                {"12/11", "PAIEMENT CARTE", "12/11", "2 000,00", ""},
        });
        Scripted model = new Scripted(user -> answer("""
                {"bank_name": "Attijariwafa bank", "account_number": "007 780 0001234500000386 12",
                 "period_start": "2026-11-01", "period_end": "2026-11-30", "opening_balance": 10000, "closing_balance": 12300,
                 "rows": [
                  {"booking_date": "2026-11-02", "value_date": "2026-11-02", "description": "VIREMENT RECU CLIENT ATLAS", "reference": null, "debit": null, "credit": 4800, "balance": null},
                  {"booking_date": "2026-11-05", "value_date": "2026-11-05", "description": "PRELEVEMENT MAROC TELECOM", "reference": null, "debit": 500, "credit": null, "balance": null},
                  {"booking_date": "2026-11-12", "value_date": "2026-11-12", "description": "PAIEMENT CARTE", "reference": null, "debit": 2000, "credit": null, "balance": null}]}"""));
        PdfStatementReader reader = reader(model);

        assertThat(reader.available()).isTrue();
        ParsedStatement s = reader.read(pdf, "application/pdf");

        assertThat(model.asked).hasSize(1);
        // The model is sent the page as text, columns kept, never the file.
        assertThat(model.asked.get(0)).contains("Débit").contains("PRELEVEMENT MAROC TELECOM").contains("page 1 of 1");
        assertThat(s.bank()).isEqualTo(BankAccount.Bank.ATTIJARIWAFA);
        assertThat(s.accountNumber()).isEqualTo("007780000123450000038612");
        assertThat(s.rows()).extracting(r -> r.amount().intValue()).containsExactly(4800, -500, -2000);
        assertThat(s.openingBalance()).isEqualByComparingTo("10000");
        assertThat(s.closingBalance()).isEqualByComparingTo("12300");
    }

    @Test
    void aLongStatementIsReadInPartsAndPutBackInOrder() throws Exception {
        String[][] rows = new String[200][];
        for (int i = 0; i < rows.length; i++) rows[i] = new String[]{"03/11", "OPERATION " + i, "03/11", "10,00", ""};
        byte[] pdf = PdfLayoutTest.statement(rows);
        int pages = PdfLayout.pages(pdf).size();
        assertThat(pages).isGreaterThan(TextStatementReader.PAGES_PER_PART);

        Scripted model = new Scripted(user -> {
            // One row per part, named after the first page of the part, so the order can be checked.
            int first = Integer.parseInt(user.substring(user.indexOf("--- page ") + 9).split(" ")[0]);
            boolean start = first == 1, end = user.contains("NOUVEAU SOLDE AU");
            return answer("{\"bank_name\": " + (start ? "\"CIH\"" : "null") + ", \"account_number\": null, \"period_start\": null,"
                    + " \"period_end\": null, \"opening_balance\": " + (start ? "10000" : "null") + ", \"closing_balance\": "
                    + (end ? "8000" : "777") + ", \"rows\": [{\"booking_date\": \"2026-11-03\", \"value_date\": null,"
                    + " \"description\": \"PART " + first + "\", \"reference\": null, \"debit\": 10, \"credit\": null, \"balance\": null}]}");
        });
        ParsedStatement s = reader(model).read(pdf, "application/pdf");

        int parts = (pages + TextStatementReader.PAGES_PER_PART - 1) / TextStatementReader.PAGES_PER_PART;
        assertThat(model.asked).hasSize(parts);
        assertThat(s.rows()).hasSize(parts);
        assertThat(s.rows().get(0).description()).isEqualTo("PART 1");
        assertThat(s.rows().get(1).description()).isEqualTo("PART " + (1 + TextStatementReader.PAGES_PER_PART));
        // Later parts are told the heading, since only the first page prints the period and the account.
        assertThat(model.asked.stream().filter(u -> u.contains("The statement's heading")).count()).isEqualTo(parts - 1);
        assertThat(s.openingBalance()).isEqualByComparingTo("10000");
        assertThat(s.closingBalance()).isEqualByComparingTo("8000");
    }

    @Test
    void anAnswerCutShortIsRefusedRatherThanHalfImported() throws Exception {
        byte[] pdf = PdfLayoutTest.statement(new String[][]{{"02/11", "VIREMENT", "02/11", "", "1,00"}});
        Scripted model = new Scripted(user -> new TextModel.Answer("{\"rows\": [", true, 100, 8000));
        assertThatThrownBy(() -> reader(model).read(pdf, "application/pdf"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("CSV or Excel");
    }

    @Test
    void picturesAndScansAreNotSentToATextModel() {
        Scripted model = new Scripted(user -> answer("{}"));
        assertThatThrownBy(() -> reader(model).read(new byte[]{1, 2, 3}, "image/jpeg"))
                .isInstanceOf(UnreadableDocumentException.class).hasMessageContaining("picture");
        assertThatThrownBy(() -> reader(model).read("not a pdf".getBytes(), "application/pdf"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(model.asked).isEmpty();
    }

    @Test
    void aSupplierInvoicePdfIsReadWithoutClaude() throws Exception {
        byte[] pdf = PdfLayoutTest.statement(new String[][]{{"10/11", "Direction artistique", "", "", "3 000,00"}});
        Scripted model = new Scripted(user -> answer("""
                {"document_type": "vendor_invoice", "supplier_name": "Jihane Lahlou", "supplier_ice": "001 234 567 000 089",
                 "invoice_number": "2026/103", "invoice_date": "2026-11-10", "subtotal": 3000, "tax": 0, "total": 3000,
                 "confidence": 0.93, "lines": [{"description": "Direction artistique", "quantity": 1, "unit_price": 3000,
                 "vat_rate": 0, "total": 3000}]}"""));
        AiProperties props = new AiProperties();
        LlmDocumentExtractor extractor = new LlmDocumentExtractor(new ClaudeClient(props), props, mapper, model);

        assertThat(extractor.available()).isTrue();
        assertThat(extractor.modelName()).isEqualTo("scripted");
        DocumentExtraction e = extractor.extract(pdf, "application/pdf", "facture.pdf");

        assertThat(model.asked.get(0)).contains("Direction artistique").contains("facture.pdf");
        assertThat(e.supplierName()).isEqualTo("Jihane Lahlou");
        assertThat(e.supplierIce()).isEqualTo("001234567000089");
        assertThat(e.total()).isEqualByComparingTo("3000");
        assertThat(e.lines()).hasSize(1);
        assertThatThrownBy(() -> extractor.extract(new byte[]{1}, "image/png", "photo.png"))
                .isInstanceOf(UnreadableDocumentException.class);
    }
}
