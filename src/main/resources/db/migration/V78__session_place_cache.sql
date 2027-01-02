-- Only server-rounded areas. A null label reserves a lookup for up to 30 seconds.
create table session_place_cache (
    user_id bigint not null references app_user(id) on delete cascade,
    latitude_tenths integer not null check (latitude_tenths between -900 and 900),
    longitude_tenths integer not null check (longitude_tenths between -1800 and 1800),
    place varchar(304),
    expires_at timestamp with time zone not null,
    primary key (user_id, latitude_tenths, longitude_tenths)
);
create index idx_session_place_cache_expiry on session_place_cache(expires_at);
