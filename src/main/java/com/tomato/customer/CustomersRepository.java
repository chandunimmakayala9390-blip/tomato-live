package com.tomato.customer;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface CustomersRepository extends JpaRepository<Customers, Long> {

    Optional<Customers> findByUserId(Long userId);

    Optional<Customers> findByUserEmail(String email);
}
