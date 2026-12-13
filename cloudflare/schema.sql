-- Worker 会在首次请求时自动建表；此文件供本地 wrangler dev 或手动初始化使用。
CREATE TABLE IF NOT EXISTS messages (
  seq        INTEGER PRIMARY KEY AUTOINCREMENT,
  id         TEXT    NOT NULL UNIQUE,
  ts         INTEGER NOT NULL,
  dev        TEXT    NOT NULL DEFAULT '',
  env        TEXT    NOT NULL,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_created ON messages(created_at);
