package com.tomato.admin.dto;

public record AdminSummaryResponse(
        long users,
        long customers,
        long restaurants,
        long riders,
        long orders,
        long riderOffers) {
}
