package com.tomato.dispatch;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface RiderOffersRepository extends JpaRepository<RiderOffers, Long> {

    @Query("SELECT ro FROM RiderOffers ro WHERE ro.order.id = :orderId AND ro.status = 'PENDING'")
    Optional<RiderOffers> findPendingByOrderId(@Param("orderId") Long orderId);

    @Query("SELECT ro FROM RiderOffers ro JOIN FETCH ro.rider r JOIN FETCH r.user WHERE ro.order.id = :orderId AND ro.status IN ('ACCEPTED', 'COMPLETED')")
    Optional<RiderOffers> findAssignedByOrderId(@Param("orderId") Long orderId);

    @Query("SELECT ro FROM RiderOffers ro WHERE ro.order.id = :orderId AND ro.rider.id = :riderId AND ro.status = 'ACCEPTED'")
    Optional<RiderOffers> findAcceptedByOrderIdAndRiderId(@Param("orderId") Long orderId, @Param("riderId") Long riderId);

    @Query("SELECT CASE WHEN COUNT(ro) > 0 THEN true ELSE false END FROM RiderOffers ro WHERE ro.order.id = :orderId AND ro.rider.id = :riderId AND ro.status IN :statuses")
    boolean existsByOrderIdAndRiderIdAndStatusIn(
            @Param("orderId") Long orderId,
            @Param("riderId") Long riderId,
            @Param("statuses") Collection<String> statuses);

    @Query("SELECT ro FROM RiderOffers ro JOIN FETCH ro.order o WHERE ro.rider.id = :riderId AND ro.status = 'PENDING' AND ro.expiresAt > :now ORDER BY ro.offerId ASC")
    List<RiderOffers> findActivePendingByRiderId(@Param("riderId") Long riderId, @Param("now") OffsetDateTime now);

    @Query("SELECT ro FROM RiderOffers ro WHERE ro.rider.id = :riderId AND ro.status = 'ACCEPTED'")
    List<RiderOffers> findAcceptedByRiderId(@Param("riderId") Long riderId);

    @Query("SELECT COUNT(ro) FROM RiderOffers ro WHERE ro.rider.id = :riderId AND ro.status = 'ACCEPTED'")
    long countActiveDeliveriesByRiderId(@Param("riderId") Long riderId);

    @Query("SELECT DISTINCT ro.rider.id FROM RiderOffers ro WHERE ro.order.id = :orderId AND ro.status IN ('REJECTED', 'EXPIRED')")
    List<Long> findExcludedRiderIdsForOrder(@Param("orderId") Long orderId);

    @Query("SELECT ro FROM RiderOffers ro JOIN FETCH ro.order o WHERE ro.status = 'PENDING' AND ro.expiresAt <= :now")
    List<RiderOffers> findExpiredPendingOffers(@Param("now") OffsetDateTime now);

    @Query("SELECT ro FROM RiderOffers ro WHERE ro.order.id = :orderId AND ro.status IN ('PENDING', 'ACCEPTED')")
    List<RiderOffers> findOpenOffersByOrderId(@Param("orderId") Long orderId);

    @Query("SELECT ro.order.id AS orderId, ro.rider.id AS riderId FROM RiderOffers ro WHERE ro.offerId = :offerId")
    Optional<OfferIds> findOfferIds(@Param("offerId") Long offerId);

    interface OfferIds {
        Long getOrderId();
        Long getRiderId();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT ro FROM RiderOffers ro WHERE ro.offerId = :offerId")
    Optional<RiderOffers> findByOfferIdForUpdate(@Param("offerId") Long offerId);

    @Query("SELECT ro FROM RiderOffers ro WHERE ro.order.id = :orderId ORDER BY ro.offerId DESC")
    List<RiderOffers> findAllByOrderIdDesc(@Param("orderId") Long orderId);
}
