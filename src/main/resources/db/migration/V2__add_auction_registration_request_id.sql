-- V1 auctions predate registration request IDs. The registration API supplies a UUID for every new listing.
ALTER TABLE auctions
    ADD COLUMN registration_request_id UUID,
    ADD CONSTRAINT auctions_seller_registration_request_key UNIQUE (seller_id, registration_request_id);
