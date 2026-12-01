\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
\if :{?snapshot}
SET TRANSACTION SNAPSHOT :'snapshot';
\endif

-- 복원한 DB의 이력과 스키마로 판정해 입력 보고서가 대사 범위를 낮추지 못하게 한다.
WITH schema_state AS (
    SELECT EXISTS (SELECT 1 FROM public.flyway_schema_history WHERE version = '7' AND success) AS v7,
           EXISTS (SELECT 1 FROM public.flyway_schema_history WHERE version = '8') AS has_v8_history,
           EXISTS (SELECT 1 FROM public.flyway_schema_history WHERE version = '8' AND success) AS v8,
           (SELECT count(*) FROM pg_catalog.pg_attribute
            WHERE NOT attisdropped AND (
                (attrelid = 'public.item_instances'::regclass AND attname = 'enhancement_level') OR
                (attrelid = 'public.auctions'::regclass AND attname = 'item_enhancement_level')
            )) AS spec_columns,
           (SELECT count(*) FROM (VALUES (to_regclass('public.item_option_definitions')),
                                        (to_regclass('public.item_instance_options')),
                                        (to_regclass('public.auction_item_options'))) AS specs(relation)
            WHERE relation IS NOT NULL) AS spec_tables
)
SELECT v8 AND spec_columns = 2 AND spec_tables = 3 AS report_v8,
       v7 AND ((v8 AND spec_columns = 2 AND spec_tables = 3)
            OR (NOT has_v8_history AND spec_columns = 0 AND spec_tables = 0)) AS supported_schema
FROM schema_state
\gset

\if :supported_schema
\else
DO $$
BEGIN
    RAISE EXCEPTION 'Unsupported or inconsistent V7/V8 reconciliation schema';
END;
$$;
\endif

WITH held_items AS (
    SELECT a.id AS auction_id, a.item_id, a.seller_id, i.owner_member_id,
           a.current_bid_id, b.bidder_id, b.amount AS bid_gold
    FROM public.auctions a
    LEFT JOIN public.item_instances i ON i.id = a.item_id
    LEFT JOIN public.bids b ON b.auction_id = a.id AND b.id = a.current_bid_id
    WHERE a.status = 'OPEN'
), expected_reservations AS (
    SELECT bidder_id, sum(bid_gold) AS gold
    FROM held_items
    WHERE bidder_id IS NOT NULL
    GROUP BY bidder_id
), balances AS (
    SELECT m.id AS member_id, w.available_gold, w.reserved_gold,
           coalesce(r.gold, 0) AS expected_reserved_gold
    FROM public.members m
    LEFT JOIN public.wallets w ON w.member_id = m.id
    LEFT JOIN expected_reservations r ON r.bidder_id = m.id
), supply AS (
    SELECT (SELECT outstanding_gold FROM public.gold_supply WHERE id = 1) AS outstanding_gold,
           coalesce(sum(available_gold), 0) AS available_gold,
           coalesce(sum(reserved_gold), 0) AS reserved_gold
    FROM balances
), mismatches AS (
    SELECT outstanding_gold IS DISTINCT FROM available_gold + reserved_gold AS gold_supply,
           (SELECT count(*) FROM balances
            WHERE available_gold IS NULL OR reserved_gold IS DISTINCT FROM expected_reserved_gold) AS wallets,
           (SELECT count(*) FROM held_items WHERE owner_member_id IS DISTINCT FROM seller_id) AS item_owners,
           (SELECT count(*) FROM held_items WHERE current_bid_id IS NOT NULL AND bidder_id IS NULL) AS current_bids
    FROM supply
)
SELECT jsonb_build_object(
           'gold', to_jsonb(supply),
           'wallets', coalesce((SELECT jsonb_agg(to_jsonb(b) ORDER BY b.member_id) FROM balances b), '[]'::jsonb),
           'held_items', coalesce((SELECT jsonb_agg(to_jsonb(h) ORDER BY h.auction_id) FROM held_items h), '[]'::jsonb),
           'mismatches', to_jsonb(mismatches)
       ) AS report,
       NOT gold_supply AND wallets = 0 AND item_owners = 0 AND current_bids = 0 AS valid
FROM supply CROSS JOIN mismatches
\gset

\if :report_v8
-- 같은 아이템이라도 현재 값과 경매에 등록한 당시 값은 따로 기록한다.
WITH instance_options AS (
    SELECT item_id, jsonb_agg(jsonb_build_object('code', option_code, 'value', value)
                             ORDER BY option_code COLLATE "C") AS options
    FROM public.item_instance_options
    GROUP BY item_id
), auction_options AS (
    SELECT auction_id, jsonb_agg(jsonb_build_object('code', option_code, 'value', value)
                                ORDER BY option_code COLLATE "C") AS options
    FROM public.auction_item_options
    GROUP BY auction_id
)
SELECT :'report'::jsonb || jsonb_build_object(
    'report_version', 2,
    'item_specs', coalesce((
        SELECT jsonb_agg(jsonb_build_object('item_id', i.id::text, 'enhancement_level', i.enhancement_level,
                                            'options', coalesce(o.options, '[]'::jsonb)) ORDER BY i.id)
        FROM public.item_instances i LEFT JOIN instance_options o ON o.item_id = i.id
    ), '[]'::jsonb),
    'auction_item_specs', coalesce((
        SELECT jsonb_agg(jsonb_build_object('auction_id', a.id::text, 'item_id', a.item_id::text,
                                            'item_enhancement_level', a.item_enhancement_level,
                                            'options', coalesce(o.options, '[]'::jsonb)) ORDER BY a.id)
        FROM public.auctions a LEFT JOIN auction_options o ON o.auction_id = a.id
    ), '[]'::jsonb)
) AS report
\gset
\endif

\echo :report
\if :valid
COMMIT;
\else
DO $$
BEGIN
    RAISE EXCEPTION 'Gold or held-item reconciliation failed';
END;
$$;
\endif
