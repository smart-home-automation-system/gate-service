-- The changes of the driveway gate (HAS-553): written to garage_gate_change beside those of the garage gates, by the same
-- settle rule, and told apart by driveway - stored with the row, so the kind of a change in GET /events never depends on
-- whether the registry was read. Every row before V9 is a garage gate; a release before V9 writes false by the default
ALTER TABLE garage_gate_change
    ADD COLUMN driveway BOOLEAN NOT NULL DEFAULT FALSE;
