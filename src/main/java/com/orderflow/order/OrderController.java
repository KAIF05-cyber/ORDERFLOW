package com.orderflow.order;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    private final OrderService orderService;
    public OrderController(OrderService orderService) { this.orderService = orderService; }

    @PostMapping
    public ResponseEntity<OrderResponse> placeOrder(Authentication authentication,
                                    @RequestHeader(name = "Idempotency-Key") String idempotencyKey,
                                    @Valid @RequestBody PlaceOrderRequest request) {
        return orderService.placeOrder(authentication.getName(), idempotencyKey, request);
    }
}
