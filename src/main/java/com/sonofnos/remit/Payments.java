package com.sonofnos.remit;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface Payments extends JpaRepository<Payment, UUID> {
    Optional<Payment> findByOwnerAndIdempotencyKey(String owner, String idempotencyKey);

    List<Payment> findByStateAndUpdatedAtBefore(String state, Instant before);

    List<Payment> findByState(String state);

    /** Matching on the old state is what makes a repeated or late message harmless. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Payment p set p.state = :to, p.reason = :reason, p.updatedAt = :now where p.id = :id and p.state = :from")
    int move(UUID id, String from, String to, String reason, Instant now);
}
