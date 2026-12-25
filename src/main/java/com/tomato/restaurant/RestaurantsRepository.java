package com.tomato.restaurant;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface RestaurantsRepository extends JpaRepository<Restaurants, Long> {

    Optional<Restaurants> findByUserId(Long userId);

    Optional<Restaurants> findByUserEmail(String email);
}
