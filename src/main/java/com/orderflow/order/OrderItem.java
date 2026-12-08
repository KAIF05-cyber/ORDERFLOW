package com.orderflow.order;

import jakarta.persistence.*;
import java.math.BigDecimal;

@Entity
@Table(name = "order_items")
public class OrderItem {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "order_id", nullable = false)
    private Order order;
    @Column(name = "product_id", nullable = false)
    private Long productId;
    @Column(nullable = false)
    private int quantity;
    @Column(name = "price_at_order_time", nullable = false, precision = 19, scale = 2)
    private BigDecimal priceAtOrderTime;

    protected OrderItem() {}
    public OrderItem(Long productId, int quantity, BigDecimal priceAtOrderTime) {
        this.productId = productId; this.quantity = quantity; this.priceAtOrderTime = priceAtOrderTime;
    }
    void setOrder(Order order) { this.order = order; }
    public Long getId() { return id; }
    public Long getProductId() { return productId; }
    public int getQuantity() { return quantity; }
    public BigDecimal getPriceAtOrderTime() { return priceAtOrderTime; }
}
