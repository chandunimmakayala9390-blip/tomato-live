package com.tomato.dispatch.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record OfferActionResponse(
        @JsonProperty("offer_id") Long offerId,
        @JsonProperty("order_id") Long orderId,
        @JsonProperty("rider_id") Long riderId,
        String status) {
}
