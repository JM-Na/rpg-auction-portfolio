CREATE INDEX auctions_open_settlement_order ON auctions (ends_at, id) WHERE status = 'OPEN';
