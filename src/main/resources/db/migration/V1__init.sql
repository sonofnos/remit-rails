create table account (
    id       text primary key,
    currency text not null,
    balance  numeric(20,2) not null default 0,
    -- Only customer accounts are barred from going negative.
    check (id not like 'customer:%' or balance >= 0)
);
create table posting (
    id         bigint generated always as identity primary key,
    payment_id uuid,
    account    text not null references account(id),
    currency   text not null,
    amount     numeric(20,2) not null
);
create table quote (
    id              uuid primary key,
    owner           text not null,
    source_currency text not null,
    target_currency text not null,
    source_amount   numeric(20,2) not null,
    fee             numeric(20,2) not null,
    rate            numeric(20,10) not null,
    target_amount   numeric(20,2) not null,
    expires_at      timestamptz not null
);
create table payment (
    id                  uuid primary key,
    owner               text not null,
    idempotency_key     text not null,
    quote_id            uuid not null unique references quote(id),
    beneficiary_name    text not null,
    beneficiary_account text not null,
    beneficiary_bic     text not null,
    state               text not null,
    reason              text,
    updated_at          timestamptz not null,
    unique (owner, idempotency_key)
);
create table outbox (
    id      bigint generated always as identity primary key,
    msg_key text not null,
    payload text not null
);
