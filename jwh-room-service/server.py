#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""JWH 房间发号服务（香港节点自托管版）。

接口与 Cloudflare Worker 版 jwh-room 完全一致，启动器不用改协议：
    GET  /                 服务信息
    GET  /api/nodes        公共中继节点列表（免口令）
    GET  /api/rooms        联机大厅房间列表（公开房 + 密码房，不含密码明文）
    POST /api/alloc        申请短号 + 房间码（可带 visibility / password）
    POST /api/beat         心跳续期（可顺带上报游戏端口）
    POST /api/release      释放短号
    GET  /api/resolve      按短号或房间码解析
    POST /api/enter        按短号进入房间（密码房校验 4 位入房密码）
    GET  /api/status       运行状态

存储：SQLite（/opt/jwh-room/rooms.db），重启不丢号。
鉴权：请求头 X-Token 或 ?token=，与 JWH_ROOM_TOKEN 比对；口令为空则放行。
"""

import json
import os
import random
import re
import secrets
import sqlite3
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

HOST = os.environ.get("JWH_BIND", "127.0.0.1")
PORT = int(os.environ.get("JWH_PORT", "8787"))
DB_PATH = os.environ.get("JWH_DB", "/opt/jwh-room/rooms.db")
TOKEN = (os.environ.get("JWH_ROOM_TOKEN") or "").strip()

DEFAULT_TTL = 5400
MIN_TTL = 60
MAX_TTL = 86400

# 心跳判活：客户端每 30 秒 beat 一次。
# STALE_SEC 内没有心跳 = 房主已关启动器 / 掉线，房间立即从大厅消失（短号也失效）。
# PURGE_SEC 后连记录一起删掉，避免表里堆积死房。
STALE_SEC = 90
PURGE_SEC = 600

# 房间可见性：private 只靠房号加入（不进大厅）；public 公开房；password 非公开密码房。
VISIBILITIES = ("private", "public", "password")
PWD_RE = re.compile(r"^\d{4}$")

# 陶瓦房间码编解码：34 字符表（去掉 I/O），16 位，且值必须能被 7 整除。
CHARS = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ"
BASE = 34
MOD = 7
SPACE = BASE ** 16

# 公共中继节点列表：以后换节点只改这里 + 重启服务，不必重新发客户端。
RELAY_NODES = [
    {"url": "tcp://43.228.79.100:11010"},
    {"url": "tcp://225284.xyz:11010"},
    {"url": "tcp://183.230.36.171:11010"},
    {"url": "tcp://easytier.weiai.org.cn:11010"},
    {"url": "tcp://et.sumnight.top:11010"},
]


# ---------- 房间码 ----------

def encode16(value):
    x = int(value)
    if x < 0 or x >= SPACE:
        raise ValueError("value out of range")
    out = [""] * 16
    for i in range(15, -1, -1):
        out[i] = CHARS[x % BASE]
        x //= BASE
    s = "".join(out)
    return "U/%s-%s-%s-%s" % (s[0:4], s[4:8], s[8:12], s[12:16])


def decode_code(code):
    s = str(code or "").strip().upper()
    s = "".join(ch for ch in s if ch.isdigit() or ("A" <= ch <= "Z"))
    if len(s) == 17 and s[0] == "U":
        s = s[1:]
    if len(s) != 16:
        return None
    v = 0
    for ch in s:
        d = CHARS.find(ch)
        if d < 0:
            return None
        v = v * BASE + d
    return v


def random_code():
    v = secrets.randbits(128) % SPACE
    v -= v % MOD
    return encode16(v)


def norm_visibility(raw):
    v = str(raw or "").strip().lower()
    return v if v in VISIBILITIES else "private"


def norm_password(raw):
    s = str(raw or "").strip()
    return s if PWD_RE.match(s) else ""


TITLE_MAX = 24


def norm_title(raw):
    """房间名称：给大厅列表看的标题，去掉控制字符并按字符截断，空则留空由客户端兜底。"""
    s = str(raw or "")
    s = "".join(ch for ch in s if ch >= " " and ch != "\x7f")
    s = s.strip()
    return s[:TITLE_MAX]


# ---------- 存储 ----------

class Store:
    def __init__(self, path):
        os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
        self.lock = threading.Lock()
        self.db = sqlite3.connect(path, check_same_thread=False)
        self.db.row_factory = sqlite3.Row
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS rooms ("
            " short TEXT PRIMARY KEY,"
            " code TEXT NOT NULL UNIQUE,"
            " player TEXT NOT NULL DEFAULT '',"
            " port INTEGER NOT NULL DEFAULT 0,"
            " ttl INTEGER NOT NULL,"
            " expires INTEGER NOT NULL,"
            " visibility TEXT NOT NULL DEFAULT 'private',"
            " pwd TEXT NOT NULL DEFAULT '',"
            " title TEXT NOT NULL DEFAULT '',"
            " last_beat INTEGER NOT NULL DEFAULT 0)"
        )
        # 老库迁移：1.0.34 之前的 rooms 表没有 visibility / pwd 两列。
        cols = {r["name"] for r in self.db.execute("PRAGMA table_info(rooms)").fetchall()}
        if "visibility" not in cols:
            self.db.execute("ALTER TABLE rooms ADD COLUMN visibility TEXT NOT NULL DEFAULT 'private'")
        if "pwd" not in cols:
            self.db.execute("ALTER TABLE rooms ADD COLUMN pwd TEXT NOT NULL DEFAULT ''")
        # 1.0.35 增加心跳时间。老行按「刚心跳过」处理，让现存房主的心跳能立刻续上，
        # 已经没人管的死房则在 STALE_SEC 后自动从大厅消失。
        if "last_beat" not in cols:
            self.db.execute("ALTER TABLE rooms ADD COLUMN last_beat INTEGER NOT NULL DEFAULT 0")
            self.db.execute("UPDATE rooms SET last_beat=? WHERE last_beat=0", (self._now(),))
        # 1.0.46 增加房间名称：大厅列表改显房主进的存档名，房号只留在房内可见。
        if "title" not in cols:
            self.db.execute("ALTER TABLE rooms ADD COLUMN title TEXT NOT NULL DEFAULT ''")
        self.db.execute("CREATE INDEX IF NOT EXISTS idx_rooms_code ON rooms(code)")
        self.db.execute("CREATE INDEX IF NOT EXISTS idx_rooms_expires ON rooms(expires)")
        self.db.execute("CREATE INDEX IF NOT EXISTS idx_rooms_vis ON rooms(visibility)")
        self.db.commit()

    @staticmethod
    def _now():
        return int(time.time())

    def _sweep(self):
        now = self._now()
        self.db.execute("DELETE FROM rooms WHERE expires <= ?", (now,))
        self.db.execute("DELETE FROM rooms WHERE last_beat < ?", (now - PURGE_SEC,))
        self.db.commit()

    def _alive(self, rec):
        """心跳在 STALE_SEC 内才算活着：房主关掉启动器后，房号立即失效。"""
        try:
            return int(rec["last_beat"] or 0) >= self._now() - STALE_SEC
        except (KeyError, TypeError, ValueError):
            return True

    def alloc(self, ttl, player, visibility="private", password="", title=""):
        vis = norm_visibility(visibility)
        pwd = norm_password(password) if vis == "password" else ""
        title = norm_title(title)
        with self.lock:
            self._sweep()
            for _ in range(40):
                short = str(100000 + random.randrange(900000))
                if self.db.execute("SELECT 1 FROM rooms WHERE short=?", (short,)).fetchone():
                    continue
                code = random_code()
                for _ in range(5):
                    if not self.db.execute("SELECT 1 FROM rooms WHERE code=?", (code,)).fetchone():
                        break
                    code = random_code()
                if self.db.execute("SELECT 1 FROM rooms WHERE code=?", (code,)).fetchone():
                    continue
                expires = self._now() + ttl
                try:
                    self.db.execute(
                        "INSERT INTO rooms(short,code,player,port,ttl,expires,visibility,pwd,title,last_beat)"
                        " VALUES(?,?,?,?,?,?,?,?,?,?)",
                        (short, code, player, 0, ttl, expires, vis, pwd, title, self._now()),
                    )
                    self.db.commit()
                except sqlite3.IntegrityError:
                    self.db.rollback()
                    continue
                return {
                    "ok": True, "short": short, "code": code,
                    "expires": expires, "ttl": ttl, "visibility": vis,
                    "title": title,
                }
            return None

    def beat(self, short, port):
        with self.lock:
            self._sweep()
            row = self.db.execute("SELECT * FROM rooms WHERE short=?", (short,)).fetchone()
            if not row:
                return None
            expires = self._now() + (row["ttl"] or DEFAULT_TTL)
            p = row["port"]
            if port is not None and 0 < port < 65536:
                p = int(port)
            self.db.execute("UPDATE rooms SET expires=?, port=?, last_beat=? WHERE short=?",
                            (expires, p, self._now(), short))
            self.db.commit()
            return {"ok": True, "short": short, "expires": expires, "port": p or 0}

    def release(self, short):
        with self.lock:
            cur = self.db.execute("DELETE FROM rooms WHERE short=?", (short,))
            self.db.commit()
            return cur.rowcount > 0

    def by_short(self, short):
        with self.lock:
            self._sweep()
            row = self.db.execute("SELECT * FROM rooms WHERE short=?", (short,)).fetchone()
            if not row or not self._alive(row):
                return None
            return dict(row)

    def by_code(self, code):
        with self.lock:
            self._sweep()
            row = self.db.execute("SELECT * FROM rooms WHERE code=?", (code,)).fetchone()
            if not row or not self._alive(row):
                return None
            return dict(row)

    def listed(self, limit=120):
        """联机大厅列表：只出心跳还活着的公开房与非公开密码房，密码永远不下发。"""
        with self.lock:
            self._sweep()
            rows = self.db.execute(
                "SELECT short,player,port,visibility,expires,title FROM rooms"
                " WHERE visibility IN ('public','password') AND last_beat >= ?"
                " ORDER BY (port > 0) DESC, expires DESC LIMIT ?",
                (self._now() - STALE_SEC, limit),
            ).fetchall()
            return [dict(r) for r in rows]

    def status(self):
        with self.lock:
            self._sweep()
            total = self.db.execute("SELECT COUNT(*) AS n FROM rooms").fetchone()["n"]
            listed = self.db.execute(
                "SELECT COUNT(*) AS n FROM rooms WHERE visibility IN ('public','password')"
                " AND last_beat >= ?",
                (self._now() - STALE_SEC,),
            ).fetchone()["n"]
            rows = self.db.execute(
                "SELECT short,player,expires FROM rooms ORDER BY expires DESC LIMIT 10"
            ).fetchall()
            alive = self.db.execute(
                "SELECT COUNT(*) AS n FROM rooms WHERE last_beat >= ?",
                (self._now() - STALE_SEC,),
            ).fetchone()["n"]
            return {
                "ok": True,
                "rooms": total,
                "alive": alive,
                "listed": listed,
                "stale_sec": STALE_SEC,
                "now": self._now(),
                "sample": [dict(r) for r in rows],
            }


STORE = Store(DB_PATH)


def clamp_ttl(raw):
    try:
        n = float(raw)
    except (TypeError, ValueError):
        return DEFAULT_TTL
    if n != n or n <= 0:  # NaN / 负数
        return DEFAULT_TTL
    return max(MIN_TTL, min(MAX_TTL, int(n)))


# ---------- HTTP ----------

class Handler(BaseHTTPRequestHandler):
    server_version = "jwh-room/1.2"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # 交给 systemd journald 收
        print("%s - %s" % (self.address_string(), fmt % args), flush=True)

    def _send(self, data, status=200):
        body = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _body(self):
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = 0
        if n <= 0:
            return {}
        raw = self.rfile.read(min(n, 65536))
        try:
            data = json.loads(raw.decode("utf-8"))
        except Exception:
            return {}
        return data if isinstance(data, dict) else {}

    def _authed(self, url, params):
        if not TOKEN:
            return True
        got = (self.headers.get("X-Token") or (params.get("token", [""])[0]) or "").strip()
        return got == TOKEN

    def do_GET(self):
        u = urlparse(self.path)
        path = u.path
        q = parse_qs(u.query, keep_blank_values=True)

        if path == "/":
            return self._send({
                "ok": True,
                "service": "JWH 房间发号服务",
                "backend": "HongKong node (python + sqlite)",
                "endpoints": ["/api/alloc", "/api/resolve", "/api/enter", "/api/rooms",
                              "/api/beat", "/api/release", "/api/status"],
            })
        if path == "/api/nodes":
            return self._send(RELAY_NODES)
        if path == "/healthz":
            return self._send({"ok": True})

        if not path.startswith("/api/"):
            return self._send({"ok": False, "error": "未知接口。"}, 404)
        if not self._authed(u, q):
            return self._send({"ok": False, "error": "口令不对。"}, 403)

        if path == "/api/rooms":
            try:
                limit = int((q.get("limit", ["120"])[0] or "120").strip())
            except ValueError:
                limit = 120
            limit = max(1, min(200, limit))
            rooms = STORE.listed(limit)
            for r in rooms:
                r["ready"] = 1 if (r.get("port") or 0) > 0 else 0
                r["id"] = r.get("short") or ""      # 列表条目句柄；房号本身不再对外展示
                r["title"] = r.get("title") or ""
            return self._send({"ok": True, "now": int(time.time()), "rooms": rooms})

        if path == "/api/resolve":
            short = (q.get("short", [""])[0] or "").strip()
            code = (q.get("code", [""])[0] or "").strip()
            if short:
                rec = STORE.by_short(short)
                if not rec:
                    return self._send({"ok": False, "error": "短号不存在或已过期。"}, 404)
                return self._send({
                    "ok": True, "short": rec["short"], "code": rec["code"],
                    "player": rec["player"], "port": rec["port"] or 0,
                    "expires": rec["expires"], "visibility": rec["visibility"],
                    "title": rec["title"] or "",
                })
            if code:
                v = decode_code(code)
                if v is None:
                    return self._send({"ok": False, "error": "房间码格式不对。"}, 400)
                canonical = encode16(v)
                rec = STORE.by_code(canonical)
                if not rec:
                    return self._send({"ok": False, "error": "这个房间码没有对应的短号。"}, 404)
                return self._send({
                    "ok": True, "short": rec["short"], "code": canonical,
                    "player": rec["player"], "port": rec["port"] or 0,
                    "expires": rec["expires"], "visibility": rec["visibility"],
                    "title": rec["title"] or "",
                })
            return self._send({"ok": False, "error": "需要 short 或 code 参数。"}, 400)

        if path == "/api/status":
            return self._send(STORE.status())

        return self._send({"ok": False, "error": "未知接口。"}, 404)

    def do_POST(self):
        u = urlparse(self.path)
        path = u.path
        q = parse_qs(u.query, keep_blank_values=True)

        if not path.startswith("/api/"):
            return self._send({"ok": False, "error": "未知接口。"}, 404)
        if not self._authed(u, q):
            return self._send({"ok": False, "error": "口令不对。"}, 403)

        if path == "/api/alloc":
            body = self._body()
            ttl = clamp_ttl(body.get("ttl"))
            player = str(body.get("player") if body.get("player") is not None else "")[:32]
            vis = norm_visibility(body.get("visibility"))
            pwd = norm_password(body.get("password"))
            if vis == "password" and not pwd:
                return self._send({"ok": False, "error": "密码房需要 4 位数字入房密码。"}, 400)
            res = STORE.alloc(ttl, player, vis, pwd, norm_title(body.get("title")))
            if res is None:
                return self._send({"ok": False, "error": "号池已满，请稍后再试。"}, 503)
            return self._send(res)

        if path == "/api/enter":
            body = self._body()
            short = str(body.get("short") if body.get("short") is not None else "").strip()
            pwd = str(body.get("password") if body.get("password") is not None else "").strip()
            rec = STORE.by_short(short)
            if not rec:
                return self._send({"ok": False, "error": "房间不存在或已关闭。"}, 404)
            if rec["visibility"] == "password":
                if not PWD_RE.match(pwd):
                    return self._send({"ok": False, "error": "请输入 4 位数字入房密码。"}, 400)
                if pwd != (rec["pwd"] or ""):
                    return self._send({"ok": False, "error": "入房密码不对。"}, 403)
            return self._send({
                "ok": True, "short": rec["short"], "code": rec["code"],
                "player": rec["player"], "port": rec["port"] or 0,
                "visibility": rec["visibility"], "title": rec["title"] or "",
            })

        if path == "/api/beat":
            body = self._body()
            short = str(body.get("short") if body.get("short") is not None else "").strip()
            port = body.get("port")
            try:
                port = int(port) if port not in (None, "") else None
            except (TypeError, ValueError):
                port = None
            res = STORE.beat(short, port)
            if res is None:
                return self._send({"ok": False, "error": "短号不存在或已过期。"}, 404)
            return self._send(res)

        if path == "/api/release":
            body = self._body()
            short = str(body.get("short") if body.get("short") is not None else "").strip()
            return self._send({"ok": True, "released": STORE.release(short)})

        return self._send({"ok": False, "error": "未知接口。"}, 404)


class Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 128  # 开局瞬间几十个请求一起进来也不掉连接


def main():
    srv = Server((HOST, PORT), Handler)
    print("jwh-room listening on %s:%d (db=%s, auth=%s)"
          % (HOST, PORT, DB_PATH, "on" if TOKEN else "off"), flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
