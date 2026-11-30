-- V5: bookings may start and end at any whole minute (BR-06.1 increment 15 min -> 1 min).
-- Approved by the project team on 2026-12-01 for the live demo. Only the time check is
-- relaxed: every existing row is on the 15-minute grid and so stays valid. No data changes.
ALTER TABLE bookings DROP CONSTRAINT ck_grid;
ALTER TABLE bookings ADD CONSTRAINT ck_grid
  CHECK (EXTRACT(EPOCH FROM scheduled_start)::BIGINT % 60 = 0
     AND EXTRACT(EPOCH FROM scheduled_end)::BIGINT % 60 = 0);
