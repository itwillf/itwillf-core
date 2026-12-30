-- Which tickers are the same coin on two exchanges. The decision is stored and is not undone, so
-- rows are kept forever. exchange comes before other_exchange, so that a pair is stored once.
create table coin_link (
  ticker          text not null,
  exchange        text not null,
  other_exchange  text not null,
  joined_at       timestamptz not null,
  price           double precision not null, -- in dollars, when they were joined
  other_price     double precision not null,
  primary key (ticker, exchange, other_exchange),
  check (exchange collate "C" < other_exchange collate "C")
);
