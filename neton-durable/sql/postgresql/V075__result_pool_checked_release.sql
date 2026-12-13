-- Upgrade V057 in place. Unpooled deliveries never own a charge.
CREATE OR REPLACE FUNCTION nd_release_confirmed_async_result_pool_charge() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    expected_pool text;
    released_pool text;
BEGIN
    SELECT pool_id INTO expected_pool FROM public.nd_async_result_pool_member
    WHERE (namespace,tenant,source_id,target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id);
    DELETE FROM public.nd_async_result_pool_charge WHERE receipt_id=NEW.receipt_id
    RETURNING pool_id INTO released_pool;
    IF released_pool IS DISTINCT FROM expected_pool THEN
        RAISE EXCEPTION 'RESULT confirmation must release its original pool charge' USING ERRCODE='P0057';
    END IF;
    RETURN NEW;
END $$;
