#!/usr/bin/env python3
"""定时调度：每分钟扫描任务，到期则向目标设备投递岛通知。"""
import time
import datetime
import threading
import json
import store

_stop = threading.Event()
_thread = None


def _match(task, now):
    """判断任务此刻是否应触发。返回 True/False。"""
    kind = task["kind"]
    last = int(task["last_run"] or 0)
    today = int(now.replace(hour=0, minute=0, second=0, microsecond=0).timestamp())

    if kind == "once":
        at = int(task["at_ts"] or 0)
        return at > 0 and int(now.timestamp()) >= at and last < at

    if kind == "daily":
        hm = str(task["time"] or "09:00")
        try:
            hh, mm = [int(x) for x in hm.split(":")[:2]]
        except Exception:
            return False
        target = today + hh * 3600 + mm * 60
        return int(now.timestamp()) >= target and last < target

    if kind == "weekly":
        hm = str(task["time"] or "09:00")
        try:
            hh, mm = [int(x) for x in hm.split(":")[:2]]
        except Exception:
            return False
        target = today + hh * 3600 + mm * 60
        wd = now.isoweekday()  # 1..7
        return int(now.timestamp()) >= target and last < target and int(task["weekday"] or 1) == wd

    if kind == "interval":
        iv = max(1, int(task["interval_min"] or 60)) * 60
        return int(now.timestamp()) - last >= iv

    if kind == "cron":
        expr = str(task["cron"] or "").strip()
        if not expr:
            return False
        parts = expr.split()
        if len(parts) != 5:
            return False
        minute, hour, dom, mon, dow = parts

        def ok(field, value, lo, hi):
            if field == "*":
                return True
            if field.startswith("*/"):
                try:
                    step = int(field[2:]); return step > 0 and (value - lo) % step == 0
                except Exception:
                    return False
            if "," in field:
                return value in [int(x) for x in field.split(",") if x.lstrip("-").isdigit()]
            try:
                return int(field) == value
            except Exception:
                return False

        if not (ok(minute, now.minute, 0, 59) and ok(hour, now.hour, 0, 23)
                and ok(dom, now.day, 1, 31) and ok(mon, now.month, 1, 12)):
            return False
        # 标准 cron 的 dow：0/7=周日；Python isoweekday：7=周日
        pydow = 7 if now.weekday() == 6 else now.weekday() + 1
        cron_dow = 0 if pydow == 7 else pydow
        if dow != "*" and not (ok(dow, cron_dow, 0, 7) or (dow in ("7",) and cron_dow == 0)):
            return False
        return last < today + now.hour * 3600 + now.minute * 60

    return False


def _payload(msg):
    """构造发给 Android 客户端的岛通知数据。"""
    return {
        "title": msg["title"],
        "content": msg["content"],
        "icon": msg["icon"] or "",
        "timeout": int(msg["timeout"] or 60),
        "island_timeout": int(msg["island_timeout"] or 60),
    }


def tick():
    now = datetime.datetime.now()
    ts = int(now.timestamp())
    tasks = store.list_tasks()
    devices = store.list_devices()
    tokens = [d["token"] for d in devices]
    for t in tasks:
        if not int(t["enabled"] or 0):
            continue
        if not _match(t, now):
            continue
        msg = store.get_message(int(t["message_id"]))
        if not msg:
            continue
        target = str(t["device_token"] or "*")
        receivers = tokens if target == "*" else [target]
        payload = _payload(msg)
        payload["task_id"] = t["id"]
        payload["task_name"] = t["name"]
        for tok in receivers:
            store.enqueue(t["id"], tok, msg["id"], payload)
        store.mark_task_run(t["id"], ts)
        print("[scheduler] fired task %s '%s' -> %d device(s)" % (t["id"], t["name"], len(receivers)), flush=True)


def loop():
    # 启动时先对齐整分钟
    while not _stop.is_set():
        now = datetime.datetime.now()
        secs = 60 - now.second
        if _stop.wait(secs):
            break
        try:
            tick()
        except Exception as e:
            print("[scheduler] error:", e, flush=True)
        # 每 10 分钟清理旧投递记录
        if int(time.time()) % 600 < 60:
            try:
                store.clean_old()
            except Exception:
                pass


def start():
    global _thread
    if _thread and _thread.is_alive():
        return
    _stop.clear()
    _thread = threading.Thread(target=loop, name="island-scheduler", daemon=True)
    _thread.start()


def stop():
    _stop.set()
