package com.example.orders.product;

import com.example.orders.common.error.NotFoundException;
import com.example.orders.common.http.PageResponse;
import com.example.orders.inventory.InventoryService;
import com.example.orders.product.dto.CreateProductRequest;
import com.example.orders.product.dto.ProductResponse;
import com.example.orders.product.dto.UpdateProductRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Casos de uso do catálogo. Leituras usam cache-aside; escritas vão para o
 * PostgreSQL (fonte de verdade) e invalidam o cache.
 */
@ApplicationScoped
public class ProductService {

    private static final Logger LOG = Logger.getLogger(ProductService.class);

    private final ProductRepository products;
    private final InventoryService inventoryService;
    private final ProductCache cache;
    private final Clock clock;

    @Inject
    public ProductService(ProductRepository products, InventoryService inventoryService, ProductCache cache, Clock clock) {
        this.products = products;
        this.inventoryService = inventoryService;
        this.cache = cache;
        this.clock = clock;
    }

    @Transactional
    public ProductResponse create(CreateProductRequest request) {
        Instant now = clock.instant();
        UUID id = UUID.randomUUID();
        Product product = Product.create(
                id,
                request.name().trim(),
                normalizeDescription(request.description()),
                request.category().trim(),
                request.price(),
                now);
        products.persist(product);
        // Produto + estoque inicial são gravados atomicamente na mesma transação.
        inventoryService.createStock(id, request.initialStock(), now);
        cache.invalidateCatalog();
        LOG.infof("Produto criado id=%s", id);
        return ProductMapper.toResponse(product);
    }

    /** Cache-aside: Redis primeiro, PostgreSQL em caso de miss, e então preenche o cache. */
    public ProductResponse findById(UUID id) {
        return cache.getProduct(id).orElseGet(() -> {
            Product product = products.findById(id);
            if (product == null) {
                throw productNotFound(id);
            }
            ProductResponse response = ProductMapper.toResponse(product);
            cache.putProduct(response);
            return response;
        });
    }

    public PageResponse<ProductResponse> list(ProductCatalogQuery query) {
        return cache.getList(query).orElseGet(() -> {
            List<ProductResponse> content = products.findPage(query).stream()
                    .map(ProductMapper::toResponse)
                    .toList();
            long total = products.count(query);
            PageResponse<ProductResponse> page = PageResponse.of(
                    content, query.pageRequest().page(), query.pageRequest().size(), total);
            cache.putList(query, page);
            return page;
        });
    }

    @Transactional
    public ProductResponse update(UUID id, UpdateProductRequest request) {
        Product product = products.findById(id);
        if (product == null) {
            throw productNotFound(id);
        }
        product.updateDetails(
                request.name().trim(),
                normalizeDescription(request.description()),
                request.category().trim(),
                request.price(),
                clock.instant());
        cache.evictProduct(id);
        cache.invalidateCatalog();
        LOG.infof("Produto atualizado id=%s", id);
        return ProductMapper.toResponse(product);
    }

    /** Desativação lógica (soft delete). O produto continua consultável por ID, com active=false. */
    @Transactional
    public void deactivate(UUID id) {
        Product product = products.findById(id);
        if (product == null) {
            throw productNotFound(id);
        }
        product.deactivate(clock.instant());
        cache.evictProduct(id);
        cache.invalidateCatalog();
        LOG.infof("Produto desativado id=%s", id);
    }

    /**
     * Visão autoritativa (sem cache) para outros módulos, como pedidos.
     */
    public Map<UUID, ProductSnapshot> findSnapshots(Collection<UUID> ids) {
        return products.findByIds(ids).stream()
                .map(ProductMapper::toSnapshot)
                .collect(Collectors.toMap(ProductSnapshot::id, Function.identity()));
    }

    private static String normalizeDescription(String description) {
        if (description == null || description.isBlank()) {
            return null;
        }
        return description.trim();
    }

    private static NotFoundException productNotFound(UUID id) {
        return new NotFoundException("PRODUCT_NOT_FOUND", "Produto não encontrado: " + id);
    }
}
