package com.example.orders.product;

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.TypedQuery;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class ProductRepository implements PanacheRepositoryBase<Product, UUID> {

    public List<Product> findByIds(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return getEntityManager()
                .createQuery("select p from Product p where p.id in :ids", Product.class)
                .setParameter("ids", ids)
                .getResultList();
    }

    /**
     * Lista paginada com ordenação determinística ({@code name asc, id asc}).
     * Filtros dinâmicos são montados apenas com fragmentos fixos de JPQL e
     * parâmetros vinculados; nunca há concatenação de valores.
     */
    public List<Product> findPage(ProductCatalogQuery query) {
        TypedQuery<Product> typedQuery = getEntityManager()
                .createQuery("select p from Product p" + whereClause(query) + " order by p.name asc, p.id asc", Product.class);
        bindFilters(typedQuery, query);
        typedQuery.setFirstResult(query.pageRequest().page() * query.pageRequest().size());
        typedQuery.setMaxResults(query.pageRequest().size());
        return typedQuery.getResultList();
    }

    public long count(ProductCatalogQuery query) {
        TypedQuery<Long> typedQuery = getEntityManager()
                .createQuery("select count(p) from Product p" + whereClause(query), Long.class);
        bindFilters(typedQuery, query);
        return typedQuery.getSingleResult();
    }

    private static String whereClause(ProductCatalogQuery query) {
        StringBuilder where = new StringBuilder(" where 1 = 1");
        if (query.category() != null) {
            where.append(" and lower(p.category) = :category");
        }
        if (query.active() != null) {
            where.append(" and p.active = :active");
        }
        return where.toString();
    }

    private static void bindFilters(TypedQuery<?> typedQuery, ProductCatalogQuery query) {
        if (query.category() != null) {
            typedQuery.setParameter("category", query.category());
        }
        if (query.active() != null) {
            typedQuery.setParameter("active", query.active());
        }
    }
}
