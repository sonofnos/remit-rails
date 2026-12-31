package com.sonofnos.remit;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

@RestController
class Api {
    record QuoteRequest(BigDecimal amount, String targetCurrency) {}
    record Funding(String customer, BigDecimal amount) {}
    record Decision(boolean release) {}
    record PaymentView(UUID id, String state, String reason, String beneficiaryName, String beneficiaryAccount) {}

    private final RemittanceService service;
    private final Payments payments;
    private final Ledger ledger;

    Api(RemittanceService service, Payments payments, Ledger ledger) {
        this.service = service;
        this.payments = payments;
        this.ledger = ledger;
    }

    @PostMapping("/quotes")
    Quote quote(@RequestBody QuoteRequest r, @AuthenticationPrincipal Jwt jwt) {
        return service.quote(jwt.getSubject(), r.amount(), r.targetCurrency());
    }

    @PostMapping("/payments")
    ResponseEntity<PaymentView> pay(@RequestHeader("Idempotency-Key") String key, @RequestBody RemittanceService.Request r,
                                    @AuthenticationPrincipal Jwt jwt) {
        if (key.isBlank() || key.length() > 100) throw new Rejected(400, "bad Idempotency-Key");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(view(service.pay(jwt.getSubject(), key, r)));
    }

    @GetMapping("/payments/{id}")
    PaymentView get(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        return payments.findById(id).filter(p -> p.owner.equals(jwt.getSubject())).map(Api::view)
                .orElseThrow(() -> new Rejected(404, "no such payment"));
    }

    @GetMapping("/balance")
    Map<String, BigDecimal> balance(@AuthenticationPrincipal Jwt jwt) {
        return Map.of("NGN", ledger.balance("customer:" + jwt.getSubject(), "NGN"));
    }

    /** Stands in for money arriving from a bank. */
    @PostMapping("/ops/funding")
    @org.springframework.transaction.annotation.Transactional
    public void fund(@RequestBody Funding f) {
        if (f.amount() == null || f.amount().signum() <= 0) throw new Rejected(400, "amount must be positive");
        ledger.move(null, "bank", "customer:" + f.customer(), "NGN", f.amount());
    }

    @PostMapping("/compliance/payments/{id}")
    void review(@PathVariable UUID id, @RequestBody Decision d) {
        service.review(id, d.release());
    }

    @PostMapping(value = "/ops/reconcile", consumes = "application/xml")
    RemittanceService.Report reconcile(@RequestBody String camt053) {
        return service.reconcile(camt053);
    }

    @ExceptionHandler(Rejected.class)
    ResponseEntity<Map<String, String>> rejected(Rejected e) {
        return ResponseEntity.status(e.status).body(Map.of("error", e.getMessage()));
    }

    private static PaymentView view(Payment p) {
        return new PaymentView(p.id, p.state, p.reason, p.beneficiaryName, RemittanceService.mask(p.beneficiaryAccount));
    }
}
