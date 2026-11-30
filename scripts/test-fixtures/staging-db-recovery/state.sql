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
);
