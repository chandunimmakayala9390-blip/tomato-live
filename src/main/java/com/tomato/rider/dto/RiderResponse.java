package com.tomato.rider.dto;

public record RiderResponse(
        Long id,
        Long userId,
        String name,
        String email,
        Integer capacity) {
}
