package com.orderflow.order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record OrderResponse(Long id, String userId, BigDecimal totalAmount, OrderStatus status,
                            String idempotencyKey, Instant createdAt, Instant updatedAt,
                            List<OrderItemResponse> items) {
    static OrderResponse from(Order order) {
        return new OrderResponse(order.getId(), order.getUserId(), order.getTotalAmount(), order.getStatus(),
                order.getIdempotencyKey(), order.getCreatedAt(), order.getUpdatedAt(),
                order.getItems().stream().map(i -> new OrderItemResponse(i.getId(), i.getProductId(),
                        i.getQuantity(), i.getPriceAtOrderTime())).toList());
    }
    public record OrderItemResponse(Long id, Long productId, int quantity, BigDecimal priceAtOrderTime) {}
}
