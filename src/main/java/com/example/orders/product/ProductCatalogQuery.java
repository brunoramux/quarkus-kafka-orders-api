package com.example.orders.product;

import com.example.orders.common.http.PageRequest;

import java.util.Locale;

/**
 * Consulta normalizada do catálogo. É usada tanto na busca no banco quanto na
 * composição da chave de cache, garantindo que "Eletrônicos", "eletrônicos "
 * e "ELETRÔNICOS" caiam na mesma entrada.
 */
public record ProductCatalogQuery(PageRequest pageRequest, String category, Boolean active) {

    public ProductCatalogQuery {
        if (category == null || category.isBlank()) {
            category = null;
        } else {
            category = category.trim().toLowerCase(Locale.ROOT);
        }
    }

    public static ProductCatalogQuery of(int page, int size, String category, Boolean active) {
        return new ProductCatalogQuery(new PageRequest(page, size), category, active);
    }

    /** Descrição canônica usada para montar a chave de cache. */
    public String canonicalForm() {
        return (category == null ? "*" : category) + "|" + (active == null ? "*" : active);
    }
}
