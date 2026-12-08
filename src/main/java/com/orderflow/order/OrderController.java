package com.orderflow.order;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    private final OrderService orderService;
    public OrderController(OrderService orderService) { this.orderService = orderService; }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    public OrderResponse placeOrder(Authentication authentication,
                                    @RequestHeader(name = "Idempotency-Key", required = false) @Size(max = 120) String idempotencyKey,
                                    @Valid @RequestBody PlaceOrderRequest request) {
        return orderService.placeOrder(authentication.getName(), idempotencyKey, request);
    }
}
