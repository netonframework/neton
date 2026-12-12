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

For a V056 target offer, finish copying and verify the current target manifest
before retiring the source. The reservation lookup takes the target's exclusive
migration gate without waiting, checks the closed writer and recomputes the
manifest. If a projection is marked, the maintenance role needs SELECT and INSERT
on an empty, insertable view. A busy gate or an incomplete target is not proof
of readiness. Keep the source frozen and retry with the same plan.

Use `MigrationBatches.retireReservedOutbox` with a trusted lookup of the target's
`standbyReservation`. The source compares the full offer, including its ID, to
the one pinned before drain. A missing offer cannot downgrade the move to an
ordinary Outbox transfer. The plan-only `retireOutbox` API remains available for
ordinary transfers and for reading an already committed retirement receipt.

This preflight does not run application triggers or hold a lock across the
network. Activation repeats the checks. A later schema change or a failing
installer still requires repair at the original target, not reopening the source.

The source manifest covers the state and projection marker. The target stages
each record with its reservation, cursor and batch receipt. No application rows
are published by staging. Activation inserts the reservations and application
rows, compares both directions of the projected multiset, and opens the writer
in the same transaction. A mismatch rolls back activation. Resolve a lost response
by the original plan and receipt, not by reinstalling rows by hand.

See `tools/ci/durable_outbox_continuation_move.py` for a two-table example and
failure injection at batch commit, retirement, installation and delivery.
