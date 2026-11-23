-- 판매자별 최신순 조회와 커서 범위를 지원한다.
CREATE INDEX auctions_seller_listed_at_id_idx ON auctions (seller_id, listed_at DESC, id DESC);
