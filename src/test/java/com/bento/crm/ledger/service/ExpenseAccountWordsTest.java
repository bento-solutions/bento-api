package com.bento.crm.ledger.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** The account a bill's words point to, and no account when they point nowhere or several ways. */
class ExpenseAccountWordsTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "Prestation de direction artistique et conception visuelle pour solution logicielle ERP | 6136",
            "Honoraires d'avocat | 6136",
            "Loyer décembre 2026 | 6131",
            "Ramettes A4 | 6125",
            "Électricité bureau | 6125",
            "Campagne Google Ads | 6144",
            "Fibre et téléphonie | 6145",
            "Prestation | -",
            "Loyer et honoraires | -",
            "Designation : article divers | -",
            "'' | -",
    })
    void wordsPointToAnAccount(String text, String code) {
        assertThat(ExpenseAccountService.codeFor(text)).isEqualTo(code);
    }
}
