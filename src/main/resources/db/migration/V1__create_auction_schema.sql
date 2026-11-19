CREATE TABLE members (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    display_name TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE wallets (
    member_id BIGINT PRIMARY KEY REFERENCES members (id),
    available_gold BIGINT NOT NULL CHECK (available_gold >= 0),
    reserved_gold BIGINT NOT NULL CHECK (reserved_gold >= 0)
);

CREATE TABLE gold_supply (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    outstanding_gold BIGINT NOT NULL CHECK (outstanding_gold BETWEEN 0 AND 1000000000000000)
);

INSERT INTO gold_supply (id, outstanding_gold) VALUES (1, 0);

CREATE TABLE item_definitions (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL
);

CREATE TABLE item_instances (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    item_definition_id BIGINT NOT NULL REFERENCES item_definitions (id),
    owner_member_id BIGINT NOT NULL REFERENCES members (id)
);

CREATE TABLE auctions (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    seller_id BIGINT NOT NULL REFERENCES members (id),
    item_id BIGINT NOT NULL REFERENCES item_instances (id),
    starting_bid_gold BIGINT NOT NULL CHECK (starting_bid_gold BETWEEN 1 AND 1000000000),
    status TEXT NOT NULL CHECK (status IN ('OPEN', 'CLOSED', 'CANCELLED')),
    listed_at TIMESTAMPTZ NOT NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    finalized_at TIMESTAMPTZ,
    current_bid_id BIGINT,
    CONSTRAINT auctions_time_order CHECK (listed_at < starts_at AND starts_at < ends_at),
    CONSTRAINT auctions_finalized_at_matches_status
        CHECK ((status = 'OPEN') = (finalized_at IS NULL)),
    CONSTRAINT auctions_cancelled_has_no_bid
        CHECK (status <> 'CANCELLED' OR current_bid_id IS NULL)
);

CREATE UNIQUE INDEX auctions_one_open_per_item ON auctions (item_id) WHERE status = 'OPEN';

CREATE TABLE bids (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    auction_id BIGINT NOT NULL REFERENCES auctions (id),
    bidder_id BIGINT NOT NULL REFERENCES members (id),
    amount BIGINT NOT NULL CHECK (amount BETWEEN 1 AND 1000000000),
    accepted_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT bids_auction_id_key UNIQUE (auction_id, id),
    CONSTRAINT bids_auction_bidder_id_key UNIQUE (auction_id, bidder_id, id)
);

ALTER TABLE auctions
    ADD CONSTRAINT auctions_current_bid_fk
    FOREIGN KEY (id, current_bid_id) REFERENCES bids (auction_id, id);

CREATE TABLE bid_requests (
    member_id BIGINT NOT NULL REFERENCES members (id),
    auction_id BIGINT NOT NULL REFERENCES auctions (id),
    request_id UUID NOT NULL,
    requested_amount BIGINT NOT NULL,
    outcome TEXT NOT NULL CHECK (btrim(outcome) <> ''),
    bid_id BIGINT UNIQUE,
    PRIMARY KEY (member_id, auction_id, request_id),
    CONSTRAINT bid_requests_outcome_matches_bid
        CHECK ((outcome = 'ACCEPTED') = (bid_id IS NOT NULL)),
    CONSTRAINT bid_requests_bid_fk
        FOREIGN KEY (auction_id, member_id, bid_id) REFERENCES bids (auction_id, bidder_id, id)
);
