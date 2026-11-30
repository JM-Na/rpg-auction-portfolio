\set ON_ERROR_STOP on
BEGIN;

INSERT INTO public.members (id, display_name, created_at) OVERRIDING SYSTEM VALUE
VALUES (101, 'Recovery seller', '2026-01-01 00:00:00+00'),
       (102, 'Recovery bidder', '2026-01-01 00:00:00+00');

-- 500 Gold는 이미 판매자에게 이전됐고, 300 Gold는 다음 경매에 예약되어 있다.
INSERT INTO public.wallets (member_id, available_gold, reserved_gold)
VALUES (101, 1500, 0), (102, 200, 300);
UPDATE public.gold_supply SET outstanding_gold = 2000 WHERE id = 1;

INSERT INTO public.item_instances (id, item_definition_id, owner_member_id) OVERRIDING SYSTEM VALUE
SELECT fixture.id, d.id, fixture.owner_member_id
FROM (VALUES (201, 101), (202, 102)) AS fixture(id, owner_member_id)
JOIN public.item_definitions d ON d.code = 'STARTER_DAWNPATH_SWORD';

-- 301은 종료 시각을 지났지만 아직 정산되지 않았다. 302는 낙찰자에게 이전된 거래다.
INSERT INTO public.auctions (
    id, seller_id, item_id, starting_bid_gold, status, listed_at, starts_at, ends_at, finalized_at,
    registration_request_id
) OVERRIDING SYSTEM VALUE
VALUES (301, 101, 201, 100, 'OPEN', '2026-01-02 00:00:00+00', '2026-01-02 00:05:00+00',
        '2026-01-02 12:05:00+00', NULL, '00000000-0000-4000-8000-000000000301'),
       (302, 101, 202, 100, 'CLOSED', '2026-01-01 00:00:00+00', '2026-01-01 00:05:00+00',
        '2026-01-01 12:05:00+00', '2026-01-01 12:05:00+00', '00000000-0000-4000-8000-000000000302');

INSERT INTO public.bids (id, auction_id, bidder_id, amount, accepted_at) OVERRIDING SYSTEM VALUE
VALUES (401, 301, 102, 300, '2026-01-02 00:10:00+00'),
       (402, 302, 102, 500, '2026-01-01 00:10:00+00');
UPDATE public.auctions SET current_bid_id = 401 WHERE id = 301;
UPDATE public.auctions SET current_bid_id = 402 WHERE id = 302;

COMMIT;
