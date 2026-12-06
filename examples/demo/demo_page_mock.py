#!/usr/bin/env python3
"""给网页演示页（static/demo/index.html）用的假后端：只回固定形状的 JSON，不写真数据。

真起应用要 DEEPSEEK_API_KEY，而这个页面上最该看的几件事——弹框上还剩多久、到点怎么收——
用真模型跑一次要等 15 分钟。所以这里造一份不耗时、可复跑的替身：

    python3 examples/demo/demo_page_mock.py                 # 问题还剩 300 秒
    PORT=8107 DELAY=3 PAST=1 python3 examples/demo/demo_page_mock.py   # 全都已经过期

然后打开 http://localhost:<端口>/demo/index.html?chat=web-1 。三个场景各验一件事：

    正常待处理  两张卡并列，各带「还剩 X 分 Y 秒」
    问题过期    卡片自己收起，对话区留一句"这一轮按「没人答」继续"
    审批过期    过期行不再算待批（真实后端同样排掉），卡片消失

它不解析请求体、不落库、不认人：只服务 static/demo/ 下的静态文件，加上五个 /api 路径。
真正校验权限、幂等、审批人名单的是应用自己，这个替身一条都不管。
"""
import json
import os
import time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
STATIC = os.path.join(REPO, "claw4j-app", "src", "main", "resources", "static")

PORT = int(os.environ.get("PORT", "8099"))
DELAY = int(os.environ.get("DELAY", "300"))     # 问题还剩多久
PAST = os.environ.get("PAST") == "1"            # 把两个期限都设到过去
FAIL = os.environ.get("FAIL", "")             # 5xx：接口回 503；drop：直接把连接掐掉
CHAT = "web-1"
SLOW = float(os.environ.get("SLOW", "0"))      # s1 的历史响应延迟，用来制造切会话竞态

# 期限只算一次：真实后端在登记那一刻算好 deadline，之后每次读都一样。
# 每次请求重算会让"同一道题"看起来是新的（前端按内容判重，期限变了就不算同一条）。
DEADLINE = (datetime.now(timezone.utc)
            + timedelta(seconds=-5 if PAST else DELAY)).isoformat().replace("+00:00", "Z")
EXPIRES = (datetime.now(timezone.utc)
           + timedelta(seconds=-5 if PAST else DELAY + 15)).isoformat().replace("+00:00", "Z")


def iso(seconds_from_now):
    at = datetime.now(timezone.utc) + timedelta(seconds=seconds_from_now)
    return at.isoformat().replace("+00:00", "Z")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def json(self, body, code=200):
        raw = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def static(self, rel):
        path = os.path.join(STATIC, rel)
        if not os.path.isfile(path):
            return self.json({"error": "not found"}, 404)
        raw = open(path, "rb").read()
        self.send_response(200)
        self.send_header("Content-Type",
                         "text/html; charset=utf-8" if rel.endswith(".html") else "text/javascript")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        path = self.path.split("?")[0]
        if FAIL and path.startswith("/api"):
            if FAIL == "drop":
                self.close_connection = True
                return
            return self.json({"error": "down"}, 503)
        if path in ("/", "/demo", "/demo/"):
            return self.static("demo/index.html")
        if path.startswith("/demo/"):
            return self.static(path.lstrip("/"))
        if path == "/api/sessions":
            return self.json({"sessions": [
                {"id": "s1", "chat": CHAT, "title": "押金口径", "lastActivityAt": iso(-60)},
                {"id": "s2", "chat": "web-2", "title": "折扣口径", "lastActivityAt": iso(-120)}],
                "nextCursor": None})
        if path == "/api/sessions/s1/messages":
            time.sleep(SLOW)
            return self.json({"turns": [
                {"role": "user", "text": "A 会话：押金逾期怎么算？", "at": iso(-120)}]})
        if path == "/api/sessions/s2/messages":
            return self.json({"turns": [
                {"role": "user", "text": "B 会话：折扣怎么批？", "at": iso(-90)}]})
        if path == "/api/chat/questions":
            return self.json({"questions": [
                {"header": "确认口径", "question": "按含税还是不含税算？",
                 "options": [{"label": "含税", "description": "价税合计"},
                             {"label": "不含税", "description": "净额"}],
                 "multiSelect": False}], "deadline": DEADLINE})
        if path == "/api/approvals":
            # 真实后端列待批时排掉了 expires_at <= now() 的行，这里照做：
            # 到期后重拉就该是空表，卡片才会自己收起来。
            if PAST:
                return self.json([])
            return self.json([{"id": "a1", "executionId": "e1", "owner": "demo",
                               "toolName": "run_sql",
                               "argsSummary": "select * from orders limit 5",
                               "status": "pending", "expired": False,
                               "expiresAt": EXPIRES, "allowAlways": True}])
        if path == "/api/chat/events":
            return self.events()
        return self.json({"error": "not found"}, 404)

    def events(self):
        """三帧一次发完，然后关连接。

        分时推送更接近真实，但无头浏览器截图时 `--virtual-time-budget` 只快进定时器、
        不快进真实网络 IO，后两帧会落在截图之后——看起来像前端丢帧。一次发完最稳。
        """
        self.close_connection = True
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()

        def send(event):
            self.wfile.write(("data: " + json.dumps(event, ensure_ascii=False) + "\n\n").encode())
            self.wfile.flush()

        try:
            # 快照的 seq 固定是 0：它先订阅后发，极小窗口内会落在增量之后，只能定状态、不参与排序，
            # 前端对它不做 seq 过滤。其余三条带递增 seq，重连再推一遍时不会把同一件事画两遍。
            send({"type": "run.snapshot", "text": "running", "at": iso(0), "seq": 0})
            send({"type": "question.pending", "text": "确认口径", "seq": 1})
            send({"type": "approval.pending", "text": "run_sql", "seq": 2})
            time.sleep(1)
        except Exception:
            pass          # 页面提前关掉是正常情况

    def do_POST(self):
        self.send_response(204)
        self.send_header("Content-Length", "0")
        self.end_headers()

    do_PATCH = do_DELETE = do_POST


if __name__ == "__main__":
    print("http://localhost:%d/demo/index.html?chat=%s" % (PORT, CHAT), flush=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
