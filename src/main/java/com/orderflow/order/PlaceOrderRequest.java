package com.orderflow.order;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.List;

public record PlaceOrderRequest(@NotEmpty List<@NotNull @Valid OrderLineRequest> items) {
    public record OrderLineRequest(@NotNull @Positive Long productId, @Positive int quantity) {}
}
