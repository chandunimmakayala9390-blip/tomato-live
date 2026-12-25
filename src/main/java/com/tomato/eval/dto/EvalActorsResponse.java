package com.tomato.eval.dto;

import java.util.List;

public record EvalActorsResponse(
        List<EvalRider> riders,
        List<EvalRestaurant> restaurants,
        List<EvalCustomer> customers) {

    public record EvalRider(Long id, String token, int capacity) {
    }

    public record EvalRestaurant(Long id, String token) {
    }

    public record EvalCustomer(Long id, String token) {
    }
}
