package com.bento.crm.dataimport;

import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.security.CurrentUser;
import com.bento.crm.dataimport.ImportColumn.Kind;
import com.bento.crm.product.dto.CreateProductRequest;
import com.bento.crm.product.service.ProductService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Products and services of the catalogue, created as {@code POST /products} creates them. A product is a price list
 * entry: creating one writes nothing to the ledger and moves no stock.
 */
@Component
@RequiredArgsConstructor
class ProductImporter implements EntityImporter {

    private static final List<ImportColumn> COLUMNS = List.of(
            ImportColumn.text("sku", true, 64, "Reference", "Référence", "المرجع", "sku", "ref", "code", "code article", "réf"),
            ImportColumn.text("name", true, 255, "Name", "Désignation", "التسمية", "nom", "product", "produit", "libellé", "article"),
            ImportColumn.of("unitPrice", Kind.NUMBER, true, "Unit price excl. VAT", "Prix unitaire HT", "سعر الوحدة دون الضريبة", "price",
                    "unit price", "prix", "prix unitaire", "prix de vente", "pu ht"),
            ImportColumn.of("costPrice", Kind.NUMBER, false, "Cost price", "Prix de revient", "سعر التكلفة", "cost", "coût", "prix d'achat"),
            ImportColumn.text("category", false, 255, "Category", "Catégorie", "الفئة", "famille", "family"),
            ImportColumn.text("description", false, 8000, "Description", "Description", "الوصف"),
            ImportColumn.of("trackStock", Kind.YES_NO, false, "Stocked", "Suivi en stock", "متابعة المخزون", "track stock", "stock",
                    "géré en stock"));

    private final ProductService products;
    private final BeanCheck check;
    private final RecordUse use;

    @Override
    public String entity() {
        return "PRODUCTS";
    }

    @Override
    public List<ImportColumn> columns() {
        return COLUMNS;
    }

    @Override
    public List<List<String>> examples() {
        return List.of(
                List.of("ETU-001", "Étude de faisabilité", "12000", "", "Études", "Forfait", "@NO"),
                List.of("CAR-60", "Carrelage 60x60", "185,50", "120", "Matériaux", "Prix au m²", "@YES"));
    }

    @Override
    public boolean mayImport() {
        return CurrentUser.hasAuthority("PARTNERS_WRITE") || CurrentUser.hasAuthority("DEALS_WRITE");
    }

    @Override
    public boolean mayUndo() {
        return CurrentUser.hasAuthority("PARTNERS_DELETE") || CurrentUser.hasAuthority("DEALS_DELETE");
    }

    @Override
    public Prepared prepare(ImportRow row, ImportContext ctx) {
        CreateProductRequest r = new CreateProductRequest();
        r.setSku(row.text("sku"));
        r.setName(row.text("name"));
        r.setUnitPrice(row.amount("unitPrice"));
        r.setCostPrice(row.amount("costPrice"));
        r.setCategory(row.text("category"));
        r.setDescription(row.text("description"));
        r.setTrackStock(row.yesNo("trackStock"));
        if (!row.problems().isEmpty()) return null;

        String key = r.getSku().toLowerCase(Locale.ROOT);
        Set<String> existing = ctx.once("products.skus", () -> {
            Set<String> skus = new HashSet<>();
            ctx.jdbc().query("SELECT sku FROM product WHERE organization_id = ? AND deleted_at IS NULL",
                    rs -> { skus.add(rs.getString(1).toLowerCase(Locale.ROOT)); }, ctx.organizationId());
            return skus;
        });
        return new Prepared(key, existing.contains(key), r);
    }

    @Override
    public UUID create(Object request) {
        check.valid(request);
        return products.createProduct((CreateProductRequest) request).getId();
    }

    @Override
    public Undone undo(UUID id) {
        try {
            products.getProduct(id);
        } catch (ResourceNotFoundException e) {
            return Undone.GONE;
        }
        if (use.inUse("product", id, null)) return Undone.KEPT;
        products.deleteProduct(id);
        return Undone.REMOVED;
    }
}
