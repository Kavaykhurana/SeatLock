create table notifications (
    id bigint primary key references outbox,
    user_id bigint not null references users,
    message text not null,
    created_at timestamptz not null
);
create index inbox on notifications(user_id,id desc);
create table event_counts (
    event_id bigint references events,
    kind text not null,
    total bigint not null,
    primary key(event_id,kind)
);
