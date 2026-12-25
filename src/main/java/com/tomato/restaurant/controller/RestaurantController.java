package com.tomato.restaurant.controller;

import com.tomato.restaurant.dto.RestaurantResponse;
import com.tomato.restaurant.dto.UpdateRestaurantRequest;
import com.tomato.restaurant.service.RestaurantService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/restaurant")
@Tag(name = "Restaurant", description = "Authenticated restaurant profile operations")
public class RestaurantController {

    private final RestaurantService restaurantService;

    public RestaurantController(RestaurantService restaurantService) {
        this.restaurantService = restaurantService;
    }

    @GetMapping("/me")
    @Operation(summary = "Get current restaurant profile")
    public ResponseEntity<RestaurantResponse> getMyRestaurant() {
        return ResponseEntity.ok(restaurantService.getMyRestaurant());
    }

    @PutMapping("/me")
    @Operation(summary = "Update current restaurant profile and location")
    public ResponseEntity<RestaurantResponse> updateMyRestaurant(
            @Valid @RequestBody UpdateRestaurantRequest request) {
        return ResponseEntity.ok(restaurantService.updateMyRestaurant(request));
    }
}
