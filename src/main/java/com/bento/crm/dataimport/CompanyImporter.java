package com.bento.crm.dataimport;

import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.model.RelatedEntityType;
import com.bento.crm.common.security.CurrentUser;
import com.bento.crm.dataimport.ImportColumn.Choice;
import com.bento.crm.dataimport.ImportColumn.Kind;
import com.bento.crm.partner.dto.CreatePartnerRequest;
import com.bento.crm.partner.dto.CustomerCardRequest;
import com.bento.crm.partner.service.CustomerCardService;
import com.bento.crm.partner.service.PartnerService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Companies: customers, suppliers, leads and prospects, created as {@code POST /partners} creates them. */
@Component
@RequiredArgsConstructor
class CompanyImporter implements EntityImporter {

    private static final List<ImportColumn> COLUMNS = List.of(
            ImportColumn.text("name", true, 255, "Name", "Nom", "الاسم", "company", "company name", "société", "raison sociale", "الشركة"),
            ImportColumn.choice("type", "Type", "Type", "النوع", List.of("kind", "category", "catégorie"),
                    Choice.of("CUSTOMER", "Customer", "Client", "عميل", "customers", "clients", "cliente"),
                    Choice.of("VENDOR", "Supplier", "Fournisseur", "مورد", "vendor", "suppliers", "fournisseurs", "sous-traitant"),
                    Choice.of("PROSPECT", "Prospect", "Prospect", "عميل محتمل", "prospects"),
                    Choice.of("LEAD", "Lead", "Piste", "عميل متوقع", "leads", "pistes")),
            ImportColumn.of("email", Kind.EMAIL, false, "E-mail", "E-mail", "البريد الإلكتروني", "email", "mail", "courriel"),
            ImportColumn.text("phone", false, 50, "Phone", "Téléphone", "الهاتف", "tel", "tél", "telephone", "mobile", "gsm"),
            ImportColumn.text("city", false, 255, "City", "Ville", "المدينة", "town"),
            ImportColumn.text("country", false, 255, "Country", "Pays", "البلد"),
            ImportColumn.text("ice", false, 30, "ICE", "ICE", "التعريف الموحد للمقاولة", "identifiant commun de l'entreprise"),
            ImportColumn.text("taxId", false, 30, "Tax ID (IF)", "Identifiant fiscal (IF)", "التعريف الضريبي", "if", "tax id", "identifiant fiscal"),
            ImportColumn.text("rc", false, 30, "Trade register (RC)", "Registre de commerce (RC)", "السجل التجاري", "rc", "registre de commerce", "trade register"),
            ImportColumn.of("assignedTo", Kind.PERSON, false, "Account manager", "Responsable", "المسؤول", "assigned to", "owner",
                    "salesperson", "commercial", "chargé de compte"),
            ImportColumn.text("notes", false, 8000, "Notes", "Notes", "ملاحظات", "note", "comments", "commentaires", "remarques"));

    private final PartnerService partners;
    private final BeanCheck check;
    private final CustomerCardService cards;
    private final TransactionTemplate tx;
    private final RecordUse use;

    @Override
    public String entity() {
        return "COMPANIES";
    }

    @Override
    public List<ImportColumn> columns() {
        return COLUMNS;
    }

    @Override
    public List<List<String>> examples() {
        return List.of(
                List.of("Hôtel Les Amandiers", "CUSTOMER", "contact@amandiers.example", "05 28 00 41 07", "Agadir", "Maroc", "001600000000101", "40100101", "10101", "", "Client depuis 2024"),
                List.of("Pharmacie du Parc", "PROSPECT", "parc@pharmacie.example", "05 22 00 63 15", "Casablanca", "Maroc", "001600000000102", "", "", "", ""),
                List.of("Papeterie Al Manar", "VENDOR", "", "05 22 00 19 32", "Casablanca", "Maroc", "", "", "", "", ""));
    }

    @Override
    public boolean mayImport() {
        return CurrentUser.hasAuthority("PARTNERS_CREATE");
    }

    @Override
    public boolean mayUndo() {
        return CurrentUser.hasAuthority("PARTNERS_DELETE");
    }

    @Override
    public Prepared prepare(ImportRow row, ImportContext ctx) {
        String name = row.text("name");
        String type = row.choice("type");
        String email = row.text("email");
        String phone = row.text("phone");
        String city = row.text("city");
        String country = row.text("country");
        String ice = row.text("ice");
        String taxId = row.text("taxId");
        String rc = row.text("rc");
        UUID assignee = row.person("assignedTo");
        String notes = row.text("notes");
        if (!row.problems().isEmpty()) return null;

        // A company with no type written is a customer, the first choice of the list.
        String kind = type == null ? "CUSTOMER" : type;
        CreatePartnerRequest r = new CreatePartnerRequest();
        r.setType(kind);
        r.setName(name);
        r.setEmail(email);
        r.setPhone(phone);
        r.setCity(city);
        r.setCountry(country);
        // The ledger's partner export reads the ICE here; documents read it from the legal details below.
        if (ice != null) r.setCompany(Map.of("ice", ice));
        if (assignee != null) r.setAssignedToUserId(assignee.toString());
        r.setNotes(notes);

        String key = kind + "|" + ImportColumn.norm(name);
        Set<String> existing = ctx.once("companies.keys", () -> {
            Set<String> keys = new HashSet<>();
            ctx.jdbc().query("SELECT type, name FROM partner WHERE organization_id = ? AND deleted_at IS NULL",
                    rs -> { keys.add(rs.getString("type") + "|" + ImportColumn.norm(rs.getString("name"))); }, ctx.organizationId());
            return keys;
        });
        CustomerCardRequest card = null;
        if (ice != null || taxId != null || rc != null) {
            // The legal details a person types on the customer form, kept the same way: on the customer card.
            card = new CustomerCardRequest();
            card.setName(name);
            card.setIce(ice);
            card.setIfField(taxId);
            card.setRc(rc);
            card.setCorporateEmail(email);
            card.setMainPhone(phone);
        }
        return new Prepared(key, existing.contains(key), new Company(r, card));
    }

    private record Company(CreatePartnerRequest partner, CustomerCardRequest card) {}

    @Override
    public UUID create(Object request) {
        Company c = (Company) request;
        // Both or neither: a company must not stay behind without the legal details of its line.
        return tx.execute(status -> {
            check.valid(c.partner());
            UUID id = partners.createPartner(c.partner()).getId();
            if (c.card() != null) cards.saveCard(id, c.card());
            return id;
        });
    }

    @Override
    public Undone undo(UUID id) {
        try {
            partners.getPartner(id);
        } catch (ResourceNotFoundException e) {
            return Undone.GONE;
        }
        // Its contacts would go to the trash with it: a company that has some stays, until they are removed.
        if (use.hasRows("lead_contact", "partner_id", id)) return Undone.KEPT;
        if (use.inUse("partner", id, RelatedEntityType.PARTNER)) return Undone.KEPT;
        partners.deletePartner(id);
        return Undone.REMOVED;
    }
}
