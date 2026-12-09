// Run: bun test ./index.test.ts (Node strips types only and index.ts uses parameter properties). A fake api and box door on 127.0.0.1.
import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { ApiError, Kloudlite } from "./index.ts";

type Seen = { method: string; path: string; auth?: string; body: any };
type Handler = (s: Seen) => [number, unknown];

async function fake(handler: Handler) {
  const seen: Seen[] = [];
  const server = createServer(async (req: IncomingMessage, res: ServerResponse) => {
    let raw = "";
    for await (const c of req) raw += c;
    const s = { method: req.method!, path: req.url!, auth: req.headers.authorization, body: raw ? (raw[0] === "{" || raw[0] === "[" ? JSON.parse(raw) : raw) : undefined };
    seen.push(s);
    const [status, out] = handler(s);
    res.writeHead(status, { "content-type": "application/json" }).end(out === undefined ? "" : JSON.stringify(out));
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  const base = `http://127.0.0.1:${(server.address() as { port: number }).port}`;
  const kl = new Kloudlite({ baseUrl: base, token: "t0" });
  return { kl, base, seen, close: () => server.close() };
}

test("act opens a control door, then posts the input to {url}/act/{action}", async () => {
  let base = "";
  const f = await fake((s) => {
    if (s.path === "/v1/tool-boxes/cad/door?owner=acme") return [200, { url: `${base}/toolbox/tb-1`, token: "door", mode: s.body.mode }];
    if (s.path === "/toolbox/tb-1/act/eval") return [200, { text: "ok", images: [{ path: "a.png", bytes: 3, png: "AAAA" }] }];
    return [404, { error: "no" }];
  });
  base = f.base;
  const r = await f.kl.toolBoxes.eval({ box: "acme/cad", code: "cube(1)", out: ["a.png"] });
  assert.equal(r.images[0].png, "AAAA");
  assert.deepEqual(f.seen[0].body, { mode: "control" });
  assert.equal(f.seen[1].auth, "Bearer door");
  assert.deepEqual(f.seen[1].body, { code: "cube(1)", out: ["a.png"] });
  f.close();
});

test("export answers the paths it wrote; download reads them back 1 MiB at a time", async () => {
  let base = "";
  const big = "x".repeat(1024 * 1024);
  const f = await fake((s) => {
    if (s.path.endsWith("/door")) return [200, { url: `${base}/tb`, token: "d", mode: s.body.mode }];
    if (s.path === "/tb/act/export") return [200, { text: "wrote 1", images: [] }];
    if (s.path === "/tb/act/read") return [200, s.body.offset === 0 ? { text: big } : { base64: Buffer.from([0xff, 1]).toString("base64") }];
    return [404, {}];
  });
  base = f.base;
  const e = await f.kl.toolBoxes.export({ box: "cad", path: "out/plate.step" });
  assert.deepEqual(e.paths, ["out/plate.step"]);
  const bytes = await f.kl.toolBoxes.download({ box: "cad", path: "out/plate.step" });
  assert.equal(bytes.length, 1024 * 1024 + 2);
  assert.equal(bytes[1024 * 1024], 0xff);
  const reads = f.seen.filter((s) => s.path === "/tb/act/read");
  assert.deepEqual(reads.map((s) => [s.body.offset, s.body.length]), [[0, 1048576], [1048576, 1048576]]);
  assert.equal(f.seen.filter((s) => s.path.endsWith("/door")).at(-1)!.body.mode, "view");
  f.close();
});

test("embedUrl asks for an embed door and answers embed_url", async () => {
  const f = await fake(() => [200, { url: "u", token: "t", mode: "view", embed_url: "https://gw/toolbox/tb-1/embed#t" }]);
  assert.equal(await f.kl.toolBoxes.embedUrl({ box: "cad", ttlSecs: 600 }), "https://gw/toolbox/tb-1/embed#t");
  assert.deepEqual(f.seen[0].body, { mode: "view", embed: true, ttlSecs: 600 });
  f.close();
});

test("lifecycle routes and a coded refusal carry code and hint", async () => {
  const f = await fake((s) => (s.path.startsWith("/v1/tool-boxes/cad/start") ? [409, { code: "RUNNING_LIMIT", message: "too many" }] : [201, {}]));
  await f.kl.toolBoxes.create({ box: "cad", kind: "forma", running: false });
  assert.deepEqual(f.seen[0].body, { name: "cad", kind: "forma", running: false });
  await f.kl.toolBoxes.handoff({ box: "cad", agent: null });
  assert.deepEqual([f.seen[1].path, f.seen[1].body], ["/v1/tool-boxes/cad/handoff", { agent: null }]);
  const err = await f.kl.toolBoxes.start({ box: "cad" }).catch((e) => e);
  assert.ok(err instanceof ApiError);
  assert.equal(err.status, 409);
  assert.equal(err.code, "RUNNING_LIMIT");
  assert.match(err.hint!, /stop another/);
  f.close();
});

test("browser targets flatten, type sends value, and a server hint wins", async () => {
  const f = await fake((s) => (s.body?.action === "click" ? [400, { code: "AMBIGUOUS", message: "3 match", hint: "add nth" }] : [200, { ok: true }]));
  await f.kl.boxes.browserType({ box: "b", target: { text: "Message", nth: 1 }, value: "hi" });
  assert.deepEqual(f.seen[0].body, { text: "Message", nth: 1, value: "hi", action: "type" });
  await f.kl.boxes.browserSnapshot({ box: "b", maxChars: 2000, interactiveOnly: true, offset: 40 });
  assert.deepEqual(f.seen[1].body, { max_chars: 2000, interactive_only: true, offset: 40, action: "snapshot" });
  const err = await f.kl.boxes.browserClick({ box: "b", target: { x: 1, y: 2 } }).catch((e) => e);
  assert.equal(err.code, "AMBIGUOUS");
  assert.equal(err.hint, "add nth");
  assert.equal(f.seen[2].path, "/v1/boxes/b/browser/actions");
  await f.kl.boxes.browserNavigate({ box: "b", url: "https://example.com" });
  assert.deepEqual(f.seen[3].body, { url: "https://example.com", action: "navigate" });
  await f.kl.boxes.browserDoor({ box: "b", mode: "view" });
  assert.deepEqual([f.seen[4].path, f.seen[4].body], ["/v1/boxes/b/browser/door", { mode: "view" }]);
  await f.kl.boxes.browserControl({ box: "b", action: "take" });
  assert.deepEqual([f.seen[5].path, f.seen[5].body], ["/v1/boxes/b/browser/control", { action: "take" }]);
  f.close();
});

test("askHuman calls again while the state is waiting", async () => {
  let n = 0;
  const f = await fake(() => [200, ++n < 3 ? { state: "waiting", handedBack: false, remaining_secs: 10 } : { state: "handed_back", handedBack: true, controller: "agent" }]);
  const r = await f.kl.boxes.browserAskHuman({ box: "b", reason: "captcha", waitSecs: 300 });
  assert.equal(r.state, "handed_back");
  assert.equal(f.seen.length, 3);
  assert.deepEqual(f.seen[0].body, { action: "ask_human", reason: "captcha", wait_secs: 300 });
  f.close();
});

test("boxes routes and no snapshots", async () => {
  const f = await fake(() => [200, {}]);
  await f.kl.boxes.create({ box: "acme/notes", sizeGb: 2, capabilities: ["code"] });
  assert.deepEqual([f.seen[0].path, f.seen[0].body], ["/v1/boxes", { name: "notes", team: "acme", size_gb: 2, capabilities: ["code"] }]);
  await f.kl.boxes.enable({ box: "notes", memoryMb: 256 });
  assert.deepEqual([f.seen[1].method, f.seen[1].path, f.seen[1].body], ["PUT", "/v1/boxes/notes/capabilities/code", { limits: { memoryMb: 256 } }]);
  await f.kl.boxes.disable({ box: "notes" });
  assert.deepEqual([f.seen[2].method, f.seen[2].path], ["DELETE", "/v1/boxes/notes/capabilities/code"]);
  await f.kl.toolBoxes.control({ box: "cad", action: "take" });
  assert.deepEqual([f.seen[3].path, f.seen[3].body], ["/v1/tool-boxes/cad/control", { action: "take" }]);
  assert.equal("browserSandboxes" in f.kl, false);
  for (const gone of ["snapshots", "takeSnapshot", "restore", "clone"]) {
    assert.equal(gone in f.kl.boxes, false);
  }
  f.close();
});

test("box capabilities: api routes, the boxwork door and the files door", async () => {
  let base = "";
  const f = await fake((s) =>
    s.path.startsWith("/v1/boxes/docs/files") ? [200, { url: `${base}/files/vol-1`, token: "door", mode: s.body.mode }] : [200, { ok: true }],
  );
  base = f.base;
  const last = () => f.seen[f.seen.length - 1];
  await f.kl.boxes.capabilities({ box: "docs" });
  assert.deepEqual([last().method, last().path], ["GET", "/v1/boxes/docs/capabilities"]);
  await f.kl.boxes.enable({ box: "docs", capability: "mail", settings: { name: "docs", allow: ["a@b.c"] } });
  assert.deepEqual([last().method, last().path, last().body], ["PUT", "/v1/boxes/docs/capabilities/mail", { name: "docs", allow: ["a@b.c"] }]);
  await f.kl.boxes.askQuestion({ box: "docs", kind: "approve", question: "Ship?" });
  assert.deepEqual([last().method, last().path, last().body], ["POST", "/v1/boxes/docs/ask", { kind: "approve", question: "Ship?" }]);
  assert.equal("askAnswer" in f.kl.boxes, false);
  await f.kl.boxes.dataQuery({ box: "docs", sql: "select 1" });
  const [door, call] = f.seen.slice(-2);
  assert.deepEqual([door.path, door.body], ["/v1/boxes/docs/files", { mode: "write" }]);
  assert.deepEqual([call.method, call.path, call.auth, call.body], ["POST", "/boxwork/vol-1/data/query", "Bearer door", { sql: "select 1" }]);
  await f.kl.boxes.mailSend({ box: "docs", recipients: ["a@b.c"], subject: "hi", text: "yo" });
  assert.deepEqual([last().path, last().body], ["/boxwork/vol-1/mail/send", { to: ["a@b.c"], subject: "hi", text: "yo" }]);
  await f.kl.boxes.grep({ box: "docs", pattern: "todo", limit: 5 });
  assert.deepEqual([f.seen[f.seen.length - 2].body, last().method, last().path], [{ mode: "read" }, "GET", "/files/vol-1/grep?pattern=todo&limit=5"]);
  f.close();
});

test("the login is the kode config file, after arguments and the environment", () => {
  const saved = { ...process.env };
  const dir = mkdtempSync(join(tmpdir(), "kode-"));
  const write = (doc: object) => writeFileSync(join(dir, "config.json"), JSON.stringify(doc));
  for (const k of Object.keys(process.env)) if (/^(KODE_|KLOUDLITE_)/.test(k) || k === "XDG_CONFIG_HOME") delete process.env[k];
  process.env.KODE_CONFIG_DIR = dir;
  try {
    write({ api: "https://x.test/", token: "tok", expires_at: "2999-01-01T00:00:00Z", username: "u" });
    const c = new Kloudlite() as any;
    assert.deepEqual([c.baseUrl, c.token], ["https://x.test", "tok"]);
    process.env.KODE_URL = "https://env.test";
    process.env.KODE_TOKEN = "envtok";
    assert.deepEqual([(new Kloudlite() as any).baseUrl, (new Kloudlite() as any).token], ["https://env.test", "envtok"]);
    assert.equal((new Kloudlite({ token: "arg" }) as any).token, "arg");
    delete process.env.KODE_URL;
    delete process.env.KODE_TOKEN;
    write({ api: "https://dev.kloudlite.io", token: "tok", expires_at: "2999-01-01T00:00:00Z" });
    assert.equal((new Kloudlite() as any).baseUrl, "https://dev.kodespace.io");
    write({ api: "https://x.test", token: "tok", expires_at: "2001-01-01T00:00:00Z" });
    assert.throws(() => new Kloudlite(), /expired.*kode login/);
    rmSync(join(dir, "config.json"));
    assert.throws(() => new Kloudlite(), /run kode login/);
  } finally {
    for (const k of Object.keys(process.env)) if (!(k in saved)) delete process.env[k];
    Object.assign(process.env, saved);
  }
});

test("file methods go through the files door with the right mode and route", async () => {
  let base = "";
  const f = await fake((s) => (s.path.endsWith("/files") ? [200, { url: `${base}/files/vol-1`, token: "door" }] : [200, { entries: [], next_cursor: null, upload: "u1" }]));
  base = f.base;
  const b = f.kl.boxes;
  await b.write({ box: "docs", path: "/a.txt", data: "hi", makeParents: true });
  await b.mkdir({ box: "docs", path: "/d", parents: true });
  await b.move({ box: "docs", src: "/a", dst: "/b" });
  await b.rm({ box: "docs", path: "/d", recursive: true });
  await b.ls({ box: "docs", path: "/" });
  await b.stat({ box: "docs", path: "/a" });
  const calls = f.seen.filter((s) => s.path.startsWith("/files/vol-1")).map((s) => [s.method, s.path, s.body]);
  assert.deepEqual(calls, [
    ["PUT", "/files/vol-1/content?path=%2Fa.txt&mkdirs=true", "hi"],
    ["POST", "/files/vol-1/mkdir", { path: "/d", parents: true }],
    ["POST", "/files/vol-1/move", { from: "/a", to: "/b", overwrite: false }],
    ["DELETE", "/files/vol-1/content?path=%2Fd&recursive=true", undefined],
    ["GET", "/files/vol-1/list?path=%2F", undefined],
    ["GET", "/files/vol-1/stat?path=%2Fa", undefined],
  ]);
  assert.deepEqual(f.seen.filter((s) => s.path.endsWith("/files")).map((s) => s.body.mode), ["write", "write", "write", "write", "read", "read"]);
  assert.ok(f.seen.filter((s) => s.path.startsWith("/files/vol-1")).every((s) => s.auth === "Bearer door"));
  f.close();
});
