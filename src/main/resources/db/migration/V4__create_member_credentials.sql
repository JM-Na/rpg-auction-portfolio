CREATE TABLE member_credentials (
    member_id BIGINT PRIMARY KEY REFERENCES members (id),
    login_id TEXT COLLATE "C" NOT NULL,
    password_hash TEXT NOT NULL,
    CONSTRAINT member_credentials_login_id_key UNIQUE (login_id),
    CONSTRAINT member_credentials_login_id_format CHECK (login_id ~ '^[a-z0-9_]{4,32}$')
);
