package com.tomato.admin.controller;

import com.tomato.admin.dto.AdminSummaryResponse;
import com.tomato.auth.UsersRepository;
import com.tomato.customer.CustomersRepository;
import com.tomato.dispatch.RiderOffersRepository;
import com.tomato.order.OrdersRepository;
import com.tomato.restaurant.RestaurantsRepository;
import com.tomato.rider.RidersRepository;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
@Tag(name = "Admin", description = "Administrative summary endpoints (ADMIN role only)")
public class AdminController {

    private final UsersRepository usersRepository;
    private final CustomersRepository customersRepository;
    private final RestaurantsRepository restaurantsRepository;
    private final RidersRepository ridersRepository;
    private final OrdersRepository ordersRepository;
    private final RiderOffersRepository riderOffersRepository;

    public AdminController(
            UsersRepository usersRepository,
            CustomersRepository customersRepository,
            RestaurantsRepository restaurantsRepository,
            RidersRepository ridersRepository,
            OrdersRepository ordersRepository,
            RiderOffersRepository riderOffersRepository) {
        this.usersRepository = usersRepository;
        this.customersRepository = customersRepository;
        this.restaurantsRepository = restaurantsRepository;
        this.ridersRepository = ridersRepository;
        this.ordersRepository = ordersRepository;
        this.riderOffersRepository = riderOffersRepository;
    }

    @GetMapping("/summary")
    @Operation(summary = "Get high-level entity counts across Tomato Live")
    public ResponseEntity<AdminSummaryResponse> getSummary() {
        return ResponseEntity.ok(new AdminSummaryResponse(
                usersRepository.count(),
                customersRepository.count(),
                restaurantsRepository.count(),
                ridersRepository.count(),
                ordersRepository.count(),
                riderOffersRepository.count()));
    }
}
