CREATE TABLE IF NOT EXISTS accounts (
    id             UUID PRIMARY KEY,
    create_key     STRING NOT NULL UNIQUE,
    partition_id   INT8 NOT NULL,
    balance        INT8 NOT NULL DEFAULT 0,
    allow_negative BOOL NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS accounts_partition_idx ON accounts (partition_id);

CREATE TABLE IF NOT EXISTS transfers (
    idem_key   STRING PRIMARY KEY,
    from_id    UUID NOT NULL,
    to_id      UUID NOT NULL,
    amount     INT8 NOT NULL,
    status     STRING NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS entries (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    idem_key   STRING NOT NULL,
    account_id UUID NOT NULL,
    amount     INT8 NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS entries_account_created_idx ON entries (account_id, created_at);