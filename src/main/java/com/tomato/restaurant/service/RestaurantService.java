package com.tomato.restaurant.service;

import com.tomato.auth.Users;
import com.tomato.auth.security.AuthenticatedUserService;
import com.tomato.common.exception.ResourceNotFoundException;
import com.tomato.restaurant.Restaurants;
import com.tomato.restaurant.RestaurantsRepository;
import com.tomato.restaurant.dto.RestaurantResponse;
import com.tomato.restaurant.dto.UpdateRestaurantRequest;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RestaurantService {

    private final RestaurantsRepository restaurantsRepository;
    private final AuthenticatedUserService authenticatedUserService;

    public RestaurantService(
            RestaurantsRepository restaurantsRepository,
            AuthenticatedUserService authenticatedUserService) {
        this.restaurantsRepository = restaurantsRepository;
        this.authenticatedUserService = authenticatedUserService;
    }

    @Transactional(readOnly = true)
    public RestaurantResponse getMyRestaurant() {
        Users user = authenticatedUserService.getCurrentUser();
        Restaurants restaurant = restaurantsRepository.findByUserId(user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Restaurant profile not found"));
        return toResponse(restaurant, user.getId());
    }

    @Transactional
    public RestaurantResponse updateMyRestaurant(UpdateRestaurantRequest request) {
        Users user = authenticatedUserService.getCurrentUser();
        Restaurants restaurant = restaurantsRepository.findByUserId(user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Restaurant profile not found"));
        restaurant.setName(request.name().trim());
        restaurant.setLatitude(request.latitude());
        restaurant.setLongitude(request.longitude());
        Restaurants saved = restaurantsRepository.save(restaurant);
        return toResponse(saved, user.getId());
    }

    private RestaurantResponse toResponse(Restaurants r, Long userId) {
        return new RestaurantResponse(r.getId(), userId, r.getName(), r.getLatitude(), r.getLongitude());
    }
}
