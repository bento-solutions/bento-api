package com.bento.crm.common.pdf;

import com.bento.crm.invoice.model.Invoice;
import com.bento.crm.partner.model.CustomerCard;
import com.bento.crm.partner.model.Partner;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIdentityTest {

    @Test
    void theCustomerCardComesBeforeThePartnersOwnFields() {
        Partner p = partner("Karim", "Atlas Paysage");
        p.setCompany(Map.of("ice", "999999999999999", "rc", "1", "address", "Ancienne adresse"));
        ClientIdentity who = ClientIdentity.of(p, card());
        assertThat(who.name()).isEqualTo("Atlas Paysage Demo SARL");
        assertThat(who.attention()).isEqualTo("Karim");
        assertThat(who.address()).containsExactly("12, rue des Jardins", "ZI Sidi Ghanem", "40000 Marrakech");
        assertThat(who.ice()).isEqualTo("002000000000045");
        assertThat(who.rc()).isEqualTo("119000");
    }

    @Test
    void withoutACardThePartnersFieldsStillPrint() {
        Partner p = partner("Karim", "Atlas Paysage");
        p.setCity("Marrakech");
        p.setCountry("Maroc");
        p.setCompany(Map.of("ice", "002000000000045", "address", "Main Office Address"));
        ClientIdentity who = ClientIdentity.of(p, null);
        assertThat(who.name()).isEqualTo("Atlas Paysage");
        assertThat(who.address()).containsExactly("Marrakech, Maroc");
        assertThat(who.ice()).isEqualTo("002000000000045");
        assertThat(who.rc()).isNull();
    }

    @Test
    void emptyCardFieldsAreNotValues() {
        CustomerCard c = CustomerCard.builder().name("Karim").ice("").rc(" ")
                .addresses(List.of(Map.of("streetAddress", "", "city", "", "isPrimary", true))).build();
        ClientIdentity who = ClientIdentity.of(partner("Karim", "Atlas Paysage"), c);
        assertThat(who.name()).as("a card that only copied the contact's name").isEqualTo("Atlas Paysage");
        assertThat(who.address()).isEmpty();
        assertThat(who.ice()).isNull();
        assertThat(who.rc()).isNull();
    }

    @Test
    void theInvoicesDeliveryAddressPrintsApartOnlyWhenItIsAnotherPlace() {
        Invoice i = new Invoice();
        i.setDeliveryAddress("12, rue des Jardins, ZI Sidi Ghanem, 40000, Marrakech");
        assertThat(ClientIdentity.of(partner("Karim", null), card(), i).deliveryAddress()).isNull();
        i.setDeliveryAddress("Dépôt, Agadir");
        assertThat(ClientIdentity.of(partner("Karim", null), card(), i).deliveryAddress()).isEqualTo("Dépôt, Agadir");
        ClientIdentity noCard = ClientIdentity.of(partner("Karim", null), null, i);
        assertThat(noCard.address()).containsExactly("Dépôt, Agadir");
        assertThat(noCard.deliveryAddress()).isNull();
    }

    @Test
    void aPatenteTypedOnTheInvoiceIsNotPrintedAsTheIce() {
        CustomerCard c = CustomerCard.builder().name("Atlas").tp("34000000").build();
        Invoice i = new Invoice();
        i.setVatNumber("34000000");
        assertThat(ClientIdentity.of(partner("Atlas", null), c, i).ice()).isNull();
        i.setVatNumber("002000000000045");
        assertThat(ClientIdentity.of(partner("Atlas", null), c, i).ice()).isEqualTo("002000000000045");
    }

    private static Partner partner(String name, String company) {
        Partner p = new Partner();
        p.setName(name);
        p.setCompanyName(company);
        return p;
    }

    private static CustomerCard card() {
        return CustomerCard.builder().name("Atlas Paysage Demo SARL").ice("002000000000045").rc("119000")
                .addresses(List.of(
                        Map.of("addressType", "Delivery", "streetAddress", "Dépôt", "city", "Agadir", "isPrimary", true),
                        Map.of("addressType", "Siège Social / Fiscal", "streetAddress", "12, rue des Jardins",
                                "industrialZone", "ZI Sidi Ghanem", "postalCode", "40000", "city", "Marrakech", "isPrimary", false)))
                .build();
    }
}
