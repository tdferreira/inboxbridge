-- One opt-in and one shared check budget per installation.
create table system_release_check (
    id bigint primary key check (id = 1),
    automatic boolean not null default false,
    latest_version varchar(32),
    checked_at timestamp with time zone,
    retry_at timestamp with time zone,
    failures integer not null default 0
);
insert into system_release_check (id) values (1);
