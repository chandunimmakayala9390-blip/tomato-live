package com.tomato.restaurant.dto;

public record RestaurantResponse(
        Long id,
        Long userId,
        String name,
        double latitude,
        double longitude) {
}
