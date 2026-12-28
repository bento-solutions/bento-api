package com.bento.crm.common.pdf;

import com.bento.crm.invoice.model.Invoice;
import com.bento.crm.partner.model.CustomerCard;
import com.bento.crm.partner.model.Partner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Who a devis or an invoice is made out to: the legal name, address, ICE and RC of the customer
 * card. What the card does not say falls back to the partner's own fields, then to what was typed
 * on the invoice; what nobody filled in is null (or an empty address) and is not printed.
 */
record ClientIdentity(String name, String attention, List<String> address, String ice, String rc, String deliveryAddress) {

    /** What the lead form saves when no address was typed. */
    private static final String PLACEHOLDER_ADDRESS = "Main Office Address";

    static ClientIdentity of(Partner partner, CustomerCard card) {
        return of(partner, card, null);
    }

    static ClientIdentity of(Partner partner, CustomerCard card, Invoice invoice) {
        String contact = partner == null ? null : text(partner.getName());
        String company = partner == null ? null : text(partner.getCompanyName());
        String legal = card == null ? null : text(card.getName());
        // A card starts with a copy of the partner's name: for a contact person that is not the company's legal name.
        if (company != null && legal != null && legal.equalsIgnoreCase(contact)) legal = null;
        String name = first(legal, company, contact, invoice == null ? null : text(invoice.getCustomerName()), "Client");
        String attention = company != null && contact != null && !contact.equalsIgnoreCase(company)
                && !contact.equalsIgnoreCase(name) ? contact : null;

        Map<String, Object> details = partner == null || partner.getCompany() == null ? Map.of() : partner.getCompany();
        String delivery = invoice == null ? null : text(invoice.getDeliveryAddress());
        List<String> address = cardAddress(card);
        if (address.isEmpty() && delivery != null) address = lines(delivery);
        if (address.isEmpty()) {
            String own = text(details.get("address"));
            if (own != null && !own.equalsIgnoreCase(PLACEHOLDER_ADDRESS)) address = lines(own);
        }
        if (address.isEmpty() && partner != null) {
            String town = joined(", ", text(partner.getCity()), text(partner.getCountry()));
            if (town != null) address = List.of(town);
        }
        // Delivered elsewhere than the printed address: said on its own line.
        String elsewhere = delivery != null && !letters(String.join("", address)).contains(letters(delivery)) ? delivery : null;

        String typedIce = invoice == null ? null : text(invoice.getVatNumber());
        // The invoice form puts the patente (TP) in that field when the card has no ICE.
        if (typedIce != null && card != null && typedIce.equals(text(card.getTp()))) typedIce = null;
        String ice = first(card == null ? null : text(card.getIce()), text(details.get("ice")), typedIce);
        String rc = first(card == null ? null : text(card.getRc()), text(details.get("rc")));
        return new ClientIdentity(name, attention, address, ice, rc, elsewhere);
    }

    /** The card's billing or registered address, else its primary one, else the first: the invoice form's order. */
    private static List<String> cardAddress(CustomerCard card) {
        if (card == null || card.getAddresses() == null) return List.of();
        List<Map<String, Object>> filled = card.getAddresses().stream()
                .filter(Objects::nonNull).filter(a -> !addressLines(a).isEmpty()).toList();
        return filled.stream()
                .filter(a -> "Billing".equals(a.get("addressType")) || "Siège Social / Fiscal".equals(a.get("addressType")))
                .findFirst()
                .or(() -> filled.stream().filter(a -> Boolean.TRUE.equals(a.get("isPrimary"))).findFirst())
                .or(() -> filled.stream().findFirst())
                .map(ClientIdentity::addressLines).orElse(List.of());
    }

    private static List<String> addressLines(Map<String, Object> a) {
        List<String> out = new ArrayList<>(lines(text(a.get("streetAddress"))));
        out.addAll(lines(text(a.get("industrialZone"))));
        String town = joined(", ", joined(" ", text(a.get("postalCode")), text(a.get("city"))), text(a.get("country")));
        if (town != null) out.add(town);
        return out;
    }

    private static List<String> lines(String text) {
        return text == null ? List.of() : text.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
    }

    private static String letters(String s) {
        return s.replaceAll("[^\\p{L}\\p{N}]", "").toLowerCase();
    }

    private static String text(Object o) {
        return o == null || o.toString().isBlank() ? null : o.toString().strip();
    }

    private static String first(String... values) {
        for (String v : values) if (v != null) return v;
        return null;
    }

    private static String joined(String sep, String... parts) {
        List<String> kept = new ArrayList<>();
        for (String p : parts) if (p != null) kept.add(p);
        return kept.isEmpty() ? null : String.join(sep, kept);
    }
}
