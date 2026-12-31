package com.sonofnos.remit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Service
class RemittanceService {
    static final String OUT = "payments.out";
    static final String STATUS = "payments.status";
    private static final Logger log = LoggerFactory.getLogger(RemittanceService.class);
    // Fixed stand-ins for an FX provider. Source currency is always NGN.
    private static final Map<String, BigDecimal> RATES = Map.of(
            "USD", new BigDecimal("0.00065"), "GBP", new BigDecimal("0.00051"), "EUR", new BigDecimal("0.00060"));

    private final Quotes quotes;
    private final Payments payments;
    private final Ledger ledger;
    private final Screening screening;
    private final JdbcClient db;
    private final KafkaTemplate<String, String> kafka;
    private final Duration quoteTtl;
    private final Duration resendAfter;
    private final Encrypted sealer;

    RemittanceService(Quotes quotes, Payments payments, Ledger ledger, Screening screening, JdbcClient db,
                      KafkaTemplate<String, String> kafka, Encrypted sealer, @Value("${quote.ttl:60s}") Duration quoteTtl,
                      @Value("${resend.after:30s}") Duration resendAfter) {
        this.quotes = quotes;
        this.payments = payments;
        this.ledger = ledger;
        this.screening = screening;
        this.db = db;
        this.kafka = kafka;
        this.sealer = sealer;
        this.quoteTtl = quoteTtl;
        this.resendAfter = resendAfter;
    }

    @Transactional
    public Quote quote(String owner, BigDecimal amount, String target) {
        var rate = RATES.get(target);
        if (rate == null) throw new Rejected(400, "unsupported currency");
        if (amount == null || amount.scale() > 2 || amount.compareTo(new BigDecimal("1000")) < 0) {
            throw new Rejected(400, "amount must be at least 1000 NGN with no more than 2 decimals");
        }
        var q = new Quote();
        q.id = UUID.randomUUID();
        q.owner = owner;
        q.sourceCurrency = "NGN";
        q.targetCurrency = target;
        q.sourceAmount = amount.setScale(2);
        q.fee = amount.multiply(new BigDecimal("0.01")).setScale(2, RoundingMode.HALF_UP);
        q.rate = rate;
        // Rounded down: the customer is never promised money the rate does not cover.
        q.targetAmount = amount.multiply(rate).setScale(2, RoundingMode.DOWN);
        q.expiresAt = Instant.now().plus(quoteTtl);
        return quotes.save(q);
    }

    record Request(UUID quoteId, String beneficiaryName, String beneficiaryAccount, String beneficiaryBic) {}

    @Transactional
    public Payment pay(String owner, String key, Request r) {
        // Requests with the same owner and key take turns until commit.
        db.sql("select pg_advisory_xact_lock(hashtext(?))::text").param(owner + "|" + key).query(String.class).single();
        var seen = payments.findByOwnerAndIdempotencyKey(owner, key);
        if (seen.isPresent()) {
            var p = seen.get();
            if (!p.quoteId.equals(r.quoteId()) || !p.beneficiaryAccount.equals(r.beneficiaryAccount())
                    || !p.beneficiaryName.equals(r.beneficiaryName()) || !p.beneficiaryBic.equals(r.beneficiaryBic())) {
                throw new Rejected(422, "Idempotency-Key was used for a different payment");
            }
            return p;
        }
        var q = quotes.findById(r.quoteId()).filter(x -> x.owner.equals(owner))
                .orElseThrow(() -> new Rejected(404, "no such quote"));
        if (q.expiresAt.isBefore(Instant.now())) throw new Rejected(422, "quote expired");
        if (r.beneficiaryBic() == null || !r.beneficiaryBic().matches("[A-Z]{6}[A-Z0-9]{2}([A-Z0-9]{3})?")) {
            throw new Rejected(400, "bad BIC");
        }
        if (r.beneficiaryAccount() == null || !r.beneficiaryAccount().matches("[A-Z0-9]{6,34}")
                || r.beneficiaryName() == null || r.beneficiaryName().isBlank() || r.beneficiaryName().length() > 140) {
            throw new Rejected(400, "bad beneficiary");
        }
        var p = new Payment();
        p.id = UUID.randomUUID();
        p.owner = owner;
        p.idempotencyKey = key;
        p.quoteId = q.id;
        p.beneficiaryName = r.beneficiaryName();
        p.beneficiaryAccount = r.beneficiaryAccount();
        p.beneficiaryBic = r.beneficiaryBic();
        p.state = screening.matches(p.beneficiaryName) ? "HELD" : "SENT";
        p.updatedAt = Instant.now();
        payments.saveAndFlush(p);
        // The money is set aside now, whether the payment is sent or held.
        ledger.move(p.id, "customer:" + owner, "suspense", "NGN", q.sourceAmount);
        ledger.move(p.id, "customer:" + owner, "fees", "NGN", q.fee);
        if (p.state.equals("SENT")) queue(p, q);
        log.info("payment {} {} to account {}", p.id, p.state, mask(p.beneficiaryAccount));
        return p;
    }

