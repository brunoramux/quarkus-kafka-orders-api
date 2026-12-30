package com.example.orders.product;

import com.example.orders.product.dto.ProductResponse;

public final class ProductMapper {

    private ProductMapper() {
    }

    public static ProductResponse toResponse(Product product) {
        return new ProductResponse(
                product.getId(),
                product.getName(),
                product.getDescription(),
                product.getCategory(),
                product.getPrice(),
                product.isActive(),
                product.getCreatedAt(),
                product.getUpdatedAt());
    }

    public static ProductSnapshot toSnapshot(Product product) {
        return new ProductSnapshot(product.getId(), product.getName(), product.getPrice(), product.isActive());
    }
}
