package com.tomato.order.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * External order contract.
 * Mandatory challenge fields: id, status, total.
 */
public record OrderResponse(
        Long id,
        String status,
        BigDecimal total,
        Long customerId,
        Long restaurantId,
        String deliveryAddress,
        Double deliveryLatitude,
        Double deliveryLongitude,
        Long assignedRiderId,
        String paymentStatus,
        OffsetDateTime createdAt,
        List<OrderItemResponse> items) {
}
