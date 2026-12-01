SET TIME ZONE 'UTC';

-- 대사 보고서는 OPEN 경매를 중심으로 확인한다. 정산한 경매와 Flyway 이력도 별도 조회한다.
SELECT jsonb_build_object(
    'gold', (SELECT outstanding_gold FROM public.gold_supply WHERE id = 1),
    'wallets', (SELECT jsonb_agg(jsonb_build_array(member_id, available_gold, reserved_gold)
                                ORDER BY member_id) FROM public.wallets),
    'items', (SELECT jsonb_agg(jsonb_build_array(id, owner_member_id) ORDER BY id) FROM public.item_instances),
    'auctions', (SELECT jsonb_agg(jsonb_build_array(id, seller_id, item_id, status, current_bid_id, finalized_at)
                                  ORDER BY id) FROM public.auctions),
    'bids', (SELECT jsonb_agg(jsonb_build_array(id, auction_id, bidder_id, amount, accepted_at)
                              ORDER BY id) FROM public.bids),
    'flyway', (SELECT jsonb_agg(to_jsonb(history) ORDER BY installed_rank)
               FROM (SELECT installed_rank, version, script, checksum, success FROM public.flyway_schema_history) history)
) AS state
\gset

\if :include_specs
SELECT :'state'::jsonb || jsonb_build_object(
    'item_specs', (SELECT jsonb_agg(jsonb_build_array(i.id::text, i.enhancement_level, coalesce((
        SELECT jsonb_agg(jsonb_build_array(o.option_code, o.value) ORDER BY o.option_code COLLATE "C")
        FROM public.item_instance_options o WHERE o.item_id = i.id
    ), '[]'::jsonb)) ORDER BY i.id) FROM public.item_instances i),
    'auction_specs', (SELECT jsonb_agg(jsonb_build_array(a.id::text, a.item_id::text,
        a.item_enhancement_level, coalesce((
            SELECT jsonb_agg(jsonb_build_array(o.option_code, o.value) ORDER BY o.option_code COLLATE "C")
            FROM public.auction_item_options o WHERE o.auction_id = a.id
        ), '[]'::jsonb)) ORDER BY a.id) FROM public.auctions a)
) AS state
\gset
\endif

\echo :state
