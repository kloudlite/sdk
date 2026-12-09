"""Run: python3 -m unittest. A fake api and box door on 127.0.0.1."""
import base64
import json
import os
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

import kloudlite
from kloudlite import ApiError, Kloudlite


class Fake:
    def __init__(self, handler):
        self.seen = []
        fake = self

        class H(BaseHTTPRequestHandler):
            def do_POST(self):
                raw = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                s = {"method": self.command, "path": self.path, "auth": self.headers.get("Authorization"),
                     "body": (json.loads(raw) if raw[:1] in (b"{", b"[") else raw.decode()) if raw else None}
                fake.seen.append(s)
                status, out = handler(s)
                data = json.dumps(out).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            do_GET = do_PUT = do_PATCH = do_DELETE = do_POST

            def log_message(self, *a):
                pass

        self.server = HTTPServer(("127.0.0.1", 0), H)
        self.base = f"http://127.0.0.1:{self.server.server_port}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.kl = Kloudlite(base_url=self.base, token="t0")

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class ToolBoxTest(unittest.TestCase):
    def test_act_opens_control_door_then_posts_to_act(self):
        f = Fake(lambda s: (200, {"url": f.base + "/toolbox/tb-1", "token": "door", "mode": s["body"]["mode"]})
                 if s["path"] == "/v1/tool-boxes/cad/door?owner=acme" else
                 (200, {"text": "ok", "images": [{"path": "a.png", "bytes": 3, "png": "AAAA"}]})
                 if s["path"] == "/toolbox/tb-1/act/eval" else (404, {"error": "no"}))
        self.addCleanup(f.close)
        r = f.kl.tool_boxes.eval(box="acme/cad", code="cube(1)", out=["a.png"])
        self.assertEqual(r["images"][0]["png"], "AAAA")
        self.assertEqual(f.seen[0]["body"], {"mode": "control"})
        self.assertEqual(f.seen[1]["auth"], "Bearer door")
        self.assertEqual(f.seen[1]["body"], {"code": "cube(1)", "out": ["a.png"]})

    def test_export_paths_and_chunked_download(self):
        big = "x" * (1024 * 1024)

        def h(s):
            if s["path"].endswith("/door"):
                return 200, {"url": f.base + "/tb", "token": "d", "mode": s["body"]["mode"]}
            if s["path"] == "/tb/act/export":
                return 200, {"text": "wrote 1", "images": []}
            if s["path"] == "/tb/act/read":
                return 200, {"text": big} if s["body"]["offset"] == 0 else {"base64": base64.b64encode(b"\xff\x01").decode()}
            return 404, {}
        f = Fake(h)
        self.addCleanup(f.close)
        e = f.kl.tool_boxes.export(box="cad", path="out/plate.step")
        self.assertEqual(e["paths"], ["out/plate.step"])
        data = f.kl.tool_boxes.download(box="cad", path="out/plate.step")
        self.assertEqual(len(data), 1024 * 1024 + 2)
        self.assertEqual(data[1024 * 1024], 0xFF)
        reads = [s for s in f.seen if s["path"] == "/tb/act/read"]
        self.assertEqual([[s["body"]["offset"], s["body"]["length"]] for s in reads], [[0, 1048576], [1048576, 1048576]])
        self.assertEqual([s for s in f.seen if s["path"].endswith("/door")][-1]["body"]["mode"], "view")

    def test_embed_url(self):
        f = Fake(lambda s: (200, {"url": "u", "token": "t", "mode": "view", "embed_url": "https://gw/toolbox/tb-1/embed#t"}))
        self.addCleanup(f.close)
        self.assertEqual(f.kl.tool_boxes.embed_url(box="cad", ttl_secs=600), "https://gw/toolbox/tb-1/embed#t")
        self.assertEqual(f.seen[0]["body"], {"mode": "view", "embed": True, "ttlSecs": 600})

    def test_lifecycle_and_coded_refusal(self):
        f = Fake(lambda s: (409, {"code": "RUNNING_LIMIT", "message": "too many"})
                 if s["path"].startswith("/v1/tool-boxes/cad/start") else (201, {}))
        self.addCleanup(f.close)
        f.kl.tool_boxes.create(box="cad", kind="forma", running=False)
        self.assertEqual(f.seen[0]["body"], {"name": "cad", "kind": "forma", "running": False})
        f.kl.tool_boxes.handoff(box="cad", agent=None)
        self.assertEqual((f.seen[1]["path"], f.seen[1]["body"]), ("/v1/tool-boxes/cad/handoff", {"agent": None}))
        with self.assertRaises(ApiError) as cm:
            f.kl.tool_boxes.start(box="cad")
        self.assertEqual((cm.exception.status, cm.exception.code), (409, "RUNNING_LIMIT"))
        self.assertIn("stop another", cm.exception.hint)

    def test_boxes_routes_and_no_snapshots(self):
        f = Fake(lambda s: (200, {}))
        self.addCleanup(f.close)
        f.kl.boxes.create(box="acme/notes", size_gb=2, capabilities=["code"])
        self.assertEqual((f.seen[0]["path"], f.seen[0]["body"]), (
            "/v1/boxes", {"name": "notes", "team": "acme", "size_gb": 2, "capabilities": ["code"]}))
        f.kl.boxes.enable(box="notes", memory_mb=256)
        self.assertEqual((f.seen[1]["method"], f.seen[1]["path"], f.seen[1]["body"]), (
            "PUT", "/v1/boxes/notes/capabilities/code", {"limits": {"memoryMb": 256}}))
        f.kl.boxes.disable(box="notes")
        self.assertEqual((f.seen[2]["method"], f.seen[2]["path"]), ("DELETE", "/v1/boxes/notes/capabilities/code"))
        f.kl.tool_boxes.control(box="cad", action="take")
        self.assertEqual((f.seen[3]["path"], f.seen[3]["body"]), ("/v1/tool-boxes/cad/control", {"action": "take"}))
        self.assertFalse(hasattr(f.kl, "browser_sandboxes"))
        for gone in ("snapshots", "take_snapshot", "restore", "clone"):
            self.assertFalse(hasattr(f.kl.boxes, gone))

    def test_browser_targets_flatten_and_server_hint_wins(self):
        f = Fake(lambda s: (400, {"code": "AMBIGUOUS", "message": "3 match", "hint": "add nth"})
                 if s["body"].get("action") == "click" else (200, {"ok": True}))
        self.addCleanup(f.close)
        f.kl.boxes.browser_type(box="b", target={"text": "Message", "nth": 1}, value="hi")
        self.assertEqual(f.seen[0]["body"], {"text": "Message", "nth": 1, "value": "hi", "action": "type"})
        f.kl.boxes.browser_snapshot(box="b", max_chars=2000, interactive_only=True, offset=40)
        self.assertEqual(f.seen[1]["body"], {"max_chars": 2000, "interactive_only": True, "offset": 40, "action": "snapshot"})
        with self.assertRaises(ApiError) as cm:
            f.kl.boxes.browser_click(box="b", target={"x": 1, "y": 2})
        self.assertEqual((cm.exception.code, cm.exception.hint), ("AMBIGUOUS", "add nth"))
        self.assertEqual(f.seen[2]["path"], "/v1/boxes/b/browser/actions")
        f.kl.boxes.browser_navigate(box="b", url="https://example.com")
        self.assertEqual(f.seen[3]["body"], {"action": "navigate", "url": "https://example.com"})
        f.kl.boxes.browser_door(box="b", mode="view")
        self.assertEqual((f.seen[4]["path"], f.seen[4]["body"]), ("/v1/boxes/b/browser/door", {"mode": "view"}))
        f.kl.boxes.browser_control(box="b", action="take")
        self.assertEqual((f.seen[5]["path"], f.seen[5]["body"]), ("/v1/boxes/b/browser/control", {"action": "take"}))

    def test_ask_human_loops_while_waiting(self):
        n = [0]

        def h(s):
            n[0] += 1
            return 200, ({"state": "waiting", "handedBack": False, "remaining_secs": 10} if n[0] < 3
                         else {"state": "handed_back", "handedBack": True, "controller": "agent"})
        f = Fake(h)
        self.addCleanup(f.close)
        r = f.kl.boxes.browser_ask_human(box="b", reason="captcha", wait_secs=300)
        self.assertEqual(r["state"], "handed_back")
        self.assertEqual(len(f.seen), 3)
        self.assertEqual(f.seen[0]["body"], {"action": "ask_human", "reason": "captcha", "wait_secs": 300})


