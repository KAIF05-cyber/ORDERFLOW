package com.orderflow.product;

import java.math.BigDecimal;
import java.time.Instant;

public record ProductResponse(Long id, String name, String description, BigDecimal price,
                              int stockQuantity, Long version, Instant createdAt, Instant updatedAt) {
    static ProductResponse from(Product p) {
        return new ProductResponse(p.getId(), p.getName(), p.getDescription(), p.getPrice(),
                p.getStockQuantity(), p.getVersion(), p.getCreatedAt(), p.getUpdatedAt());
    }
}
