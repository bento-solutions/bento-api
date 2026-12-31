package com.bento.crm.dataimport;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.security.CurrentUser;
import com.bento.crm.dataimport.ImportColumn.Kind;
import com.bento.crm.partner.dto.CreateLeadContactRequest;
import com.bento.crm.partner.service.LeadSubResourceService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/** People: the contacts of a company already in Bento, created as {@code POST /partners/{id}/contacts} creates them. */
@Component
@RequiredArgsConstructor
class ContactImporter implements EntityImporter {

    private static final List<ImportColumn> COLUMNS = List.of(
            ImportColumn.text("name", true, 255, "Name", "Nom", "الاسم", "full name", "nom complet", "contact", "prénom et nom"),
            ImportColumn.of("company", Kind.COMPANY, true, "Company", "Société", "الشركة", "company name", "organisation", "organization",
                    "entreprise", "raison sociale", "client"),
            ImportColumn.text("jobTitle", false, 255, "Job title", "Fonction", "المنصب", "title", "position", "poste", "role"),
            ImportColumn.of("email", Kind.EMAIL, false, "E-mail", "E-mail", "البريد الإلكتروني", "email", "mail", "courriel"),
            ImportColumn.text("phone", false, 50, "Phone", "Téléphone", "الهاتف", "tel", "tél", "telephone", "fixe"),
            ImportColumn.text("mobile", false, 50, "Mobile", "Mobile", "الجوال", "gsm", "portable", "cell"),
            ImportColumn.text("linkedin", false, 255, "LinkedIn", "LinkedIn", "لينكد إن"));

    private record Contact(UUID partnerId, CreateLeadContactRequest request) {}

    private final LeadSubResourceService leads;
    private final BeanCheck check;
    private final JdbcTemplate jdbc;

    @Override
    public String entity() {
        return "CONTACTS";
    }

    @Override
    public List<ImportColumn> columns() {
        return COLUMNS;
    }

    @Override
    public List<List<String>> examples() {
        return List.of(
                List.of("Samir Tahri", "Hôtel Les Amandiers", "Directeur", "s.tahri@amandiers.example", "05 28 00 41 07", "06 61 00 41 07", ""),
                List.of("Laila Senhaji", "Pharmacie du Parc", "Pharmacienne", "l.senhaji@pharmacie.example", "", "06 62 00 63 15", ""));
    }

    @Override
    public boolean mayImport() {
        return CurrentUser.hasAuthority("PARTNERS_WRITE");
    }

    /** Removing a contact by hand asks for the same permission as adding one. */
    @Override
    public boolean mayUndo() {
        return CurrentUser.hasAuthority("PARTNERS_WRITE");
    }

    @Override
    public Prepared prepare(ImportRow row, ImportContext ctx) {
        CreateLeadContactRequest r = new CreateLeadContactRequest();
        r.setName(row.text("name"));
        UUID partnerId = row.company("company");
        r.setJobTitle(row.text("jobTitle"));
        r.setEmail(row.text("email"));
        r.setPhone(row.text("phone"));
        r.setMobile(row.text("mobile"));
        r.setLinkedin(row.text("linkedin"));
        if (!row.problems().isEmpty()) return null;

        String name = ImportColumn.norm(r.getName());
        // The same person of the same company: same name, or same e-mail address.
        Boolean exists = ctx.jdbc().queryForObject("""
                SELECT EXISTS (SELECT 1 FROM lead_contact WHERE organization_id = ? AND partner_id = ?
                    AND (lower(name) = lower(?) OR (CAST(? AS varchar) IS NOT NULL AND lower(email) = CAST(? AS varchar))))
                """, Boolean.class, ctx.organizationId(), partnerId, r.getName(), r.getEmail(), r.getEmail());
        return new Prepared(partnerId + "|" + name, Boolean.TRUE.equals(exists), new Contact(partnerId, r));
    }

    @Override
    public UUID create(Object request) {
        Contact c = (Contact) request;
        check.valid(c.request());
        return leads.addContact(c.partnerId(), c.request()).getId();
    }

    @Override
    public Undone undo(UUID id) {
        List<UUID> partner = jdbc.queryForList("SELECT partner_id FROM lead_contact WHERE organization_id = ? AND id = ?",
                UUID.class, TenantContext.getCurrentOrganizationId(), id);
        if (partner.isEmpty()) return Undone.GONE;
        try {
            leads.deleteContact(partner.get(0), id);
        } catch (ResourceNotFoundException e) {
            return Undone.GONE;
        }
        return Undone.REMOVED;
    }
}
