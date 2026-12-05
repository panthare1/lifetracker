-- ============================================================
-- LifeTracker database schema (run once in Supabase SQL Editor)
-- ============================================================
-- Access model: every request must carry an "x-sync-key" header that
-- matches the secret stored in private.config. Without it, the public
-- API key alone can neither read nor write anything.
--
-- >>> CHANGE THE KEY BELOW to your own long random string <<<
-- ============================================================

create schema if not exists private;
revoke all on schema private from anon, authenticated;

create table if not exists private.config (sync_key text not null);
delete from private.config;
insert into private.config (sync_key) values ('CHANGE-ME-to-a-long-random-secret');

create or replace function public.has_sync_key()
returns boolean
language sql stable security definer
set search_path = ''
as $$
  select exists (
    select 1 from private.config c
    where c.sync_key = coalesce(
      nullif(current_setting('request.headers', true), '')::json ->> 'x-sync-key', '')
  );
$$;
grant execute on function public.has_sync_key() to anon, authenticated;

-- Per-hour app usage (phone and PC). app_id = package name / process name.
create table if not exists public.app_usage (
  device        text     not null,
  day           date     not null,
  hour          smallint not null check (hour between 0 and 23),
  app_id        text     not null,
  app_name      text,
  ms            bigint   not null default 0,   -- foreground time
  launches      int      not null default 0,   -- times opened
  notifications int      not null default 0,   -- notifications posted (phone)
  primary key (device, day, hour, app_id)
);

-- Continuous screen-on (phone) / active-use (PC) periods.
create table if not exists public.screen_sessions (
  device   text        not null,
  start_at timestamptz not null,
  end_at   timestamptz not null,
  primary key (device, start_at)
);

-- Phone unlocks per hour.
create table if not exists public.unlocks (
  device text     not null,
  day    date     not null,
  hour   smallint not null,
  count  int      not null default 0,
  primary key (device, day, hour)
);

-- Steps per hour.
create table if not exists public.steps (
  device text     not null,
  day    date     not null,
  hour   smallint not null,
  steps  int      not null default 0,
  primary key (device, day, hour)
);

-- Estimated sleep, one row per night (night = date the evening started).
create table if not exists public.sleep (
  device   text        not null,
  night    date        not null,
  start_at timestamptz not null,
  end_at   timestamptz not null,
  minutes  int         not null,
  wakeups  int         not null default 0,  -- brief phone checks during the night
  primary key (device, night)
);

do $$
declare t text;
begin
  foreach t in array array['app_usage','screen_sessions','unlocks','steps','sleep'] loop
    execute format('alter table public.%I enable row level security', t);
    execute format('drop policy if exists sync_key_access on public.%I', t);
    execute format('create policy sync_key_access on public.%I for all to anon, authenticated
                    using (public.has_sync_key()) with check (public.has_sync_key())', t);
    execute format('grant select, insert, update, delete on public.%I to anon, authenticated', t);
  end loop;
end $$;

create index if not exists app_usage_day_idx on public.app_usage (day);
create index if not exists sessions_start_idx on public.screen_sessions (start_at);
