# remit-rails

I built this to work through a cross-border payment from end to end: quote a rate, take the money, screen the beneficiary, send an ISO 20022 message to a correspondent bank, and settle or refund when the answer comes back.

It is a learning project. It is not connected to SWIFT or any bank.

## The flow

1. `POST /quotes` locks a rate and a 1% fee for 60 seconds. NGN to USD, GBP or EUR.
2. `POST /payments` with an `Idempotency-Key` debits the customer and queues a `pacs.008`.
3. A beneficiary that matches the screening list is held until someone with the `compliance` scope releases or rejects it.
4. A `pacs.002` comes back. `ACSC` settles. `RJCT` returns the amount and the fee.
5. `POST /ops/reconcile` compares a `camt.053` statement with what was settled.

## Choices worth explaining

- **Double entry.** Every movement is two postings in one currency. Tests check that each currency sums to zero and each balance equals its postings.
- **No overdraft under load.** A customer debit is one conditional `update`, with a database check behind it.
- **One key, one payment.** Requests with the same key take a transaction-level advisory lock, and there is a unique constraint as well.
- **Outbox.** The message is written with the debit, then published to Kafka. It can be sent twice, so it carries the same end-to-end id each time.
- **Late answers.** A status only moves a payment that is still `SENT`.
- **Sensitive data.** Beneficiary account numbers are AES-256-GCM encrypted in the database and the outbox, and masked in responses and logs.
- **XML.** DOCTYPEs are refused.

## Run it

```sh
export DB_PASSWORD=$(openssl rand -hex 16) JWT_SECRET=$(openssl rand -hex 32) DATA_KEY=$(openssl rand -base64 32)
docker compose up -d
mvn spring-boot:run
mvn verify     # tests start their own containers
```

## What is simulated or missing

- The correspondent bank is a Kafka listener. An account ending `0000` is "closed".
- The ISO 20022 messages are a small subset and are not validated against the official schemas. There are no SWIFT MT messages.
- FX rates are fixed constants. The currency position this creates is recorded but not managed.
- Screening uses three invented names and crude matching. Real sanctions screening is far harder.
- Tokens use a shared secret. The key for account numbers comes from the environment, not a key manager.
- Messages on Kafka hold the account number in clear text, so the broker would need encryption and access control.
- No claim of PCI DSS or AML compliance.
