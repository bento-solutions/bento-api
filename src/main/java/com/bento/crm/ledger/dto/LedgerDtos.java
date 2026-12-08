package com.bento.crm.ledger.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Request and response shapes of the general ledger (camelCase, like the bank and expense DTOs). */
public final class LedgerDtos {

    private LedgerDtos() {}

    // Accounts

    public record Account(UUID id, String code, String name, int accountClass, String kind, boolean active,
                          boolean system, boolean used, BigDecimal balance) {}

    public record AccountCreate(@NotBlank @Pattern(regexp = "^[1-8][0-9]{3,9}$",
                                        message = "must be 4 to 10 digits starting with 1 to 8") String code,
                                @NotBlank @Size(max = 160) String name) {}

    public record AccountUpdate(@Size(min = 1, max = 160) String name, Boolean active) {}

    // Journals

    public record Journal(UUID id, String code, String name, String kind) {}

    // Cost centers

    public record CostCenter(UUID id, String code, String name, boolean active, UUID missionId, String missionName) {}

    public record CostCenterCreate(@NotBlank @Size(max = 20) String code, @NotBlank @Size(max = 160) String name,
                                   UUID missionId) {}

    /**
     * Partial update. A record cannot tell an absent {@code missionId} from an explicit null, so
     * this one is a class: {@code "missionId": null} unlinks the mission, leaving it out keeps it.
     */
    @Getter
    public static final class CostCenterUpdate {
        @Size(min = 1, max = 160)
        private String name;
        private Boolean active;
        private UUID missionId;
        @JsonIgnore
        private boolean missionIdPresent;

        @JsonSetter("name")
        public void setName(String name) { this.name = name; }

        @JsonSetter("active")
        public void setActive(Boolean active) { this.active = active; }

        @JsonSetter("missionId")
        public void setMissionId(UUID missionId) {
            this.missionId = missionId;
            this.missionIdPresent = true;
        }
    }

    // Entries

    /** An entry line, with its analytic dimensions (V49) and their display names. */
    public record Line(UUID id, int lineNo, UUID accountId, String accountCode, String accountName, UUID partnerId,
                       String partnerName, UUID costCenterId, String costCenterCode, String label, BigDecimal debit,
                       BigDecimal credit, UUID missionId, String missionName, UUID dealId, String dealName,
                       UUID customerId, String customerName, UUID vendorId, String vendorName) {}

    public record Entry(UUID id, String number, UUID journalId, String journalCode, LocalDate entryDate,
                        String description, String sourceType, UUID sourceId, String sourceLabel, UUID reversalOfId,
                        UUID reversedById, BigDecimal totalDebit, BigDecimal totalCredit, String postedBy,
                        Instant createdAt, List<Line> lines) {}

    public record EntryLineRequest(@NotNull UUID accountId, UUID partnerId, UUID costCenterId,
                                   @Size(max = 255) String label, BigDecimal debit, BigDecimal credit) {}

    public record EntryCreate(UUID journalId, @NotNull LocalDate entryDate, @NotBlank @Size(max = 255) String description,
                              @NotNull @Valid List<EntryLineRequest> lines) {}

    public record ReverseRequest(LocalDate entryDate, @Size(max = 255) String description) {}

    // Reports

    public record GeneralLedger(LocalDate from, LocalDate to, List<GeneralLedgerAccount> accounts) {}

    public record GeneralLedgerAccount(UUID accountId, String code, String name, BigDecimal openingBalance,
                                       List<GeneralLedgerLine> lines, BigDecimal totalDebit, BigDecimal totalCredit,
                                       BigDecimal closingBalance) {}

    public record GeneralLedgerLine(UUID entryId, String entryNumber, String journalCode, LocalDate entryDate,
                                    String label, String partnerName, String costCenterCode, BigDecimal debit,
                                    BigDecimal credit, BigDecimal balance, UUID costCenterId, UUID missionId,
                                    String missionName, UUID dealId, String dealName, UUID customerId,
                                    String customerName, UUID vendorId, String vendorName) {}

    /**
     * Filters on an entry line's analytic dimensions and cost center, for the general ledger, the
     * entries list and the trial balance. Null fields do not filter.
     */
    public record LineFilter(UUID missionId, UUID dealId, UUID customerId, UUID vendorId, UUID costCenterId) {
        public static final LineFilter NONE = new LineFilter(null, null, null, null, null);

        public boolean isEmpty() {
            return missionId == null && dealId == null && customerId == null && vendorId == null && costCenterId == null;
        }

        /** Appends " AND alias.column = ?" for each set field. */
        public void appendTo(StringBuilder sql, List<Object> params, String alias) {
            add(sql, params, alias, "mission_id", missionId);
            add(sql, params, alias, "deal_id", dealId);
            add(sql, params, alias, "customer_id", customerId);
            add(sql, params, alias, "vendor_id", vendorId);
            add(sql, params, alias, "cost_center_id", costCenterId);
        }

        private static void add(StringBuilder sql, List<Object> params, String alias, String column, UUID value) {
            if (value == null) return;
            sql.append(" AND ").append(alias).append('.').append(column).append(" = ?");
            params.add(value);
        }
    }

    public record TrialBalance(LocalDate from, LocalDate to, List<TrialBalanceRow> rows, TrialBalanceTotals totals) {}

