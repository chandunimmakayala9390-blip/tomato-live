package com.tomato.order;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface OrdersRepository extends JpaRepository<Orders, Long> {

    Optional<Orders> findByCustomerIdAndIdempotencyKey(Long customerId, String idempotencyKey);

    List<Orders> findByCustomerIdOrderByCreatedAtDesc(Long customerId);

    List<Orders> findByRestaurantIdOrderByCreatedAtDesc(Long restaurantId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Orders o WHERE o.id = :id")
    Optional<Orders> findByIdForUpdate(@Param("id") Long id);

    @Query("SELECT o FROM Orders o JOIN FETCH o.customer c JOIN FETCH c.user JOIN FETCH o.restaurant r JOIN FETCH r.user WHERE o.id = :id")
    Optional<Orders> findByIdWithDetails(@Param("id") Long id);
}