    @Transactional
    public void review(UUID id, boolean release) {
        if (release) {
            if (payments.move(id, "HELD", "SENT", null, Instant.now()) != 1) throw new Rejected(409, "not held");
            var p = payments.findById(id).orElseThrow();
            queue(p, quotes.findById(p.quoteId).orElseThrow());
        } else {
            if (payments.move(id, "HELD", "REJECTED", "compliance", Instant.now()) != 1) throw new Rejected(409, "not held");
            refund(payments.findById(id).orElseThrow());
        }
    }

    @KafkaListener(topics = STATUS)
    @Transactional
    public void onStatus(String xml) {
        var s = Iso20022.readPacs002(xml);
        var id = fromEndToEnd(s.endToEndId());
        if (s.code().equals("ACSC")) {
            if (payments.move(id, "SENT", "SETTLED", null, Instant.now()) != 1) return;
            var q = quotes.findById(payments.findById(id).orElseThrow().quoteId).orElseThrow();
            ledger.move(id, "suspense", "fx", "NGN", q.sourceAmount);
            ledger.move(id, "fx", "correspondent", q.targetCurrency, q.targetAmount);
        } else if (s.code().equals("RJCT")) {
            if (payments.move(id, "SENT", "REJECTED", s.reason(), Instant.now()) != 1) return;
            refund(payments.findById(id).orElseThrow());
        }
        // Any other status is not final, so the payment stays SENT.
    }

    private void refund(Payment p) {
        var q = quotes.findById(p.quoteId).orElseThrow();
        ledger.move(p.id, "suspense", "customer:" + p.owner, "NGN", q.sourceAmount);
        ledger.move(p.id, "fees", "customer:" + p.owner, "NGN", q.fee);
    }

    private void queue(Payment p, Quote q) {
        var message = Iso20022.pacs008(new Iso20022.Transfer(endToEnd(p.id), q.targetCurrency, q.targetAmount,
                p.beneficiaryName, p.beneficiaryAccount, p.beneficiaryBic));
        // Stored encrypted, because the message holds the account number.
        db.sql("insert into outbox (msg_key, payload) values (?, ?)").params(endToEnd(p.id), sealer.convertToDatabaseColumn(message)).update();
    }

    @Scheduled(fixedDelayString = "${outbox.delay-ms:200}")
    @Transactional
    public void publish() throws Exception {
        var rows = db.sql("select id, msg_key, payload from outbox order by id limit 100 for update skip locked")
                .query((rs, n) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}).list();
        for (var row : rows) {
            kafka.send(OUT, row[1], sealer.convertToEntityAttribute(row[2])).get(10, TimeUnit.SECONDS);
            db.sql("delete from outbox where id = ?").param(Long.parseLong(row[0])).update();
        }
    }

    /** No answer yet: send the same message again, with the same id so the bank can recognise it. */
    @Scheduled(fixedDelayString = "${resend.sweep-ms:10000}")
    @Transactional
    public void resendUnanswered() {
        var now = Instant.now();
        for (var p : payments.findByStateAndUpdatedAtBefore("SENT", now.minus(resendAfter))) {
            if (payments.move(p.id, "SENT", "SENT", null, now) == 1) queue(p, quotes.findById(p.quoteId).orElseThrow());
        }
    }

    record Report(List<String> matched, List<String> amountMismatch, List<String> missingInLedger,
                  List<String> missingInStatement) {}

    @Transactional(readOnly = true)
    public Report reconcile(String camt053) {
        var expected = new HashMap<String, Quote>();
        for (var p : payments.findByState("SETTLED")) expected.put(endToEnd(p.id), quotes.findById(p.quoteId).orElseThrow());
        var report = new Report(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (var line : Iso20022.readCamt053(camt053)) {
            var q = expected.remove(line.endToEndId());
            if (q == null) report.missingInLedger().add(line.endToEndId());
            else if (q.targetAmount.compareTo(line.amount()) == 0 && q.targetCurrency.equals(line.currency())) {
                report.matched().add(line.endToEndId());
            } else report.amountMismatch().add(line.endToEndId());
        }
        report.missingInStatement().addAll(expected.keySet());
        return report;
    }

    /** ISO 20022 allows 35 characters, so the id travels without its dashes. */
    static String endToEnd(UUID id) {
        return id.toString().replace("-", "");
    }

    static UUID fromEndToEnd(String s) {
        return UUID.fromString(s.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5"));
    }

    static String mask(String account) {
        return "****" + account.substring(account.length() - 4);
    }
}
