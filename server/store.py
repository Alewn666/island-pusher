#!/usr/bin/env python3
"""IslandPusher 数据层：SQLite 存储设备、消息、定时任务与投递记录。"""
import os
import sqlite3
import threading
import time
import json

DB_PATH = os.environ.get("ISLAND_DB", "/data/island.db")
_lock = threading.RLock()


def _conn():
    c = sqlite3.connect(DB_PATH, timeout=20)
    c.row_factory = sqlite3.Row
    c.execute("PRAGMA journal_mode=WAL")
    return c


def init():
    os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
    with _lock:
        c = _conn()
        c.executescript("""
        CREATE TABLE IF NOT EXISTS devices (
            token TEXT PRIMARY KEY,
            name TEXT DEFAULT '',
            model TEXT DEFAULT '',
            island INTEGER DEFAULT 0,
            focus_ver INTEGER DEFAULT 0,
            last_seen INTEGER DEFAULT 0,
            created INTEGER DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS messages (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            title TEXT NOT NULL,
            content TEXT NOT NULL DEFAULT '',
            icon TEXT DEFAULT '',
            timeout INTEGER DEFAULT 60,
            island_timeout INTEGER DEFAULT 60,
            created INTEGER DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS tasks (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT NOT NULL,
            message_id INTEGER NOT NULL,
            device_token TEXT NOT NULL DEFAULT '*',
            kind TEXT NOT NULL DEFAULT 'daily',       -- once|daily|weekly|interval|cron
            time TEXT DEFAULT '09:00',                 -- HH:MM for daily
            weekday INTEGER DEFAULT 1,                 -- 1=Mon .. 7=Sun for weekly
            at_ts INTEGER DEFAULT 0,                   -- unix ts for once
            interval_min INTEGER DEFAULT 60,           -- for interval
            cron TEXT DEFAULT '',                      -- cron expr (5 fields)
            enabled INTEGER DEFAULT 1,
            last_run INTEGER DEFAULT 0,
            created INTEGER DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS deliveries (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            task_id INTEGER DEFAULT 0,
            device_token TEXT NOT NULL,
            message_id INTEGER NOT NULL,
            payload TEXT NOT NULL,
            status TEXT DEFAULT 'pending',             -- pending|delivered
            created INTEGER DEFAULT 0,
            delivered INTEGER DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS settings (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS ota_versions (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            version_code INTEGER NOT NULL,
            version_name TEXT NOT NULL DEFAULT '',
            filename TEXT NOT NULL,
            size INTEGER DEFAULT 0,
            sha256 TEXT DEFAULT '',
            notes TEXT DEFAULT '',
            downloads INTEGER DEFAULT 0,
            created INTEGER DEFAULT 0
        );
        """)
        c.commit()
        c.close()


def get_setting(key, default=""):
    with _lock:
        c = _conn()
        r = c.execute("SELECT value FROM settings WHERE key=?", (key,)).fetchone()
        c.close()
        return r["value"] if r else default


def set_setting(key, value):
    with _lock:
        c = _conn()
        c.execute("INSERT INTO settings(key,value) VALUES(?,?) "
                  "ON CONFLICT(key) DO UPDATE SET value=excluded.value", (key, str(value)))
        c.commit()
        c.close()


# ---------------- devices ----------------
def upsert_device(token, name="", model="", island=0, focus_ver=0):
    with _lock:
        c = _conn()
        c.execute("INSERT INTO devices(token,name,model,island,focus_ver,last_seen,created) "
                  "VALUES(?,?,?,?,?,?,?) ON CONFLICT(token) DO UPDATE SET "
                  "name=excluded.name,model=excluded.model,island=excluded.island,"
                  "focus_ver=excluded.focus_ver,last_seen=excluded.last_seen",
                  (token, name, model, int(island), int(focus_ver), int(time.time()), int(time.time())))
        c.commit(); c.close()


def list_devices():
    with _lock:
        c = _conn()
        rows = [dict(r) for r in c.execute("SELECT * FROM devices ORDER BY last_seen DESC").fetchall()]
        c.close(); return rows


def delete_device(token):
    with _lock:
        c = _conn(); c.execute("DELETE FROM devices WHERE token=?", (token,)); c.commit(); c.close()


def token_exists(token):
    with _lock:
        c = _conn()
        r = c.execute("SELECT 1 FROM devices WHERE token=?", (token,)).fetchone()
        c.close(); return bool(r)


# ---------------- messages ----------------
def list_messages():
    with _lock:
        c = _conn(); rows = [dict(r) for r in c.execute("SELECT * FROM messages ORDER BY id DESC").fetchall()]; c.close(); return rows


def get_message(mid):
    with _lock:
        c = _conn(); r = c.execute("SELECT * FROM messages WHERE id=?", (mid,)).fetchone(); c.close(); return dict(r) if r else None


def save_message(title, content, icon="", timeout=60, island_timeout=60, mid=None):
    with _lock:
        c = _conn()
        if mid:
            c.execute("UPDATE messages SET title=?,content=?,icon=?,timeout=?,island_timeout=? WHERE id=?",
                      (title, content, icon, int(timeout), int(island_timeout), mid))
        else:
            c.execute("INSERT INTO messages(title,content,icon,timeout,island_timeout,created) VALUES(?,?,?,?,?,?)",
                      (title, content, icon, int(timeout), int(island_timeout), int(time.time())))
            mid = c.execute("SELECT last_insert_rowid()").fetchone()[0]
        c.commit(); c.close(); return mid


