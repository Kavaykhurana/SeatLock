ALTER TABLE bookings ADD COLUMN group_id bigint REFERENCES bookings(id);
CREATE INDEX bookings_group ON bookings(group_id, id) WHERE group_id IS NOT NULL;