class BoxCapabilityTest(unittest.TestCase):
    def setUp(self):
        def h(s):
            if s["path"].startswith("/v1/boxes/docs/files"):
                return 200, {"url": self.f.base + "/files/vol-1", "token": "door", "mode": s["body"]["mode"]}
            return 200, {"ok": True}
        self.f = Fake(h)
        self.b = self.f.kl.boxes

    def tearDown(self):
        self.f.close()

    def last(self):
        return self.f.seen[-1]

    def test_api_routes(self):
        self.b.capabilities(box="docs")
        self.assertEqual((self.last()["method"], self.last()["path"]), ("GET", "/v1/boxes/docs/capabilities"))
        self.b.enable(box="docs", capability="mail", settings={"name": "docs", "allow": ["a@b.c"]})
        self.assertEqual((self.last()["method"], self.last()["path"], self.last()["body"]),
                         ("PUT", "/v1/boxes/docs/capabilities/mail", {"name": "docs", "allow": ["a@b.c"]}))
        self.b.ask_question(box="docs", kind="approve", question="Ship?")
        self.assertEqual((self.last()["method"], self.last()["path"], self.last()["body"]),
                         ("POST", "/v1/boxes/docs/ask", {"kind": "approve", "question": "Ship?"}))
        self.assertFalse(hasattr(self.b, "ask_answer"))

    def test_boxwork_door(self):
        self.b.data_query(box="docs", sql="select 1")
        door, call = self.f.seen[-2:]
        self.assertEqual((door["path"], door["body"]), ("/v1/boxes/docs/files", {"mode": "write"}))
        self.assertEqual((call["method"], call["path"], call["auth"], call["body"]),
                         ("POST", "/boxwork/vol-1/data/query", "Bearer door", {"sql": "select 1"}))
        self.b.mail_send(box="docs", recipients=["a@b.c"], subject="hi", text="yo")
        self.assertEqual((self.last()["path"], self.last()["body"]),
                         ("/boxwork/vol-1/mail/send", {"to": ["a@b.c"], "subject": "hi", "text": "yo"}))

    def test_files_door(self):
        self.b.grep(box="docs", pattern="todo", limit=5)
        door, call = self.f.seen[-2:]
        self.assertEqual(door["body"], {"mode": "read"})
        self.assertEqual((call["method"], call["path"]), ("GET", "/files/vol-1/grep?pattern=todo&limit=5"))


class LoginTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.saved = dict(os.environ)
        for k in list(os.environ):
            if k.startswith(("KODE_", "KLOUDLITE_")) or k == "XDG_CONFIG_HOME":
                del os.environ[k]
        os.environ["KODE_CONFIG_DIR"] = self.dir

    def tearDown(self):
        os.environ.clear()
        os.environ.update(self.saved)

    def login(self, **doc):
        with open(os.path.join(self.dir, "config.json"), "w") as f:
            json.dump(doc, f)

    def test_the_kode_login_file_is_the_last_source(self):
        self.login(api="https://x.test/", token="tok", expires_at="2999-01-01T00:00:00Z", username="u")
        c = Kloudlite()
        self.assertEqual((c.base_url, c._token), ("https://x.test", "tok"))

    def test_env_beats_the_file_and_arguments_beat_env(self):
        self.login(api="https://x.test", token="tok", expires_at="2999-01-01T00:00:00Z")
        os.environ.update(KODE_URL="https://env.test", KODE_TOKEN="envtok")
        self.assertEqual((Kloudlite().base_url, Kloudlite()._token), ("https://env.test", "envtok"))
        self.assertEqual(Kloudlite(token="arg")._token, "arg")

    def test_xdg_config_home_names_the_kode_folder(self):
        del os.environ["KODE_CONFIG_DIR"]
        os.environ["XDG_CONFIG_HOME"] = self.dir
        os.mkdir(os.path.join(self.dir, "kode"))
        self.dir = os.path.join(self.dir, "kode")
        self.login(api="https://x.test", token="tok", expires_at="2999-01-01T00:00:00Z")
        self.assertEqual(Kloudlite()._token, "tok")

    def test_the_retired_host_reads_as_its_new_one(self):
        self.login(api="https://dev.kloudlite.io", token="tok", expires_at="2999-01-01T00:00:00Z")
        self.assertEqual(Kloudlite().base_url, "https://dev.kodespace.io")

    def test_missing_or_expired_login_says_run_kode_login(self):
        with self.assertRaisesRegex(RuntimeError, "run kode login"):
            Kloudlite()
        self.login(api="https://x.test", token="tok", expires_at="2001-01-01T00:00:00Z")
        with self.assertRaisesRegex(RuntimeError, "expired.*kode login"):
            Kloudlite()


