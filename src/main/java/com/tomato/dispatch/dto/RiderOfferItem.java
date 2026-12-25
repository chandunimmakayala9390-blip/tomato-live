package com.tomato.dispatch.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record RiderOfferItem(
        @JsonProperty("offer_id") Long offerId,
        @JsonProperty("order_id") Long orderId) {
}
