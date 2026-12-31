package com.sonofnos.remit;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.UUID;

/** Double entry: every movement is two postings in one currency that sum to zero. */
@Component
class Ledger {
    private final JdbcClient db;

    Ledger(JdbcClient db) {
        this.db = db;
    }

    void move(UUID paymentId, String from, String to, String currency, BigDecimal amount) {
        if (amount.signum() == 0) return;
        post(paymentId, from, currency, amount.negate());
        post(paymentId, to, currency, amount);
    }

    private void post(UUID paymentId, String kind, String currency, BigDecimal amount) {
        var account = kind + ":" + currency;
        db.sql("insert into account (id, currency) values (?, ?) on conflict do nothing").params(account, currency).update();
        // A customer debit is one conditional update, so concurrent payments cannot overdraw.
        int changed = db.sql("update account set balance = balance + ? where id = ? and (id not like 'customer:%' or balance + ? >= 0)")
                .params(amount, account, amount).update();
        if (changed != 1) throw new Rejected(422, "insufficient funds");
        db.sql("insert into posting (payment_id, account, currency, amount) values (?, ?, ?, ?)")
                .params(paymentId, account, currency, amount).update();
    }

    BigDecimal balance(String kind, String currency) {
        return db.sql("select balance from account where id = ?").param(kind + ":" + currency)
                .query(BigDecimal.class).optional().orElse(BigDecimal.ZERO);
    }
}
