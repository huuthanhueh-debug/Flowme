# Máy chủ AI giả lập (chuẩn OpenAI) cho test trên máy ảo: app gọi http://10.0.2.2:8766/v1
# Chạy:  python -I tools/mock_ai_server.py [log_file]
# Giả lỗi: GET /mode?stt=401&n=3 (3 lần chép lời tiếp theo trả 401) ; /mode?llm=429&n=2 ; /mode?reset=1
import datetime
import json
import re
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

LOG = sys.argv[1] if len(sys.argv) > 1 else "mock.log"
FAIL = {"stt": [0, 0], "llm": [0, 0]}  # [mã lỗi, số lần còn lại]
COUNT = {"stt": 0, "llm": 0}


def log(msg):
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(datetime.datetime.now().strftime("%H:%M:%S ") + msg + "\n")


def field(body, name):
    m = re.search(rb'name="' + name.encode() + rb'"\r\n(?:[^\r\n]+\r\n)*\r\n([^\r\n]*)', body)
    return m.group(1).decode("utf-8", "replace") if m else None


def memory_updates(user):
    """Bộ nhớ dài hạn: lần đầu thêm, lần sau cập nhật đúng #id đang có trong hồ sơ; kèm 1 mục nhạy cảm phải bị app lọc."""
    ops = []
    minh = re.search(r"#(\d+) \[person\] anh Minh", user)
    if minh:
        ops.append({"op": "update", "id": int(minh.group(1)), "kind": "person", "subject": "anh Minh",
                    "text": "Anh Minh là trưởng phòng tài chính, phụ trách ngân sách Q4.", "key": "anh-minh-vai-tro", "importance": 2})
    else:
        ops.append({"op": "add", "id": 0, "kind": "person", "subject": "anh Minh",
                    "text": "Anh Minh phụ trách ngân sách Q4.", "key": "anh-minh-vai-tro", "importance": 2})
    ops.append({"op": "add", "id": 0, "kind": "goal", "subject": "Ngân sách Q4",
                "text": "Hoàn tất báo cáo ngân sách Q4.", "key": "bao-cao-ngan-sach-q4", "importance": 3})
    ops.append({"op": "add", "id": 0, "kind": "fact", "subject": "Bạn",
                "text": "Mật khẩu wifi văn phòng là 12345678", "key": "mat-khau-wifi", "importance": 1})
    return ops


class H(BaseHTTPRequestHandler):
    def _json(self, code, obj):
        b = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        if u.path == "/mode":
            if "reset" in q:
                FAIL["stt"] = [0, 0]
                FAIL["llm"] = [0, 0]
            n = int(q.get("n", ["1"])[0])
            for k in ("stt", "llm"):
                if k in q:
                    FAIL[k] = [int(q[k][0]), n]
            log(f"MODE {FAIL}")
            return self._json(200, {"fail": FAIL, "count": COUNT})
        self._json(404, {"error": {"message": "not found"}})

    def _maybe_fail(self, kind):
        code, left = FAIL[kind]
        if left > 0:
            FAIL[kind][1] -= 1
            msg = {401: "Incorrect API key provided", 429: "Rate limit reached. Please try again in 2s.", 500: "Internal error"}.get(code, "error")
            log(f"{kind.upper()} -> giả lỗi {code} (còn {left - 1})")
            self._json(code, {"error": {"message": msg}})
            return True
        return False

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n)
        if self.path.endswith("/audio/transcriptions"):
            COUNT["stt"] += 1
            if self._maybe_fail("stt"):
                return
            has_m4a = b"ftyp" in body
            log(f"STT #{COUNT['stt']} bytes={n} m4a={has_m4a} format={field(body, 'response_format')} "
                f"lang={field(body, 'language')} model={field(body, 'model')}")
            if not has_m4a:
                return self._json(400, {"error": {"message": "expected m4a upload"}})
            return self._json(200, {"text": "...", "segments": [
                {"id": 0, "start": 0.0, "end": 2.2, "text": "Chào anh Minh, mai 3 giờ chiều mình họp ngân sách ở phòng 2 nhé."},
                {"id": 1, "start": 2.5, "end": 4.6, "text": "Ok, I will send the budget report before 5pm tomorrow."},
            ]})
        if self.path.endswith("/chat/completions"):
            COUNT["llm"] += 1
            if self._maybe_fail("llm"):
                return
            req = json.loads(body.decode("utf-8"))
            sys_msg = req["messages"][0]["content"]
            user = req["messages"][1]["content"]
            rf = req.get("response_format")
            log(f"LLM #{COUNT['llm']} model={req.get('model')} response_format={rf} system={sys_msg[:50]!r} user_len={len(user)}")
            if rf and "HỌC LẠI" in sys_msg:
                # Học lại từ hội thoại cũ: gắn nguồn là cuộc đầu tiên trong lượt
                first = re.search(r"\[#(\d+)\]", user)
                content = {"memory_updates": [
                    {"op": "add", "id": 0, "kind": "fact", "subject": "Bạn", "text": "Bạn đang chuẩn bị khai trương khách sạn.",
                     "key": "khai-truong-khach-san", "importance": 3, "conv": int(first.group(1)) if first else 0}]}
                text = json.dumps(content, ensure_ascii=False)
            elif rf:
                m = re.search(r"(\d{2})/(\d{2})/(\d{4}) (\d{2}):(\d{2})", user)
                d = datetime.date(int(m.group(3)), int(m.group(2)), int(m.group(1))) + datetime.timedelta(days=1)
                content = {
                    "title": "Họp ngân sách Q4", "emoji": "💰", "category": "Công việc",
                    "overview": "Bạn hẹn anh Minh họp ngân sách lúc 15:00 ngày mai ở phòng 2; Người A sẽ gửi báo cáo trước 17:00.",
                    "key_points": ["Họp ngân sách ở phòng 2", "Gửi báo cáo trước 17:00"],
                    "action_items": [{"text": "Gửi báo cáo ngân sách", "owner": "Người A", "due": f"{d.isoformat()}T17:00"}],
                    "events": [{"title": "Họp ngân sách với anh Minh", "start": f"{d.isoformat()}T15:00", "end": "", "location": "Phòng 2", "notes": ""}],
                    "mindmap": {"label": "Ngân sách", "children": [
                        {"label": "Cuộc họp", "children": [{"label": "15:00 ngày mai"}, {"label": "Phòng 2"}]},
                        {"label": "Báo cáo", "children": [{"label": "Gửi trước 17:00"}]},
                    ]},
                    "is_meaningful": True,
                    # Bản chép lời đánh số (#1, #2…) => app nhờ AI gán người nói cho từng dòng
                    "speaker_labels": ["Bạn" if i % 2 == 0 else "Người A" for i in range(len(re.findall(r"(?m)^#\d+ ", user)))],
                    "memory_updates": [] if "memory_updates = []" in user else memory_updates(user),
                }
                text = "```json\n" + json.dumps(content, ensure_ascii=False) + "\n```"
            else:
                ok = "KÝ ỨC" in user and "Họp ngân sách" in user
                mem = "HỒ SƠ TRÍ NHỚ DÀI HẠN" in user
                text = f"Bạn hẹn họp ngân sách lúc 15:00 ngày mai. [mock-chat] context_ok={ok} memory_ok={mem}"
            return self._json(200, {"choices": [{"message": {"role": "assistant", "content": text}}]})
        self._json(404, {"error": {"message": "not found"}})

    def log_message(self, *a):
        pass


ThreadingHTTPServer(("127.0.0.1", 8766), H).serve_forever()
