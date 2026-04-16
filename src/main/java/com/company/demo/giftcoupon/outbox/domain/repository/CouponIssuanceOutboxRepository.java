package com.company.demo.giftcoupon.outbox.domain.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import com.company.demo.giftcoupon.outbox.domain.entity.CouponIssuanceOutboxEvent;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface CouponIssuanceOutboxRepository extends JpaRepository<CouponIssuanceOutboxEvent, Long>, CustomCouponIssuanceOutboxRepository {
    @Query("select e from CouponIssuanceOutboxEvent e where e.eventId = :eventId")
    Optional<CouponIssuanceOutboxEvent> findByEventId(@Param("eventId")String eventId);

    @Modifying
    @Query("update CouponIssuanceOutboxEvent e set e.published = true where e.eventId = :eventId")
    int markPublishedByEventId(@Param("eventId") String eventId);

    @Modifying
    @Query("update CouponIssuanceOutboxEvent e set e.published = true where e.eventId in :eventIds")
    int markPublishedByEventIds(@Param("eventIds") List<String> eventIds);
}
