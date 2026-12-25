package com.tomato.order.dto;

import java.math.BigDecimal;

public record OrderItemResponse(
        Long id,
        String itemName,
        Integer quantity,
        BigDecimal unitPrice) {
}
