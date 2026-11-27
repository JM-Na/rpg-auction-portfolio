\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
\if :{?snapshot}
SET TRANSACTION SNAPSHOT :'snapshot';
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
