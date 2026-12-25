package com.tomato.customer.dto;

public record CustomerProfileResponse(
        Long id,
        Long userId,
        String name,
        String email,
        String phone) {
}
