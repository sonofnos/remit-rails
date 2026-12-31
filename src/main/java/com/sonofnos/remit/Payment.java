package com.sonofnos.remit;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.UUID;

/** HELD to SENT or REJECTED (compliance), SENT to SETTLED or REJECTED (correspondent). */
@Entity
class Payment {
    @Id UUID id;
    String owner;
    String idempotencyKey;
    UUID quoteId;
    String beneficiaryName;
    @Convert(converter = Encrypted.class) String beneficiaryAccount;
    String beneficiaryBic;
    String state;
    String reason;
    Instant updatedAt;
}
