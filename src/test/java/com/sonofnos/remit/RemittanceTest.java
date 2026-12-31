package com.sonofnos.remit;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RemittanceTest {
    @ServiceConnection static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:16-alpine");
    @ServiceConnection static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");
    static final String SECRET = "test-only-" + UUID.randomUUID();
    static final String KEY = randomKey();
    static { PG.start(); KAFKA.start(); }

    static String randomKey() {
        var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("jwt.secret", () -> SECRET);
        r.add("data.key", () -> KEY);
        r.add("spring.datasource.password", PG::getPassword);
    }

    @LocalServerPort int port;
    @Autowired JsonMapper json;
    @Autowired JdbcClient db;
    @Autowired RemittanceService service;
    final HttpClient http = HttpClient.newHttpClient();

    record Reply(int status, JsonNode body) {}

    static String token(String subject, String scope) throws Exception {
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder().subject(subject)
                .claim("scope", scope).expirationTime(new Date(System.currentTimeMillis() + 600_000)).build());
        jwt.sign(new MACSigner(SECRET.getBytes()));
        return jwt.serialize();
    }

    Reply call(String who, String scope, String method, String path, String body, String type, String key) {
        try {
            var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Authorization", "Bearer " + token(who, scope)).header("Content-Type", type)
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            if (key != null) b.header("Idempotency-Key", key);
            var r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(r.statusCode(), r.body().isEmpty() ? null : json.readTree(r.body()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    Reply post(String who, String path, Object body, String key) {
        return call(who, "", "POST", path, json.writeValueAsString(body), "application/json", key);
    }

    String customer(int funds) {
        var who = "c-" + UUID.randomUUID();
        var r = call("teller", "ops", "POST", "/ops/funding",
                json.writeValueAsString(Map.of("customer", who, "amount", funds)), "application/json", null);
        assertThat(r.status()).isEqualTo(200);
        return who;
    }

    String quote(String who, int amount) {
        return post(who, "/quotes", Map.of("amount", amount, "targetCurrency", "USD"), null).body().get("id").asString();
    }

    Map<String, String> to(String quote, String name, String account) {
        return Map.of("quoteId", quote, "beneficiaryName", name, "beneficiaryAccount", account, "beneficiaryBic", "CHASUS33");
    }

    Reply pay(String who, String name, String account, int amount) {
        return post(who, "/payments", to(quote(who, amount), name, account), UUID.randomUUID().toString());
    }

    String state(String who, String id) {
        return call(who, "", "GET", "/payments/" + id, null, "application/json", null).body().get("state").asString();
    }

    void reaches(String who, String id, String state) {
        await().atMost(Duration.ofSeconds(30)).until(() -> state(who, id).equals(state));
    }

    BigDecimal balance(String who) {
        return call(who, "", "GET", "/balance", null, "application/json", null).body().get("NGN").decimalValue();
    }

    void booksBalance() {
        assertThat(db.sql("select count(*) from (select currency from posting group by currency having sum(amount) <> 0) x")
                .query(Integer.class).single()).isZero();
        assertThat(db.sql("select count(*) from account a where balance <> (select coalesce(sum(amount), 0) from posting p where p.account = a.id)")
                .query(Integer.class).single()).isZero();
    }

    @Test
    void aPaymentSettlesAndTheBooksBalance() {
        var ada = customer(100_000);
        var id = pay(ada, "John Smith", "US1234567890", 10_000).body().get("id").asString();
        reaches(ada, id, "SETTLED");
        assertThat(balance(ada)).isEqualByComparingTo("89900");
        booksBalance();
    }

    @Test
    void aRejectedPaymentReturnsTheAmountAndTheFee() {
        var ada = customer(100_000);
        var id = pay(ada, "John Smith", "US1234560000", 10_000).body().get("id").asString();
        reaches(ada, id, "REJECTED");
        assertThat(balance(ada)).isEqualByComparingTo("100000");
        booksBalance();
    }

    @Test
    void oneKeyPaysOnceEvenWhenSentAtOnce() throws Exception {
        var ada = customer(100_000);
        var body = to(quote(ada, 10_000), "John Smith", "US1234567890");
        try (var pool = Executors.newFixedThreadPool(8)) {
            var runs = IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> post(ada, "/payments", body, "same"))).toList();
            var ids = new HashSet<String>();
            for (var run : runs) ids.add(run.get().body().get("id").asString());
            assertThat(ids).hasSize(1);
        }
        assertThat(balance(ada)).isEqualByComparingTo("89900");
        var changed = new HashMap<>(body);
        changed.put("beneficiaryAccount", "US9999999999");
        assertThat(post(ada, "/payments", changed, "same").status()).isEqualTo(422);
    }

    @Test
    void concurrentPaymentsCannotOverdraw() throws Exception {
        var ada = customer(25_000);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var runs = IntStream.range(0, 10).mapToObj(i -> pool.submit(() -> pay(ada, "John Smith", "US1234567890", 10_000).status())).toList();
            var codes = new ArrayList<Integer>();
            for (var run : runs) codes.add(run.get());
            assertThat(codes).filteredOn(c -> c == 202).hasSize(2);
            assertThat(codes).filteredOn(c -> c == 422).hasSize(8);
        }
        assertThat(balance(ada)).isEqualByComparingTo("4800");
        booksBalance();
    }

    @Test
    void aListedNameIsHeldUntilComplianceDecides() {
        var ada = customer(100_000);
        var held = pay(ada, "blockedov, IVAN", "US1234567890", 10_000).body();
        assertThat(held.get("state").asString()).isEqualTo("HELD");
        var path = "/compliance/payments/" + held.get("id").asString();
        assertThat(post(ada, path, Map.of("release", true), null).status()).isEqualTo(403);
        var rejected = call("officer", "compliance", "POST", path, "{\"release\":false}", "application/json", null);
        assertThat(rejected.status()).isEqualTo(200);
        assertThat(balance(ada)).isEqualByComparingTo("100000");
        assertThat(call("officer", "compliance", "POST", path, "{\"release\":true}", "application/json", null).status()).isEqualTo(409);
        booksBalance();
    }

    @Test
    void aRepeatedOrLateStatusChangesNothing() {
        var ada = customer(100_000);
        var id = pay(ada, "John Smith", "US1234567890", 10_000).body().get("id").asString();
        reaches(ada, id, "SETTLED");
        var e2e = RemittanceService.endToEnd(UUID.fromString(id));
        service.onStatus(Iso20022.pacs002(new Iso20022.Status(e2e, "ACSC", null)));
        service.onStatus(Iso20022.pacs002(new Iso20022.Status(e2e, "RJCT", "late")));
        assertThat(state(ada, id)).isEqualTo("SETTLED");
        assertThat(balance(ada)).isEqualByComparingTo("89900");
        booksBalance();
    }

    @Test
    void aPaymentWithNoAnswerIsSentAgain() {
        var ada = customer(100_000);
        // A held payment was never sent. Marking it sent long ago is the same as a lost message.
        var id = pay(ada, "Ivan Blockedov", "US1234567890", 10_000).body().get("id").asString();
        db.sql("update payment set state = 'SENT', updated_at = now() - interval '1 hour' where id = ?::uuid").param(id).update();
        service.resendUnanswered();
        reaches(ada, id, "SETTLED");
        booksBalance();
    }

    @Test
    void theAccountNumberIsEncryptedAtRestAndMaskedOnTheWayOut() {
        var ada = customer(100_000);
        var body = pay(ada, "John Smith", "US1234567890", 10_000).body();
        assertThat(body.get("beneficiaryAccount").asString()).isEqualTo("****7890");
        assertThat(db.sql("select beneficiary_account from payment where id = ?::uuid").param(body.get("id").asString())
                .query(String.class).single()).doesNotContain("1234567890");
    }

    @Test
    void someoneElsesQuoteAndPaymentAreNotFound() {
        var ada = customer(100_000);
        var eve = customer(100_000);
        assertThat(post(eve, "/payments", to(quote(ada, 10_000), "John Smith", "US1234567890"), "k").status()).isEqualTo(404);
        var id = pay(ada, "John Smith", "US1234567890", 10_000).body().get("id").asString();
        assertThat(call(eve, "", "GET", "/payments/" + id, null, "application/json", null).status()).isEqualTo(404);
        assertThat(call(eve, "", "POST", "/ops/funding", "{}", "application/json", null).status()).isEqualTo(403);
    }

    @Test
    void anExpiredQuoteIsRefused() {
        var ada = customer(100_000);
        var quote = quote(ada, 10_000);
        db.sql("update quote set expires_at = now() - interval '1 second' where id = ?::uuid").param(quote).update();
        assertThat(post(ada, "/payments", to(quote, "John Smith", "US1234567890"), "k").status()).isEqualTo(422);
    }

    @Test
    void theStatementIsReconciledAgainstSettledPayments() {
        var ada = customer(100_000);
        var good = pay(ada, "John Smith", "US1234567890", 10_000).body().get("id").asString();
        var wrong = pay(ada, "John Smith", "US1234567890", 20_000).body().get("id").asString();
        reaches(ada, good, "SETTLED");
        reaches(ada, wrong, "SETTLED");
        var goodE2e = good.replace("-", "");
        var wrongE2e = wrong.replace("-", "");
        var xml = "<Document xmlns=\"" + Iso20022.CAMT053 + "\"><BkToCstmrStmt><Stmt>"
                + entry(goodE2e, "6.50") + entry(wrongE2e, "12.99") + entry("unknown", "1.00") + "</Stmt></BkToCstmrStmt></Document>";
        var report = call("clerk", "ops", "POST", "/ops/reconcile", xml, "application/xml", null).body();
        assertThat(report.get("matched").toString()).contains(goodE2e).doesNotContain(wrongE2e);
        assertThat(report.get("amountMismatch").toString()).contains(wrongE2e);
        assertThat(report.get("missingInLedger").toString()).contains("unknown");
        assertThat(report.get("missingInStatement").toString()).doesNotContain(goodE2e);
    }

    static String entry(String id, String amount) {
        return "<Ntry><Amt Ccy=\"USD\">" + amount + "</Amt><NtryDtls><TxDtls><Refs><EndToEndId>" + id
                + "</EndToEndId></Refs></TxDtls></NtryDtls></Ntry>";
    }

    @Test
    void aStatementWithADoctypeIsRefused() {
        var xml = "<!DOCTYPE d [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><Document xmlns=\"" + Iso20022.CAMT053 + "\">&x;</Document>";
        assertThat(call("clerk", "ops", "POST", "/ops/reconcile", xml, "application/xml", null).status()).isEqualTo(400);
    }
}
