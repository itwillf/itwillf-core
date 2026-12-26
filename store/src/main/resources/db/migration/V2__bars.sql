create table bar_chunk (
  exchange    text not null,
  bar_seconds int not null check (bar_seconds in (10, 60)),
  start_at    timestamptz not null,
  body        bytea not null,              -- compressed, see BarChunkCodec
  primary key (exchange, bar_seconds, start_at)
);
alter table bar_chunk alter column body set storage external;
-- Clean up after 5% of the blocks are deleted, not 20%, so that their space is used again sooner:
-- the plan has 5 GB.
alter table bar_chunk set (toast.autovacuum_vacuum_scale_factor = 0.05);
