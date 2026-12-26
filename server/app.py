#!/usr/bin/env python3
"""IslandPusher —— 小米澎湃超级岛定时推送服务端。

Web 后台：配置消息、定时任务、查看设备与投递记录。
客户端 API：设备注册、拉取待投递消息、确认。
"""
import os
import re
import json
import time
import hmac
import hashlib
import zipfile
import functools
from flask import Flask, request, jsonify, render_template, redirect, url_for, session, g, send_from_directory

import store
import scheduler

app = Flask(__name__)
app.secret_key = os.environ.get("ISLAND_SECRET", "island-pusher-change-me")
app.config["MAX_CONTENT_LENGTH"] = 128 * 1024 * 1024  # APK 上传上限 128MB
ADMIN_USER = os.environ.get("ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("ADMIN_PASS", "admin123")
OTA_DIR = os.environ.get("ISLAND_OTA_DIR", "/data/ota")
os.makedirs(OTA_DIR, exist_ok=True)

store.init()

# gunicorn 导入 app 时不会执行 __main__，调度器需在导入时启动。
# 用进程级标志 + 环境变量避免 Flask 开发模式下 reload 重复启动。
if os.environ.get("ISLAND_NO_SCHEDULER") != "1":
    scheduler.start()


def login_required(fn):
    @functools.wraps(fn)
    def wrapper(*a, **kw):
        if not session.get("logged"):
            return redirect(url_for("login"))
        return fn(*a, **kw)
    return wrapper


def api_device_auth(fn):
    """客户端 API：靠 device token 鉴权。"""
    @functools.wraps(fn)
    def wrapper(*a, **kw):
        tok = request.headers.get("X-Device-Token") or request.args.get("token") or ""
        if not tok or not store.token_exists(tok):
            return jsonify({"ok": False, "error": "unknown device token"}), 401
        g.token = tok
        return fn(*a, **kw)
    return wrapper


# ---------------- 后台页面 ----------------
@app.route("/login", methods=["GET", "POST"])
def login():
    err = ""
    if request.method == "POST":
        u = request.form.get("username", "")
        p = request.form.get("password", "")
        if u == ADMIN_USER and hmac.compare_digest(p, ADMIN_PASS):
            session["logged"] = True
            return redirect(url_for("index"))
        err = "用户名或密码错误"
    return render_template("login.html", err=err)


@app.route("/logout")
def logout():
    session.clear()
    return redirect(url_for("login"))


@app.route("/")
@login_required
def index():
    return render_template("index.html",
                           messages=store.list_messages(),
                           tasks=store.list_tasks(),
                           devices=store.list_devices(),
                           settings={
                               "admin_user": ADMIN_USER,
                               "now": int(time.time()),
                           })


# ---------------- 后台 API：消息 ----------------
@app.route("/api/admin/messages", methods=["GET", "POST"])
@login_required
def admin_messages():
    if request.method == "GET":
        return jsonify({"items": store.list_messages()})
    d = request.get_json(silent=True) or request.form
    mid = store.save_message(
        d.get("title", ""), d.get("content", ""), d.get("icon", ""),
        d.get("timeout", 60), d.get("island_timeout", 60),
        d.get("id") or None)
    return jsonify({"ok": True, "id": mid})


@app.route("/api/admin/messages/<int:mid>", methods=["DELETE"])
@login_required
def admin_message_del(mid):
    store.delete_message(mid)
    return jsonify({"ok": True})


# ---------------- 后台 API：任务 ----------------
@app.route("/api/admin/tasks", methods=["GET", "POST"])
@login_required
def admin_tasks():
    if request.method == "GET":
        return jsonify({"items": store.list_tasks()})
    d = request.get_json(silent=True) or request.form
    tid = store.save_task(dict(d))
    return jsonify({"ok": True, "id": tid})


@app.route("/api/admin/tasks/<int:tid>", methods=["DELETE"])
@login_required
def admin_task_del(tid):
    store.delete_task(tid)
    return jsonify({"ok": True})


@app.route("/api/admin/tasks/<int:tid>/toggle", methods=["POST"])
@login_required
def admin_task_toggle(tid):
    t = store.get_task(tid)
    if not t:
        return jsonify({"ok": False, "error": "not found"}), 404
    store.set_task_enabled(tid, 0 if t["enabled"] else 1)
    return jsonify({"ok": True, "enabled": 0 if t["enabled"] else 1})


@app.route("/api/admin/tasks/<int:tid>/fire", methods=["POST"])
@login_required
def admin_task_fire(tid):
    """立即触发一次（测试用）。"""
    t = store.get_task(tid)
    if not t:
        return jsonify({"ok": False, "error": "not found"}), 404
    msg = store.get_message(int(t["message_id"]))
    if not msg:
        return jsonify({"ok": False, "error": "message missing"}), 404
    payload = {
        "title": msg["title"], "content": msg["content"], "icon": msg["icon"] or "",
        "timeout": int(msg["timeout"] or 60), "island_timeout": int(msg["island_timeout"] or 60),
        "task_id": t["id"], "task_name": t["name"],
    }
    target = str(t["device_token"] or "*")
    toks = [d["token"] for d in store.list_devices()] if target == "*" else [target]
    for tok in toks:
        store.enqueue(t["id"], tok, msg["id"], payload)
    return jsonify({"ok": True, "devices": len(toks)})


# ---------------- 后台 API：设备/记录 ----------------
@app.route("/api/admin/devices", methods=["GET"])
@login_required
def admin_devices():
    return jsonify({"items": store.list_devices()})


@app.route("/api/admin/devices/<token>", methods=["DELETE"])
@login_required
def admin_device_del(token):
    store.delete_device(token)
    return jsonify({"ok": True})


@app.route("/api/admin/stats")
@login_required
def admin_stats():
    with store._lock:
        c = store._conn()
        sent = c.execute("SELECT COUNT(*) n FROM deliveries WHERE status='delivered'").fetchone()["n"]
        pending = c.execute("SELECT COUNT(*) n FROM deliveries WHERE status='pending'").fetchone()["n"]
        c.close()
    return jsonify({"sent": sent, "pending": pending})


# ---------------- 后台 API：OTA 版本 ----------------
def _read_apk_meta(path, fallback_name):
    """从 APK 内的 assets/ota.json 读取版本信息；读不到则从文件名推断。"""
    code, name = 0, ""
    try:
        with zipfile.ZipFile(path) as z:
            names = z.namelist()
            if "AndroidManifest.xml" not in names:
                raise ValueError("不是有效的 APK（缺少 AndroidManifest.xml）")
            if "assets/ota.json" in names:
                meta = json.loads(z.read("assets/ota.json").decode("utf-8"))
                code = int(meta.get("version_code") or 0)
                name = str(meta.get("version_name") or "")
    except zipfile.BadZipFile:
        raise ValueError("不是有效的 APK 文件")
    if not name:
        m = re.search(r"[vV]?(\d+(?:\.\d+)+)", fallback_name or "")
        if m:
            name = m.group(1)
    return code, name


@app.route("/api/admin/ota", methods=["GET"])
@login_required
def admin_ota_list():
    items = store.list_ota()
    latest = items[0]["id"] if items else None
    for it in items:
        it["is_latest"] = (it["id"] == latest)
    return jsonify({"items": items})


@app.route("/api/admin/ota/upload", methods=["POST"])
@login_required
def admin_ota_upload():
    f = request.files.get("apk")
    if not f or not f.filename:
        return jsonify({"ok": False, "error": "请选择 APK 文件"}), 400
    if not f.filename.lower().endswith(".apk"):
        return jsonify({"ok": False, "error": "仅支持 .apk 文件"}), 400
    tmp = os.path.join(OTA_DIR, ".upload.tmp")
    f.save(tmp)
    try:
        code, name = _read_apk_meta(tmp, f.filename)
    except Exception as e:
        try:
            os.remove(tmp)
        except OSError:
            pass
        return jsonify({"ok": False, "error": str(e)}), 400
    form = request.form
    try:
        if form.get("version_code"):
            code = int(form.get("version_code"))
    except ValueError:
        pass
    if form.get("version_name"):
        name = form.get("version_name").strip()
    if code <= 0 or not name:
        os.remove(tmp)
        return jsonify({"ok": False, "error": "无法识别版本号，请手动填写 versionCode 与版本名"}), 400
    # 清理旧的同版本号 APK 文件
    for old in store.list_ota():
        if int(old["version_code"]) == code:
            try:
                os.remove(os.path.join(OTA_DIR, old["filename"]))
            except OSError:
                pass
    safe_name = re.sub(r"[^A-Za-z0-9._-]", "_", name)
    filename = "IslandPusher-v%s-%d.apk" % (safe_name, code)
    dst = os.path.join(OTA_DIR, filename)
    os.replace(tmp, dst)
    h = hashlib.sha256()
    with open(dst, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    size = os.path.getsize(dst)
    notes = (form.get("notes") or "").strip()
    oid = store.add_ota(code, name, filename, size, h.hexdigest(), notes)
    return jsonify({"ok": True, "id": oid, "version_code": code, "version_name": name,
                    "filename": filename, "size": size, "sha256": h.hexdigest()})


@app.route("/api/admin/ota/<int:oid>", methods=["DELETE"])
@login_required
def admin_ota_del(oid):
    it = store.get_ota(oid)
    if not it:
        return jsonify({"ok": False, "error": "not found"}), 404
    try:
        os.remove(os.path.join(OTA_DIR, it["filename"]))
    except OSError:
        pass
    store.delete_ota(oid)
    return jsonify({"ok": True})


# ---------------- 客户端 API：OTA ----------------
@app.route("/api/device/ota/latest")
def device_ota_latest():
    """返回当前最新版本信息；客户端比较 version_code 判断是否需要更新。"""
    it = store.latest_ota()
    if not it:
        return jsonify({"ok": True, "has_update": False, "latest": None})
    return jsonify({
        "ok": True,
        "latest": {
            "version_code": it["version_code"],
            "version_name": it["version_name"],
            "filename": it["filename"],
            "size": it["size"],
            "sha256": it["sha256"],
            "notes": it["notes"],
            "created": it["created"],
            "url": url_for("ota_download", filename=it["filename"], _external=True),
        },
    })


@app.route("/ota/download/<path:filename>")
def ota_download(filename):
    # 防路径穿越：只允许库里登记过的文件名
    rec = next((x for x in store.list_ota() if x["filename"] == filename), None)
    if not rec:
        return jsonify({"ok": False, "error": "file not found"}), 404
    path = os.path.join(OTA_DIR, filename)
    if not os.path.isfile(path):
        return jsonify({"ok": False, "error": "file missing"}), 404
    store.count_ota_download(rec["id"])
    resp = send_from_directory(OTA_DIR, filename,
                               mimetype="application/vnd.android.package-archive",
                               as_attachment=True, download_name=filename)
    resp.headers["Cache-Control"] = "no-store"
    resp.headers["X-OTA-SHA256"] = rec["sha256"] or ""
    return resp


# ---------------- 客户端 API ----------------
@app.route("/api/device/register", methods=["POST"])
def device_register():
    d = request.get_json(silent=True) or {}
    tok = (d.get("token") or "").strip()
    if not tok or len(tok) < 6 or len(tok) > 128:
        return jsonify({"ok": False, "error": "invalid token"}), 400
    store.upsert_device(tok, d.get("name", ""), d.get("model", ""),
                        d.get("island", 0), d.get("focus_ver", 0))
    return jsonify({"ok": True})


@app.route("/api/device/pull")
@api_device_auth
def device_pull():
    rows = store.pending_for(g.token, limit=20)
    items = [{"id": r["id"], "task_id": r["task_id"], **json.loads(r["payload"])} for r in rows]
    return jsonify({"ok": True, "items": items, "server_time": int(time.time())})


@app.route("/api/device/ack", methods=["POST"])
@api_device_auth
def device_ack():
    d = request.get_json(silent=True) or {}
    ids = d.get("ids") or []
    for i in ids:
        store.ack_delivery(int(i), g.token)
    return jsonify({"ok": True, "acked": len(ids)})


@app.route("/healthz")
def healthz():
    return jsonify({"ok": True, "ts": int(time.time())})


if __name__ == "__main__":
    app.run(host="0.0.0.0", port=int(os.environ.get("PORT", "8080")), threaded=True, use_reloader=False)
