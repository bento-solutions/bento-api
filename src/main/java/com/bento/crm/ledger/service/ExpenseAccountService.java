package com.bento.crm.ledger.service;

import com.bento.crm.ledger.model.LedgerAccount;
import com.bento.crm.ledger.repository.LedgerAccountRepository;
import com.bento.crm.partner.model.Partner;
import com.bento.crm.partner.repository.PartnerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Which expense account (class 6) a supplier bill goes to: the account chosen for the bill, else
 * the supplier's usual one. {@link #suggest} proposes one for a bill that has neither, from its
 * supplier, then from the words of its lines; it returns nothing rather than a guess when the
 * words point to several accounts.
 */
@Service
@RequiredArgsConstructor
public class ExpenseAccountService {

    private static final short EXPENSE_CLASS = 6;

    private final LedgerAccountRepository accountRepository;
    private final LedgerSetupService setup;
    private final PartnerRepository partnerRepository;
    private final JdbcTemplate jdbc;

    public record ExpenseAccount(UUID id, String code, String name) {
        static ExpenseAccount of(LedgerAccount a) {
            return new ExpenseAccount(a.getId(), a.getCode(), a.getName());
        }

        public String label() {
            return code + " " + name;
        }
    }

    /** @param source SUPPLIER (the supplier's usual account) or TEXT (the words of the bill) */
    public record Suggestion(UUID id, String code, String name, String source) {
    }

    /** Words (accents and case removed) that name a kind of expense, by account number. */
    private static final Map<String, Pattern> WORDS = words(
            "6125", "fournitures?|papeterie|ramettes?|toners?|cartouches?|consommables?|electricite|eau potable|lydec|redal"
                    + "|amendis|carburants?|gasoil|gazole|essence",
            "6126", "sous[- ]traitance|sous[- ]traitants?|subcontract\\w*|travaux|etudes? techniques?",
            "6131", "loyers?|bail|locations?|coworking|rent|rental",
            "6136", "honoraires?|avocats?|notaires?|fiduciaires?|comptables?|expertises?|consulting|consultants?|consultance"
                    + "|audits?|juridiques?|freelances?|direction artistique|conception visuelle|conception graphique|graphistes?"
                    + "|graphisme|design|designers?|traductions?|architectes?|legal fees?|accounting services?",
            "6142", "transports?|livraisons?|frets?|coursiers?|messagerie|shipping",
            "6143", "hotels?|hebergement hotelier|restaurants?|restauration|repas|billets? (?:d )?avion|oncf|taxis?|deplacements?",
            "6144", "publicites?|publicitaires?|marketing|sponsoring|advertising|google ads|meta ads|facebook ads|flyers?|affiches?",
            "6145", "telephon\\w*|telecom\\w*|internet|fibre|abonnement mobile|inwi|affranchissement|timbres? poste",
            "6147", "frais bancaires?|commissions? bancaires?|bank fees?");

    private static Map<String, Pattern> words(String... kv) {
        Map<String, Pattern> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], Pattern.compile("\\b(?:" + kv[i + 1] + ")\\b"));
        }
        return m;
    }

    /** The active expense accounts, by number. */
    @Transactional
    public List<ExpenseAccount> options(UUID orgId) {
        setup.ensure(orgId);
        return accountRepository.findAll(orgId, false).stream()
                .filter(a -> a.getAccountClass() == EXPENSE_CLASS).map(ExpenseAccount::of).toList();
    }

    /** Every expense account, inactive ones included, to name the account of existing bills. */
    public Map<UUID, ExpenseAccount> byId(UUID orgId) {
        Map<UUID, ExpenseAccount> m = new HashMap<>();
        accountRepository.findAll(orgId, true).stream().filter(a -> a.getAccountClass() == EXPENSE_CLASS)
                .forEach(a -> m.put(a.getId(), ExpenseAccount.of(a)));
        return m;
    }

    /** Refuses an account that is not one of the organization's active expense accounts. */
    @Transactional
    public ExpenseAccount require(UUID orgId, UUID accountId) {
        setup.ensure(orgId);
        return usable(accountRepository.findByOrganizationIdAndId(orgId, accountId), "This account");
    }

    /** The account with this number, refused as {@link #require} does. */
    @Transactional
    public ExpenseAccount requireCode(UUID orgId, String code) {
        setup.ensure(orgId);
        return usable(accountRepository.findByOrganizationIdAndCode(orgId, code.trim()), "Account " + code.trim());
    }

    private static ExpenseAccount usable(Optional<LedgerAccount> account, String what) {
        LedgerAccount a = account.orElseThrow(() -> new IllegalArgumentException(what + " is not in the chart of accounts"));
        if (a.getAccountClass() != EXPENSE_CLASS) {
            throw new IllegalArgumentException(a.getCode() + " is not an expense account: choose one of class 6");
        }
        if (!a.isActive()) {
            throw new IllegalArgumentException("Account " + a.getCode() + " is inactive");
        }
        return ExpenseAccount.of(a);
    }

    /** The account this supplier's bills usually go to, while it is still active. */
    public Optional<ExpenseAccount> supplierAccount(UUID orgId, UUID partnerId) {
        if (partnerId == null) return Optional.empty();
        return jdbc.query("SELECT a.id, a.code, a.name FROM partner p"
                        + " JOIN ledger_account a ON a.organization_id = p.organization_id AND a.id = p.expense_account_id"
                        + " WHERE p.organization_id = ? AND p.id = ? AND p.type = 'VENDOR'"
                        + " AND a.is_active AND a.deleted_at IS NULL",
                (rs, n) -> new ExpenseAccount(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)),
                orgId, partnerId).stream().findFirst();
    }

    /**
     * Keeps an account as the supplier's usual one.
     *
     * @param replace whether it takes the place of one already kept
     */
    @Transactional
    public void remember(UUID orgId, UUID partnerId, UUID accountId, boolean replace) {
        if (partnerId == null || accountId == null) return;
        partnerRepository.findByOrganizationIdAndId(orgId, partnerId)
                .filter(p -> p.getType() == Partner.PartnerType.VENDOR && (replace || p.getExpenseAccountId() == null))
                .ifPresent(p -> {
                    p.setExpenseAccountId(accountId);
                    partnerRepository.save(p);
                });
    }

    /** The supplier's usual account, else the one account the text points to. */
    @Transactional
    public Optional<Suggestion> suggest(UUID orgId, UUID partnerId, String text) {
        Optional<ExpenseAccount> usual = supplierAccount(orgId, partnerId);
        if (usual.isPresent()) {
            return usual.map(a -> new Suggestion(a.id(), a.code(), a.name(), "SUPPLIER"));
        }
        String code = codeFor(text);
        if (code == null) return Optional.empty();
        setup.ensure(orgId);
        return accountRepository.findByOrganizationIdAndCode(orgId, code).filter(LedgerAccount::isActive)
                .map(a -> new Suggestion(a.getId(), a.getCode(), a.getName(), "TEXT"));
    }

    /** The account number the words name, or null when they name none or more than one. */
    static String codeFor(String text) {
        if (text == null || text.isBlank()) return null;
        String plain = Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", " ");
        Set<String> found = new LinkedHashSet<>();
        WORDS.forEach((code, words) -> {
            if (words.matcher(plain).find()) found.add(code);
        });
        return found.size() == 1 ? found.iterator().next() : null;
    }
}
