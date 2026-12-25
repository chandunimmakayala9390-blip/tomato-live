package com.tomato.eval.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record EvalActorsRequest(
        @Min(0) @Max(500) int riders,
        @Min(0) @Max(200) int restaurants,
        @Min(0) @Max(500) int customers,
        @NotNull @Valid Coordinates near,
        @JsonProperty("rider_capacity") @Min(1) @Max(20) Integer riderCapacity) {

    public record Coordinates(
            @DecimalMin("-90.0") @DecimalMax("90.0") double lat,
            @DecimalMin("-180.0") @DecimalMax("180.0") double lng) {
    }
}
