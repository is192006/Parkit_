-- BR-26 clarification (Phase 7A correction): an expired reassignment wait is resolved
-- exactly once. If a compatible slot is available at resolution time the booking stays
-- CONFIRMED and wait_resolved_at records that; check-in is then possible until
-- scheduled_end, after which the booking becomes NO_SHOW (BR-16, no refund).

ALTER TABLE bookings ADD COLUMN wait_resolved_at TIMESTAMPTZ;

-- A resolution only exists for a wait, and never before the wait ended.
ALTER TABLE bookings ADD CONSTRAINT ck_wait_resolved CHECK (wait_resolved_at IS NULL
    OR (reassignment_wait_until IS NOT NULL AND wait_resolved_at >= reassignment_wait_until));

-- A booking that had a wait may now end as NO_SHOW (after a resolved wait).
ALTER TABLE bookings DROP CONSTRAINT ck_reassign_wait;
ALTER TABLE bookings ADD CONSTRAINT ck_reassign_wait CHECK (reassignment_wait_until IS NULL
    OR booking_status IN ('CONFIRMED','CHECKED_IN','COMPLETED','CANCELLED','NO_SHOW'));

-- NO_SHOW after a wait is only valid once the wait was resolved with a slot available.
ALTER TABLE bookings ADD CONSTRAINT ck_wait_no_show CHECK (booking_status <> 'NO_SHOW'
    OR reassignment_wait_until IS NULL OR wait_resolved_at IS NOT NULL);

-- Scheduler: resolved waits whose scheduled end has passed.
CREATE INDEX ix_bookings_wait_resolved_end ON bookings (scheduled_end)
    WHERE booking_status = 'CONFIRMED' AND wait_resolved_at IS NOT NULL;
