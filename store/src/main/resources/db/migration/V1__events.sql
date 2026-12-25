create table event (
  id          uuid primary key,
  revision    bigint not null unique,
  coin        text not null,
  level       text not null,
  phase       text not null,
  started_at  timestamptz not null,
  updated_at  timestamptz not null,
  on_page     boolean not null,          -- false once merged into another event
  body        jsonb not null
);
create index event_latest on event (started_at desc, id) where on_page;

create table event_revision (
  event_id    uuid not null references event (id) on delete cascade,
  revision    bigint not null,
  at          timestamptz not null,
  body        jsonb not null,
  primary key (event_id, revision)
);
create index event_revision_at on event_revision (at);

create table publisher (
  id          int primary key check (id = 1),
  number      bigint not null,
  revision    bigint not null
);
insert into publisher values (1, 0, 0);

create table scanner_status (
  id          int primary key check (id = 1),
  body        jsonb not null
);
