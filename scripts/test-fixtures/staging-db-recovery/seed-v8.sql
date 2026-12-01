\set ON_ERROR_STOP on
BEGIN;

UPDATE public.item_instances SET enhancement_level = 4 WHERE id = 201;
UPDATE public.auctions SET item_enhancement_level = 4 WHERE id = 301;
UPDATE public.item_instances SET enhancement_level = 7 WHERE id = 202;
UPDATE public.auctions SET item_enhancement_level = 4 WHERE id = 302;

-- 경매에 등록된 적 없는 +0·옵션 없음 아이템도 대사에 포함한다.
INSERT INTO public.item_instances (id, item_definition_id, owner_member_id) OVERRIDING SYSTEM VALUE
SELECT 203, item_definition_id, 101 FROM public.item_instances WHERE id = 201;

-- 이전 취소 이력에는 등록 당시 +0과 빈 옵션 배열을 보존한다.
INSERT INTO public.auctions (id, seller_id, item_id, starting_bid_gold, status, listed_at,
    starts_at, ends_at, finalized_at, registration_request_id) OVERRIDING SYSTEM VALUE
VALUES (303, 101, 201, 100, 'CANCELLED', '2025-12-31 00:00:00+00', '2025-12-31 00:05:00+00',
        '2025-12-31 12:05:00+00', '2025-12-31 00:02:00+00', '00000000-0000-4000-8000-000000000303');

INSERT INTO public.item_instance_options (item_id, option_code, value)
VALUES (201, 'CRITICAL_RATE', 250), (201, 'ATTACK_POWER', 10), (202, 'CRITICAL_RATE', 250);
INSERT INTO public.auction_item_options (auction_id, option_code, value)
VALUES (301, 'CRITICAL_RATE', 250), (301, 'ATTACK_POWER', 10), (302, 'ATTACK_POWER', 10);

COMMIT;
