-- 본인 입찰 목록의 회원 조건, 최신순 정렬과 커서 범위에 사용한다.
CREATE INDEX bids_bidder_accepted_at_id_idx ON bids (bidder_id, accepted_at DESC, id DESC);