def delete_message(mid):
    with _lock:
        c = _conn(); c.execute("DELETE FROM messages WHERE id=?", (mid,)); c.commit()
        c.execute("DELETE FROM tasks WHERE message_id=?", (mid,)) if False else None
        c.commit(); c.close()


# ---------------- tasks ----------------
def list_tasks():
    with _lock:
        c = _conn(); rows = [dict(r) for r in c.execute("SELECT * FROM tasks ORDER BY id DESC").fetchall()]; c.close(); return rows


def get_task(tid):
    with _lock:
        c = _conn(); r = c.execute("SELECT * FROM tasks WHERE id=?", (tid,)).fetchone(); c.close(); return dict(r) if r else None


def save_task(d):
    with _lock:
        c = _conn()
        fields = ("name", "message_id", "device_token", "kind", "time", "weekday",
                  "at_ts", "interval_min", "cron", "enabled")
        vals = [d.get(k) if d.get(k) is not None else "" for k in fields]
        vals[1] = int(vals[1] or 0)
        vals[5] = int(vals[5] or 1)
        vals[6] = int(vals[6] or 0)
        vals[7] = int(vals[7] or 60)
        vals[9] = int(vals[9] or 1)
        if d.get("id"):
            sql = "UPDATE tasks SET " + ",".join(k + "=?" for k in fields) + " WHERE id=?"
            c.execute(sql, vals + [d["id"]])
            tid = d["id"]
        else:
            sql = "INSERT INTO tasks(" + ",".join(fields) + ",created) VALUES(" + ",".join("?" * len(fields)) + ",?)"
            c.execute(sql, vals + [int(time.time())])
            tid = c.execute("SELECT last_insert_rowid()").fetchone()[0]
        c.commit(); c.close(); return tid


def delete_task(tid):
    with _lock:
        c = _conn(); c.execute("DELETE FROM tasks WHERE id=?", (tid,)); c.commit(); c.close()


def set_task_enabled(tid, enabled):
    with _lock:
        c = _conn(); c.execute("UPDATE tasks SET enabled=? WHERE id=?", (int(enabled), tid)); c.commit(); c.close()


def mark_task_run(tid, ts):
    with _lock:
        c = _conn(); c.execute("UPDATE tasks SET last_run=? WHERE id=?", (int(ts), tid)); c.commit(); c.close()


# ---------------- deliveries ----------------
def enqueue(task_id, token, message_id, payload):
    with _lock:
        c = _conn()
        c.execute("INSERT INTO deliveries(task_id,device_token,message_id,payload,created) VALUES(?,?,?,?,?)",
                  (task_id, token, message_id, json.dumps(payload, ensure_ascii=False), int(time.time())))
        c.commit(); c.close()


def pending_for(token, limit=20):
    with _lock:
        c = _conn()
        rows = [dict(r) for r in c.execute(
            "SELECT * FROM deliveries WHERE device_token=? AND status='pending' "
            "ORDER BY id ASC LIMIT ?", (token, limit)).fetchall()]
        c.close(); return rows


def ack_delivery(did, token):
    with _lock:
        c = _conn()
        c.execute("UPDATE deliveries SET status='delivered',delivered=? WHERE id=? AND device_token=?",
                  (int(time.time()), did, token)); c.commit(); c.close()


def clean_old(days=7):
    cutoff = int(time.time()) - days * 86400
    with _lock:
        c = _conn(); c.execute("DELETE FROM deliveries WHERE created<?", (cutoff,)); c.commit(); c.close()


# ---------------- OTA 版本 ----------------
def list_ota():
    with _lock:
        c = _conn()
        rows = [dict(r) for r in c.execute(
            "SELECT * FROM ota_versions ORDER BY version_code DESC, id DESC").fetchall()]
        c.close(); return rows


def get_ota(oid):
    with _lock:
        c = _conn(); r = c.execute("SELECT * FROM ota_versions WHERE id=?", (oid,)).fetchone()
        c.close(); return dict(r) if r else None


def latest_ota():
    with _lock:
        c = _conn()
        r = c.execute("SELECT * FROM ota_versions ORDER BY version_code DESC, id DESC LIMIT 1").fetchone()
        c.close(); return dict(r) if r else None


def add_ota(version_code, version_name, filename, size, sha256, notes=""):
    with _lock:
        c = _conn()
        # 同版本号覆盖旧记录，避免列表里出现重复版本
        c.execute("DELETE FROM ota_versions WHERE version_code=?", (int(version_code),))
        c.execute("INSERT INTO ota_versions(version_code,version_name,filename,size,sha256,notes,created) "
                  "VALUES(?,?,?,?,?,?,?)",
                  (int(version_code), version_name, filename, int(size), sha256, notes, int(time.time())))
        oid = c.execute("SELECT last_insert_rowid()").fetchone()[0]
        c.commit(); c.close(); return oid


def delete_ota(oid):
    with _lock:
        c = _conn(); c.execute("DELETE FROM ota_versions WHERE id=?", (oid,)); c.commit(); c.close()


def count_ota_download(oid):
    with _lock:
        c = _conn(); c.execute("UPDATE ota_versions SET downloads=downloads+1 WHERE id=?", (oid,))
        c.commit(); c.close()
