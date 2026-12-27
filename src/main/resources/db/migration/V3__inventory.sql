CREATE TABLE bookings (
    id bigserial PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id),
    event_id bigint NOT NULL REFERENCES events(id),
    seat_id bigint NOT NULL,
    request_key text NOT NULL CHECK (length(request_key) BETWEEN 1 AND 128),
    status text NOT NULL CHECK (status IN ('HELD','CONFIRMED','EXPIRED','REFUNDED','CANCELLED')),
    expires_at timestamptz NOT NULL,
    checked_in boolean NOT NULL DEFAULT false CHECK (NOT checked_in OR status = 'CONFIRMED'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (seat_id,event_id) REFERENCES seats(id,event_id),
    UNIQUE (user_id,request_key)
);
CREATE UNIQUE INDEX bookings_active ON bookings(seat_id) WHERE status IN ('HELD','CONFIRMED');
CREATE INDEX bookings_expiry ON bookings(expires_at) WHERE status = 'HELD';
CREATE INDEX bookings_history ON bookings(user_id,id DESC);
CREATE INDEX bookings_event ON bookings(event_id,status);

CREATE TABLE outbox (
    id bigserial PRIMARY KEY,
    kind text NOT NULL,
    booking_id bigint REFERENCES bookings(id),
    event_id bigint NOT NULL REFERENCES events(id),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    published_at timestamptz,
    CHECK ((kind = 'QUEUE') = (booking_id IS NULL))
);
CREATE INDEX outbox_pending ON outbox(id) WHERE published_at IS NULL;

CREATE TABLE waiting_room (
    id bigserial PRIMARY KEY,
    event_id bigint NOT NULL REFERENCES events(id),
    user_id bigint NOT NULL REFERENCES users(id),
    admitted_until timestamptz,
    last_seen timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (event_id,user_id)
);
CREATE INDEX waiting_fifo ON waiting_room(event_id,id);
CREATE INDEX waiting_expiry ON waiting_room((coalesce(admitted_until,last_seen)));

CREATE TABLE rate_limits (
    bucket text PRIMARY KEY,
    hits integer NOT NULL,
    expires_at timestamptz NOT NULL
);