    public record TrialBalanceRow(UUID accountId, String code, String name, int accountClass, BigDecimal openingDebit,
                                  BigDecimal openingCredit, BigDecimal periodDebit, BigDecimal periodCredit,
                                  BigDecimal closingDebit, BigDecimal closingCredit) {}

    public record TrialBalanceTotals(BigDecimal openingDebit, BigDecimal openingCredit, BigDecimal periodDebit,
                                     BigDecimal periodCredit, BigDecimal closingDebit, BigDecimal closingCredit) {}

    // Posting setup (phase 2)

    public record PostingSetup(List<PartnerGroup> partnerGroups, List<Group> businessGroups, List<Group> productGroups,
                               List<GeneralSetupRow> generalSetup, List<VatSetupRow> vatSetup,
                               List<BankAccountRow> bankAccounts, UUID cashAccountId, String cashAccountCode,
                               List<CategoryRow> bankCategories, List<CategoryRow> expenseCategories,
                               LocalDate startDate, String bankPostingMode,
                               /** A payroll run exists: SALARIES and SOCIAL_CHARGES bank lines clear 4432 and 4441. */
                               boolean payrollActive) {}

    public record PartnerGroup(UUID id, String code, String name, String side, UUID accountId, String accountCode,
                               @JsonProperty("isDefault") boolean isDefault) {}

    /**
     * A business or product posting group. Product groups carry {@code vatCode}; business groups
     * carry {@code vatRule} (STANDARD or EXEMPT) and {@code exemptVatCode}.
     */
    public record Group(UUID id, String code, String name, @JsonProperty("isDefault") boolean isDefault,
                        String vatCode, String vatRule, String exemptVatCode) {}

    public record GeneralSetupRow(UUID id, UUID businessGroupId, UUID productGroupId, UUID salesAccountId,
                                  String salesAccountCode, UUID purchaseAccountId, String purchaseAccountCode) {}

    public record VatSetupRow(UUID id, String code, String name, BigDecimal rate, UUID collectedAccountId,
                              String collectedAccountCode, UUID recoverableAccountId, String recoverableAccountCode,
                              boolean exempt, String mention) {}

    public record BankAccountRow(UUID bankAccountId, String bankAccountName, UUID accountId, String accountCode) {}

    public record CategoryRow(String category, UUID accountId, String accountCode) {}

    public record PartnerGroupCreate(@NotBlank @Size(max = 20) String code, @NotBlank @Size(max = 160) String name,
                                     @NotBlank String side, @NotNull UUID accountId) {}

    public record PartnerGroupUpdate(@Size(min = 1, max = 160) String name, UUID accountId,
                                     @JsonProperty("isDefault") Boolean isDefault) {}

    public record GroupCreate(@NotBlank @Size(max = 20) String code, @NotBlank @Size(max = 160) String name) {}

    /**
     * Partial update of a business or product group. {@code vatCode} applies to product groups,
     * {@code vatRule} and {@code exemptVatCode} to business groups. A class rather than a record so
     * an explicit {@code "vatCode": null} (back to no code) differs from leaving it out.
     */
    @Getter
    public static final class GroupUpdate {
        @Size(min = 1, max = 160)
        private String name;
        private Boolean isDefault;
        private String vatCode;
        @JsonIgnore
        private boolean vatCodePresent;
        private String vatRule;
        private String exemptVatCode;
        @JsonIgnore
        private boolean exemptVatCodePresent;

        public GroupUpdate() {}

        public GroupUpdate(String name, Boolean isDefault) {
            this.name = name;
            this.isDefault = isDefault;
        }

        @JsonSetter("name")
        public void setName(String name) { this.name = name; }

        @JsonSetter("isDefault")
        public void setIsDefault(Boolean isDefault) { this.isDefault = isDefault; }

        public Boolean isDefault() { return isDefault; }

        public String name() { return name; }

        @JsonSetter("vatCode")
        public void setVatCode(String vatCode) {
            this.vatCode = vatCode;
            this.vatCodePresent = true;
        }

        @JsonSetter("vatRule")
        public void setVatRule(String vatRule) { this.vatRule = vatRule; }

        @JsonSetter("exemptVatCode")
        public void setExemptVatCode(String exemptVatCode) {
            this.exemptVatCode = exemptVatCode;
            this.exemptVatCodePresent = true;
        }
    }

    public record GeneralSetupUpdate(UUID salesAccountId, UUID purchaseAccountId) {}

    /** {@code mention}: an empty string clears it; left out keeps it. */
    public record VatSetupUpdate(UUID collectedAccountId, UUID recoverableAccountId, @Size(max = 500) String mention) {}

    public record BankPostingModeUpdate(@NotBlank String mode) {}

    // VAT determination (phase 3)

    /** {@code rate} is a percentage, like the VAT setup's (20 for TVA20). */
    public record VatDetermination(String vatCode, BigDecimal rate, boolean exempt, String mention) {}

    public record AccountAssignment(@NotNull UUID accountId) {}

    public record StartDateUpdate(@NotNull LocalDate startDate) {}

    /** posted: documents that had no entry; updated: stale entries reversed and re-posted; skipped: already right. */
    public record RepostResult(int posted, int updated, int skipped, List<RepostError> errors) {}

    public record RepostError(String sourceType, UUID sourceId, String label, String message) {}
}
