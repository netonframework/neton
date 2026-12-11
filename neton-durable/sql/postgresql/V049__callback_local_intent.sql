-- NULL preserves the historical wire-only profile and its existing snapshot digest.
ALTER TABLE nd_result_plan ADD COLUMN callback_local_effect boolean
    CHECK (callback_local_effect IS NULL OR callback_local_effect);
