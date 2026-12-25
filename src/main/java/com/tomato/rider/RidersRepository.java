package com.tomato.rider;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface RidersRepository extends JpaRepository<Riders, Long> {

    Optional<Riders> findByUserId(Long userId);

    Optional<Riders> findByUserEmail(String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Riders r WHERE r.id = :id")
    Optional<Riders> findByIdForUpdate(@Param("id") Long id);
}