class BoxFilesTest(unittest.TestCase):
    def setUp(self):
        def handler(s):
            if s["path"].startswith("/v1/boxes/docs/files"):
                return 200, {"url": self.f.base + "/files/vol-1", "token": "dt"}
            return 200, {"entries": [], "next_cursor": None, "upload": "u1"}
        self.f = Fake(handler)
        self.b = self.f.kl.boxes

    def tearDown(self):
        self.f.close()

    def test_calls_go_through_the_door_with_the_right_mode_and_route(self):
        b = self.b
        b.write(box="docs", path="/a.txt", data="hi", make_parents=True)
        b.mkdir(box="docs", path="/d", parents=True)
        b.move(box="docs", src="/a", dst="/b")
        b.rm(box="docs", path="/d", recursive=True)
        b.ls(box="docs", path="/")
        b.stat(box="docs", path="/a")
        b.read(box="docs", path="/a")
        calls = [(s["method"], s["path"], s["body"]) for s in self.f.seen if "/files/vol-1" in s["path"]]
        self.assertEqual(calls, [
            ("PUT", "/files/vol-1/content?path=%2Fa.txt&mkdirs=true", "hi"),
            ("POST", "/files/vol-1/mkdir", {"path": "/d", "parents": True}),
            ("POST", "/files/vol-1/move", {"from": "/a", "to": "/b", "overwrite": False}),
            ("DELETE", "/files/vol-1/content?path=%2Fd&recursive=true", None),
            ("GET", "/files/vol-1/list?path=%2F", None),
            ("GET", "/files/vol-1/stat?path=%2Fa", None),
            ("GET", "/files/vol-1/content?path=%2Fa", None)])
        modes = [s["body"]["mode"] for s in self.f.seen if s["path"].endswith("/files")]
        self.assertEqual(modes, ["write", "write", "write", "write", "read", "read", "read"])
        self.assertTrue(all(s["auth"] == "Bearer dt" for s in self.f.seen if "/files/vol-1" in s["path"]))

    def test_a_large_upload_goes_up_in_chunks(self):
        kloudlite.FILES_PUT_MAX, kloudlite.FILES_CHUNK = 4, 4
        self.addCleanup(lambda: setattr(kloudlite, "FILES_PUT_MAX", 64 << 20))
        self.addCleanup(lambda: setattr(kloudlite, "FILES_CHUNK", 16 << 20))
        p = os.path.join(tempfile.mkdtemp(), "u")
        open(p, "wb").write(b"abcdefghij")
        self.b.upload(box="docs", local_path=p, path="/big")
        paths = [s["path"] for s in self.f.seen if "/uploads" in s["path"]]
        self.assertEqual(paths, ["/files/vol-1/uploads?path=%2Fbig&size=10"] + [f"/files/vol-1/uploads/u1?offset={o}" for o in (0, 4, 8)]
                         + ["/files/vol-1/uploads/u1/commit"])
        self.assertEqual([s["body"] for s in self.f.seen if "?offset=" in s["path"]], ["abcd", "efgh", "ij"])


if __name__ == "__main__":
    unittest.main()
