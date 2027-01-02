-- Totals only. There is no row per person, so nobody can be looked up.
CREATE TABLE IF NOT EXISTS counts (
  period  TEXT NOT NULL, -- day, week, month, or ever (first stream, by day)
  start   TEXT NOT NULL, -- first UTC date of the period; weeks start on Monday
  app     TEXT NOT NULL, -- obs or android
  version TEXT NOT NULL,
  os      TEXT NOT NULL,
  n       INTEGER NOT NULL,
  PRIMARY KEY (period, start, app, version, os)
) WITHOUT ROWID;
