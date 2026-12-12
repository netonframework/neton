# Moving application state with V056 Outbox reservations

This optional PostgreSQL contract transfers a bounded workflow record for each
spent or unspent V055 continuation. It does not discover or replicate arbitrary
tables. Without the view on either side, V056 retains its original wire format
and the operator remains responsible for all application data.

Before freezing, provision the following view on both primaries:

    public.nd_outbox_continuation_state_v1(parent_operation_id uuid, state jsonb)

* Expose exactly one row per reservation, including spent reservations. Use a
  deterministic JSON object of at most 4096 bytes in PostgreSQL JSONB text form.
  Include the application schema version, original business keys, deadlines and
  any committed local effects needed for replay. Do not include secrets, leases
  or access tokens. The page and its staging archive contain the projected data.
* Fence all changes to the projected tables through the same writer transaction
  as the reservation. Freeze schema changes and keep the view installed throughout
  the move. Use a trusted maintenance role with complete visibility on both sides.
* The target view must initially be empty. Provide an updatable view or an
  INSTEAD OF INSERT trigger that validates the application schema and scope,
  restores local rows and returns NEW. Do not perform network calls, emit new
  messages, replace conflicting rows or repeat an already recorded effect.

The source manifest covers the state and projection marker. The target stages
each record with its reservation, cursor and batch receipt. No application rows
are published by staging. Activation inserts the reservations and application
rows, compares both directions of the projected multiset, and opens the writer
in the same transaction. A mismatch rolls back activation. Resolve a lost response
by the original plan and receipt, not by reinstalling rows by hand.

See `tools/ci/durable_outbox_continuation_move.py` for a two-table example and
failure injection at batch commit, retirement, installation and delivery.
