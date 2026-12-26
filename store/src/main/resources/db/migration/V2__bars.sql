create table bar_chunk (
  exchange    text not null,
  bar_seconds int not null check (bar_seconds in (10, 60)),
  start_at    timestamptz not null,
  body        bytea not null,              -- compressed, see BarChunkCodec
  primary key (exchange, bar_seconds, start_at)
);
alter table bar_chunk alter column body set storage external;
