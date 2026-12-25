package com.tomato.payment.dto;

import java.math.BigDecimal;

public record PaymentResponse(
        Long orderId,
        BigDecimal amount,
        String status) {
}
