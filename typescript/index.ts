/**
 * Kloudlite SDK for TypeScript — zero dependencies, built on `fetch`.
 *
 * Runtime: ESM; Node 20.16+ or Bun (global `fetch` and `AbortSignal.timeout`; the login file is read with
 * `process.getBuiltinModule`, so there is no top-level await and no import of `node:fs`).
 * A runtime without `fs` (a browser) must pass `baseUrl` and `token`.
 *
 * Every module hangs off the one client, and every method takes ONE options object, so no caller
 * ever has to remember argument order:
 *
 *     import { Kloudlite } from "./index.ts";
 *     const kl = new Kloudlite();   // the login of `kode`; see "Discovery" below
 *     const workspaces = await kl.workspaces.list();
 *
 * Discovery: the API origin and the token each come from the first source that has one:
 * 1. the options `baseUrl` / `token`; 2. the environment `KODE_URL` / `KODE_TOKEN` (`KLOUDLITE_URL` /
 * `KLOUDLITE_TOKEN` still work); 3. `api` / `token` in the `kode` login, `config.json` in `KODE_CONFIG_DIR`
 * (`KLOUDLITE_CONFIG_DIR` still works), else `$XDG_CONFIG_HOME/kode`, else `~/.config/kode`.
 * `/v1` is added to the origin. With no token, or an expired login, the constructor throws an Error
 * carrying `no Kode login: pass token=, set KODE_TOKEN, or run kode login`.
 *
 * Option names are camelCase everywhere (`quotaGb`, `snapshot`, `timeoutS`); the
 * SDK maps them onto whatever the wire spells (`quota_gb`, `snapshot_id`,
 * `timeout_secs`). {@link Kloudlite.request} is the low-level escape hatch and takes the wire as-is.
 */

if (typeof fetch !== "function" || typeof AbortSignal?.timeout !== "function") {
  throw new Error("kloudlite SDK needs fetch and AbortSignal.timeout: Node 20.16+ or Bun");
}

export const VERSION = "0.9.0";
const USER_AGENT = `kloudlite-sdk-typescript/${VERSION}`;
const NO_LOGIN = "no Kode login: pass token=, set KODE_TOKEN, or run kode login";
const EXPIRED = "the Kode login has expired: run kode login";
/** The CLI moved its api here; a saved login against the old host is read as the new one (kode config.rs MOVED). */
const MOVED_API: Record<string, string> = { "https://dev.kloudlite.io": "https://dev.kodespace.io" };
const FILES_PUT_MAX = 64 * 1024 * 1024; // one PUT body at most; a larger file goes up in chunks
const FILES_CHUNK = 16 * 1024 * 1024;

export interface KloudliteOptions {
  /** The API origin. Absent: `KODE_URL`, else `api` in the `kode` login's config.json. */
  baseUrl?: string;
  /** A CLI token. Absent: `KODE_TOKEN`, else `token` in config.json. */
  token?: string;
  /** Per-request timeout in milliseconds. Default 30 000. */
  timeoutMs?: number;
}

/** The codes a tool box (design §8.5) or a browser sandbox answers in `{code, message, hint?}`. */
export type ErrorCode =
  | "STOPPED" | "RUNNING_LIMIT" | "NO_CAPACITY" | "QUEUE_FULL" | "HUMAN_IN_CONTROL" | "NOT_CONTROLLER" | "VIEW_ONLY"
  | "BAD_INPUT" | "NO_SUCH_ACTION" | "ACTION_TIMEOUT" | "ENGINE_RESTARTED" | "TOO_LARGE" | "BAD_PATH" | "ENGINE_ERROR"
  | "JOURNAL_FULL" | "ENGINE_MISMATCH" | "KIND_MISMATCH" | "AMBIGUOUS" | "DIALOG_OPEN" | "HUMAN_NEEDED";

/** What to do about each code, when the server sends no `hint` of its own. */
export const ERROR_HINTS: Record<ErrorCode, string> = {
  STOPPED: "start the box, then repeat the action; nothing starts one implicitly",
  RUNNING_LIMIT: "stop another running box first, or create this one with running: false",
  NO_CAPACITY: "no capacity right now; retry in a little while",
  QUEUE_FULL: "the box has 16 actions waiting; wait for some to finish, then retry",
  HUMAN_IN_CONTROL: "a person holds control; wait until they hand back, then retry (read-only actions still run)",
  NOT_CONTROLLER: "another agent controls this box; ask its owner to hand it off (handoff), or open a view door",
  VIEW_ONLY: "a view door cannot write; open a control door",
  BAD_INPUT: "check the input against the action's schema (describe, or kinds)",
  NO_SUCH_ACTION: "list the kind's actions with describe or kinds",
  ACTION_TIMEOUT: "the action ran past its timeout; split the work into smaller actions",
  ENGINE_RESTARTED: "the engine died and was restarted with the scene replayed; retry the action",
  TOO_LARGE: "ask for less: read with offset and length, or write a smaller file",
  BAD_PATH: "use a relative path under files/ with one of the kind's extensions, no .. and no symlink out",
  ENGINE_ERROR: "the engine refused the input; fix it from the message (nothing was journaled)",
  JOURNAL_FULL: "the engine journal is full: tx reset, then rebuild the scene from a script in files/",
  ENGINE_MISMATCH: "the box's engine would not start or lacks a tool; upgrade the box",
  KIND_MISMATCH: "the box's disk was made for another kind version; upgrade the box",
  AMBIGUOUS: "add nth (0-based) or exact: true, or use a ref from a snapshot",
  DIALOG_OPEN: "answer it with dialog (accept true or false, promptText for a prompt), then retry",
  HUMAN_NEEDED: "call askHuman with a reason and wait until the person hands back; never try to solve or get around it",
};

/**
 * A non-2xx answer. `status` is the HTTP code, `message` the server's text; `code` and `hint` are set when the server
 * answered `{code, message, hint?}` (the hint falls back to {@link ERROR_HINTS}).
 */
export class ApiError extends Error {
  constructor(
    public readonly status: number,
    message: string,
    public readonly code?: ErrorCode | string,
    public readonly hint?: string,
  ) {
    super(`${status}: ${message}${code ? ` [${code}]` : ""}`);
    this.name = "ApiError";
  }
}

type Query = Record<string, string | number | boolean | undefined>;

/** Module-private: a request that also answers the response headers, or the body as text. Not exported, so not API. */
const RAW = Symbol("raw");

interface Raw {
  text?: boolean;
  /** Milliseconds; `null` for none. Default the client's. */
  timeoutMs?: number | null;
}

type Mod = Record<string, (...a: unknown[]) => unknown>;

/** `config.json` of the `kode` login; `{}` when it is absent, unreadable or not an object; an expired login throws. */
function login(env: Record<string, string | undefined>): { api?: string; token?: string } {
  let doc: { api?: string; token?: string; expires_at?: string };
  try {
    const proc = (globalThis as { process?: { getBuiltinModule?: (n: string) => Mod } }).process;
    const fs = proc?.getBuiltinModule?.("node:fs");
    const os = proc?.getBuiltinModule?.("node:os");
    const path = proc?.getBuiltinModule?.("node:path");
    if (!fs || !os || !path) return {};
    const join = path.join as (...p: string[]) => string;
    // The CLI's rule (bins/kode/src/config.rs): KODE_CONFIG_DIR, else $XDG_CONFIG_HOME/kode, else ~/.config/kode.
    const dir = env.KODE_CONFIG_DIR || env.KLOUDLITE_CONFIG_DIR || (env.XDG_CONFIG_HOME ? join(env.XDG_CONFIG_HOME, "kode") : join((os.homedir as () => string)(), ".config", "kode"));
    doc = JSON.parse((fs.readFileSync as (p: string, e: string) => string)(join(dir, "config.json"), "utf8"));
  } catch {
    return {};
  }
  if (!doc || typeof doc !== "object" || Array.isArray(doc)) return {};
  if (doc.token && typeof doc.expires_at === "string" && Date.parse(doc.expires_at) <= Date.now()) throw new Error(EXPIRED);
  if (typeof doc.api === "string") doc.api = MOVED_API[doc.api.replace(/\/+$/, "")] ?? doc.api;
  return doc;
}

export class Kloudlite {
  readonly workspaces: Workspaces;
  readonly environments: Environments;
  readonly netgroups: Netgroups;
  readonly volumes: Volumes;
  readonly secrets: Secrets;
  readonly connectors: Connectors;
  readonly capsules: Capsules;
  readonly pipelines: Pipelines;
  readonly boxes: Boxes;
  readonly mcpServers: McpServers;
  readonly browserSandboxes: BrowserSandboxes;
  readonly toolBoxes: ToolBoxes;
  private readonly baseUrl: string;
  private readonly token: string;
  private readonly timeoutMs: number;

  constructor(opts: KloudliteOptions = {}) {
    const env = (globalThis as { process?: { env?: Record<string, string | undefined> } }).process?.env ?? {};
    let base = opts.baseUrl || env.KODE_URL || env.KLOUDLITE_URL;
    let token = opts.token || env.KODE_TOKEN || env.KLOUDLITE_TOKEN;
    if (!base || !token) {
      const cfg = login(env);
      base = base || (typeof cfg.api === "string" ? cfg.api : undefined);
      token = token || (typeof cfg.token === "string" ? cfg.token : undefined);
    }
    if (!token) throw new Error(NO_LOGIN);
    if (!base) throw new Error("no Kode API URL: pass baseUrl, set KODE_URL, or run kode login");
    base = base.replace(/\/+$/, "");
    this.baseUrl = base.endsWith("/v1") ? base.slice(0, -3) : base; // paths carry /v1
    this.token = token;
    this.timeoutMs = opts.timeoutMs ?? 30_000;
    this.workspaces = new Workspaces(this);
    this.environments = new Environments(this);
    this.netgroups = new Netgroups(this);
    this.volumes = new Volumes(this);
    this.secrets = new Secrets(this);
    this.connectors = new Connectors(this);
    this.capsules = new Capsules(this);
    this.pipelines = new Pipelines(this);
    this.boxes = new Boxes(this);
    this.mcpServers = new McpServers(this);
    this.browserSandboxes = new BrowserSandboxes(this);
    this.toolBoxes = new ToolBoxes(this);
  }

  /** The ceiling and what is against it; `owner` defaults to the caller's own. */
  quota({ owner }: { owner?: string } = {}) {
    return this.request("GET", "/v1/quota", undefined, { owner });
  }

  /**
   * One HTTP round trip. Resolves to parsed JSON (or `null` on an empty body);
   * rejects with {@link ApiError} on any non-2xx status.
   */
  request<T = unknown>(method: string, path: string, body?: unknown, query?: Query): Promise<T> {
    return this[RAW](method, path, body, query).then((r) => r.body as T);
  }

  /** @internal Body (JSON, or text with `text`) plus the response headers. */
  async [RAW](method: string, path: string, body?: unknown, query?: Query, o: Raw = {}): Promise<{ body: unknown; headers: Headers }> {
    const ms = o.timeoutMs === undefined ? this.timeoutMs : o.timeoutMs;
    const resp = await fetch(url(this.baseUrl, path, query), {
      method,
      headers: this.headers(o.text ? "text/plain" : "application/json", body !== undefined),
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: ms === null ? undefined : AbortSignal.timeout(ms),
    });
    const raw = await resp.text();
    if (!resp.ok) throw apiError(resp.status, raw);
    return { body: o.text ? raw : raw ? JSON.parse(raw) : null, headers: resp.headers };
  }

  private headers(accept: string, json: boolean): Record<string, string> {
    const headers: Record<string, string> = { "User-Agent": USER_AGENT, Accept: accept };
    headers.Authorization = `Bearer ${this.token}`;
    if (json) headers["Content-Type"] = "application/json";
    return headers;
  }
}

function url(base: string, path: string, query?: Query): string {
  let out = base + path;
  if (query) {
    const q = new URLSearchParams();
    for (const [k, v] of Object.entries(query)) {
      if (v !== undefined) q.set(k, String(v));
    }
    const qs = q.toString();
    if (qs) out += `?${qs}`;
  }
  return out;
}

const seg = encodeURIComponent;

/** A workspace: `"name"` (the caller's own), `"team/name"` (theirs in a team), or its id. */
export interface WorkspaceRef {
  workspace: string;
}

export interface CreateWorkspace extends WorkspaceRef {
  quotaGb: number;
  image?: string;
  /** nixpkgs attributes, optionally pinned (`attr@version`). */
  packages?: string[];
  /** Seconds unused (600..=2592000) before the workspace is deleted; absent, never. */
  ttlSecs?: number;
  /** Variable name to a literal value or a `"${{ secrets.NAME }}"` reference to the owner's secrets. */
  env?: Record<string, string>;
}

/** What a push of a workspace or an environment takes; a push is a storage commit of the volume. */
export interface TakeSnapshot {
  message?: string;
  volume?: string;
  /** What the volume holds and is for (at most 500 characters); replaces the stored one. */
  description?: string;
  /** Up to 8 words on the volume, for finding it; replaces the stored set. */
  labels?: string[];
  /**
   * Put this tag on the new snapshot, moving it from wherever it was. Absent, the snapshot is
   * untagged (a volume's first is tagged `base`); the answer carries `tag`.
   */
  tag?: string;
  ttlSecs?: number;
  never?: boolean;
}

function snapshotBody({ message, volume, description, labels, tag, ttlSecs, never }: TakeSnapshot) {
  return { message, volume, description, labels, tag, ttl_secs: ttlSecs, never };
}

export interface CloneWorkspace extends WorkspaceRef {
  /** The new workspace's name. */
  to: string;
  task?: string;
}

export interface RestoreWorkspace {
  /**
   * The PUSHED snapshot to graft onto: a volume name (its snapshot tagged `base`, else its
   * newest), `name@N`, `name@<tag>` or a snapshot id.
   */
  snapshot: string;
  /** The new workspace's name; `"team/name"` also names the team. */
  to: string;
  /** Required for a team's volume (or write `to` as `"team/name"`). */
  team?: string;
  image?: string;
  packages?: string[];
  quotaGb?: number;
}

/**
 * Btrfs-backed dev workspaces, over `/v1/workspaces`. A workspace is named by ONE string —
 * `"name"` for the caller's own, `"team/name"` for theirs in a team — or by its id; pushes cut
 * snapshots, kept on the workspace's VOLUME — see {@link Volumes} for history, restore targets
 * and deletion.
 */
export class Workspaces {
  constructor(private readonly c: Kloudlite) {}

  /**
   * `workspace` is split into the body's `name` and `team` (no team for a personal one);
   * `packages` are nixpkgs attributes, optionally pinned (`attr@version`). 202.
   */
  create({ workspace, quotaGb, image, packages, ttlSecs, env }: CreateWorkspace) {
    const [team, name] = owned(workspace);
    return this.c.request("POST", "/v1/workspaces", {
      name, quota_gb: quotaGb, team, image, packages, ttl_secs: ttlSecs, env,
    });
  }

  /** Seconds unused before the workspace is deleted (600..=2592000); `null` clears it. Not for a capsule or a bench. */
  setTtl({ workspace, ttlSecs }: WorkspaceRef & { ttlSecs: number | null }) {
    return this.at("PUT", workspace, "/ttl", { ttl_secs: ttlSecs });
  }

  /**
   * Replace the whole env (literals or `"${{ secrets.NAME }}"`); takes effect on the next start. A
   * running workspace is only marked `restart_required` unless `restartOnEnvChange` is true.
   */
  setEnv({ workspace, env, restartOnEnvChange }: WorkspaceRef & { env: Record<string, string>; restartOnEnvChange?: boolean }) {
    return this.at("PUT", workspace, "/env", { env, restartOnEnvChange });
  }

  /** The caller's workspaces; `team` scopes to their workspaces in that team. */
  list({ team }: { team?: string } = {}) {
    return this.c.request<unknown[]>("GET", "/v1/workspaces", undefined, { team });
  }

  get({ workspace }: WorkspaceRef) {
    return this.at("GET", workspace);
  }

  /** Runs the worktree finalizer: the volume survives while a pushed snapshot references it. */
  delete({ workspace }: WorkspaceRef) {
    return this.at("DELETE", workspace);
  }

  start({ workspace }: WorkspaceRef) {
    return this.at("POST", workspace, "/start");
  }

  /** A stop cuts a sync point and tears the workspace down — seconds, never waiting on a replica. */
  stop({ workspace }: WorkspaceRef) {
    return this.at("POST", workspace, "/stop");
  }

  /** Restart a running workspace so it gets the current env (202); 409 when not running. */
  restart({ workspace }: WorkspaceRef) {
    return this.at("POST", workspace, "/restart");
  }

  /**
   * Push a SNAPSHOT of the working copy — the one durable, restorable state (202). `volume` names
   * the volume and is required on its first push; `ttlSecs` (3600..=31536000) or `never: true`
   * set its expiry; `description`, `labels` and `tag` as in {@link TakeSnapshot}.
   */
  takeSnapshot({ workspace, ...o }: TakeSnapshot & WorkspaceRef) {
    return this.at("POST", workspace, "/snapshots", snapshotBody(o));
  }

  /** The old name of {@link takeSnapshot}. */
  push(o: TakeSnapshot & WorkspaceRef) {
    return this.takeSnapshot(o);
  }

  /**
   * A new workspace `to` from this one's state, cut at the moment of the request; the answer's
   * `based_on` names exactly what it grafted onto.
   */
  clone({ workspace, to, task }: CloneWorkspace) {
    return this.at("POST", workspace, "/clone", { name: to, task });
  }

  /**
   * A new workspace `to` grafted onto a PUSHED `snapshot` — also one whose workspace is long
   * gone. Absent overrides mean "whatever the snapshot froze".
   */
  restore({ snapshot, to, team, image, packages, quotaGb }: RestoreWorkspace) {
    const [owner, name] = owned(to);
    return this.c.request("POST", "/v1/workspaces/restore", {
      name, snapshot_id: snapshot, team: team || owner, image, packages, quota_gb: quotaGb,
    });
  }

  /** Replace the package list; pinned entries are locked before anything is written. */
  setPackages({ workspace, packages }: WorkspaceRef & { packages: string[] }) {
    return this.at("PATCH", workspace, "", { packages });
  }

  /** Re-resolve every pinned package — the only call that moves existing locks. */
  updatePackages({ workspace }: WorkspaceRef) {
    return this.at("POST", workspace, "/packages/update");
  }

  /** The workspace's tool-server address and token — answered to the owner alone. */
  tools({ workspace }: WorkspaceRef) {
    return this.at<{ address: string; token?: string }>("GET", workspace, "/tools");
  }

  /**
   * An {@link Ide} bound to this workspace's tool server. The address is a private IP: reachable
   * from inside Kloudlite (a bench); from a laptop, tunnel with `kl-connect ws ide` and use
   * `new Ide({ url: "http://127.0.0.1:7788", token })` instead.
   */
  async ide({ workspace }: WorkspaceRef): Promise<Ide> {
    const doc = await this.tools({ workspace });
    return new Ide({ url: `http://${doc.address}`, token: doc.token });
  }

  /** `"team/name"` travels as segment `name` plus `?owner=team`, which the server folds back. */
  private at<T = unknown>(method: string, workspace: string, tail = "", body?: unknown) {
    const [owner, name] = owned(workspace);
    return this.c.request<T>(method, `/v1/workspaces/${seg(name)}${tail}`, body, { owner });
  }
}

type ToolArgs = Record<string, unknown>;

export interface IdeOptions {
  /** The tool server's base URL, e.g. `http://127.0.0.1:7788` through a tunnel. */
  url: string;
  token?: string;
  /** Per-call timeout in milliseconds. Default 630 000 — above the longest tool timeout. */
  timeoutMs?: number;
}

export interface Grep {
  pattern: string;
  cwd?: string;
  glob?: string;
  mode?: "content" | "files" | "count";
  context?: number;
  ignoreCase?: boolean;
  max?: number;
}

export interface Exec {
  cmd: string | string[];
  cwd?: string;
  env?: Record<string, string>;
  timeoutMs?: number;
  head?: number;
  tail?: number;
  quiet?: boolean;
  /** Answer `{id}` at once — the `process` the process_* calls take. */
  background?: boolean;
  /** @deprecated use `background`; sent as it. */
  detach?: boolean;
}

export interface ContainerBuild {
  tags: string[];
  context?: string;
  file?: string;
  buildArgs?: string[];
  platform?: string;
  noCache?: boolean;
  timeoutMs?: number;
  head?: number;
  tail?: number;
}

/**
 * A workspace's tool server (`kl ide serve`): the full tool set over plain HTTP — `GET /tools`
 * lists every tool with its schema, `POST /tools/{name}` runs one. The typed methods cover them
 * all; {@link call} takes anything the listing names. `undefined` options are dropped, so every
 * optional means "the tool's own default".
 */
export class Ide {
  private readonly url: string;
  private readonly token?: string;
  private readonly timeoutMs: number;

  constructor({ url, token, timeoutMs = 630_000 }: IdeOptions) {
    this.url = url.replace(/\/+$/, "");
    this.token = token;
    this.timeoutMs = timeoutMs;
  }

  /** Every tool, with its JSON schema — the authority on arguments. */
  list() {
    return this.http("GET", "/tools");
  }

  /** Any tool by name; `args` are its own arguments, spelled exactly as its schema spells them. */
  call<T = unknown>({ tool, args = {} }: { tool: string; args?: ToolArgs }): Promise<T> {
    return this.http<T>("POST", `/tools/${seg(tool)}`, args);
  }

  private run(tool: string, args: ToolArgs = {}) {
    return this.call({ tool, args });
  }

  // files
  read({ path, paths, offset, limit }: { path?: string; paths?: unknown[]; offset?: number; limit?: number } = {}) {
    return this.run("read", { path, paths, offset, limit });
  }
  write({ path, content }: { path: string; content: string }) {
    return this.run("write", { path, content });
  }
  /**
   * One file as `{path, edits}`, several as `{files: [{path, edits}]}`; each edit is
   * `{old, new, replace_all?}` and the whole call is atomic.
   */
  edit({ path, edits, files }: { path?: string; edits?: unknown[]; files?: unknown[] }) {
    return this.run("edit", { path, edits, files });
  }
  patch({ diff, cwd }: { diff: string; cwd?: string }) {
    return this.run("patch", { diff, cwd });
  }
  glob({ pattern, cwd }: { pattern: string; cwd?: string }) {
    return this.run("glob", { pattern, cwd });
  }
  grep({ pattern, cwd, glob, mode, context, ignoreCase, max }: Grep) {
    return this.run("grep", { pattern, cwd, glob, mode, context, ignore_case: ignoreCase, max });
  }

  // commands and processes — `background: true` (formerly `detach`) answers `{id}`, the `process` of the process_* calls
  exec({ cmd, cwd, env, timeoutMs, head, tail, quiet, background, detach }: Exec) {
    return this.run("exec", { cmd, cwd, env, timeout_ms: timeoutMs, head, tail, quiet, background: background ?? detach });
  }
  processList() {
    return this.run("process_list");
  }
  processOutput({ process, since, sinceErr }: { process: string; since?: number; sinceErr?: number }) {
    return this.run("process_output", { id: process, since, since_err: sinceErr });
  }
  processWrite({ process, data }: { process: string; data: string }) {
    return this.run("process_write", { id: process, data });
  }
  processKill({ process, signal }: { process: string; signal?: "TERM" | "KILL" }) {
    return this.run("process_kill", { id: process, signal });
  }

  // watches — `watch` answers `{id}`, the `watch` of watchPoll/watchStop
  watch({ paths, cmd, pattern, once }: { paths?: string[]; cmd?: string | string[]; pattern?: string; once?: boolean } = {}) {
    return this.run("watch", { paths, cmd, pattern, once });
  }
  watchPoll({ watch, since }: { watch: string; since?: number }) {
    return this.run("watch_poll", { id: watch, since });
  }
  watchStop({ watch }: { watch: string }) {
    return this.run("watch_stop", { id: watch });
  }

  // containers (the hidden per-owner builder)
  containerBuild({ tags, context, file, buildArgs, platform, noCache, timeoutMs, head, tail }: ContainerBuild) {
    return this.run("container_build", {
      tags, context, file, build_args: buildArgs, platform, no_cache: noCache, timeout_ms: timeoutMs, head, tail,
    });
  }
  containerPush({ src, dst }: { src: string; dst: string[] }) {
    return this.run("container_push", { src, dst });
  }

  /** @internal Also the box door's `POST /cells`. */
  async http<T = unknown>(method: string, path: string, body?: ToolArgs): Promise<T> {
    const headers: Record<string, string> = { "User-Agent": USER_AGENT, Accept: "application/json" };
    if (this.token) headers.Authorization = `Bearer ${this.token}`;
    if (body !== undefined) headers["Content-Type"] = "application/json";
    const resp = await fetch(this.url + path, {
      method,
      headers,
      // JSON.stringify drops undefined values, which is the "tool's own default" rule above.
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(this.timeoutMs),
    });
    const raw = await resp.text();
    if (!resp.ok) throw apiError(resp.status, raw);
    return (raw ? JSON.parse(raw) : null) as T;
  }
}

/**
 * A service of an environment: `name` and `image`, plus optional `ports`, `env`, `command` and
 * `mounts` (a folder of the environment's disk, mounted at `path`).
 */
export interface Service {
  name: string;
  image: string;
  ports?: number[];
  env?: Record<string, string>;
  command?: string[];
  mounts?: { folder: string; path: string }[];
}

/** An environment: `"name"` (the caller's own), `"team/name"` (a team's), or its id (`env-…`). */
export interface EnvironmentRef {
  environment: string;
}

export interface CreateEnvironment extends EnvironmentRef {
  services?: Service[];
  quotaGb?: number;
  /** A pushed snapshot to grow it from. */
  snapshot?: string;
  /** Seconds unused (600..=2592000) before the environment is deleted; absent, never. */
  ttlSecs?: number;
}

export interface CloneEnvironment extends EnvironmentRef {
  /** The new environment: `"name"`; `"team/name"` only with `snapshot`. */
  to: string;
  snapshot?: string;
  /** Applies only with `snapshot`. */
  services?: Service[];
  /** Applies only with `snapshot`. */
  quotaGb?: number;
  /** Seconds unused (600..=2592000) before the clone is deleted; absent, never. */
  ttlSecs?: number;
}

export interface RestoreEnvironment extends EnvironmentRef {
  snapshot: string;
  /** Persistent services whose data the caller accepts losing. */
  discard?: string[];
}

/**
 * Multi-service environments, over `/v1/environments`: a set of containers sharing one disk. An
 * environment is named by ONE string — `"name"` for the caller's own, `"team/name"` for a
 * team's — or by its id (`env-…`).
 */
export class Environments {
  constructor(private readonly c: Kloudlite) {}

  /**
   * `snapshot` grows it from a pushed snapshot — also one of a deleted environment — and then
   * `services` default to the ones that snapshot froze.
   */
  create({ environment, services: list, quotaGb, snapshot, ttlSecs }: CreateEnvironment) {
    const [owner, name] = owned(environment);
    return this.c.request("POST", "/v1/environments", {
      name, owner, services: list?.length ? services(list) : undefined,
      quota_gb: quotaGb, snapshot_id: snapshot, ttl_secs: ttlSecs,
    });
  }

  /** The caller's environments and their teams'; `owner` narrows to one handle or team. */
  list({ owner }: { owner?: string } = {}) {
    return this.c.request<unknown[]>("GET", "/v1/environments", undefined, { owner });
  }

  get({ environment }: EnvironmentRef) {
    return this.at("GET", environment);
  }

  /**
   * Replace the WHOLE service list. A removed service keeps its folders, so re-adding finds its
   * data. A changed `env` only marks a running service `restartRequired` unless
   * `restartOnEnvChange` is true.
   */
  setServices({ environment, services: list, restartOnEnvChange }: EnvironmentRef & { services: Service[]; restartOnEnvChange?: boolean }) {
    return this.at("PATCH", environment, "", { services: services(list), restartOnEnvChange });
  }

  start({ environment }: EnvironmentRef) {
    return this.at("POST", environment, "/start");
  }

  stop({ environment }: EnvironmentRef) {
    return this.at("POST", environment, "/stop");
  }

  /** Restart one service so it gets the current env (202); 409 when the environment is not running. */
  restart({ environment, service }: EnvironmentRef & { service: string }) {
    return this.at("POST", environment, `/services/${seg(service)}/restart`);
  }

  /** Seconds the environment may sit unused (600..=2592000) before it is deleted; null clears. */
  setTtl({ environment, ttlSecs }: EnvironmentRef & { ttlSecs: number | null }) {
    return this.at("PUT", environment, "/ttl", { ttl_secs: ttlSecs });
  }

  /** The volume survives while a pushed snapshot references it. */
  delete({ environment }: EnvironmentRef) {
    return this.at("DELETE", environment);
  }

  /**
   * Push a SNAPSHOT of every service's data and the service list (202). `volume` names the
   * volume and is required on its first push; `description`, `labels` and `tag` as in
   * {@link TakeSnapshot}.
   */
  takeSnapshot({ environment, ...o }: TakeSnapshot & EnvironmentRef) {
    return this.at("POST", environment, "/snapshots", snapshotBody(o));
  }

  /** The old name of {@link takeSnapshot}. */
  push(o: TakeSnapshot & EnvironmentRef) {
    return this.takeSnapshot(o);
  }

  /** A new environment `to`: a copy of the live disk, or with `snapshot` of one of this one's snapshots. */
  clone({ environment, to, snapshot, services: list, quotaGb, ttlSecs }: CloneEnvironment) {
    const [owner, name] = owned(to);
    return this.at("POST", environment, "/clone", {
      name, owner, snapshot_id: snapshot, services: list?.length ? services(list) : undefined,
      quota_gb: quotaGb, ttl_secs: ttlSecs,
    });
  }

  /**
   * Put THIS environment back to one of its own snapshots, services and data (202). A persistent
   * service the snapshot lacks is a 409 naming it; list it in `discard` to accept losing its data.
   */
  restore({ environment, snapshot, discard }: RestoreEnvironment) {
    return this.at("POST", environment, "/restore", { snapshot_id: snapshot, discard });
  }

  private at(method: string, environment: string, tail = "", body?: unknown) {
    const [owner, name] = owned(environment);
    return this.c.request(method, `/v1/environments/${seg(name)}${tail}`, body, { owner });
  }
}

/** `"name"` → [undefined, name]; `"team/name"` → [team, name]. */
function owned(s: string): [string | undefined, string] {
  const i = s.lastIndexOf("/");
  if (i < 0) return [undefined, s];
  const owner = s.slice(0, i);
  const name = s.slice(i + 1);
  if (!owner || !name || owner.includes("/")) throw new Error(`expected name or team/name, got ${JSON.stringify(s)}`);
  return [owner, name];
}

/** The server requires every field; fill the ones a caller leaves out. */
function services(list: Service[] = []) {
  return list.map((sv) => ({ command: [], env: {}, mounts: [], ports: [], ...sv }));
}

/** A netgroup: `"name"` (personal), `"team/name"`, or its id. */
export interface NetgroupRef {
  netgroup: string;
}

export interface Intercept extends NetgroupRef {
  service: string;
  /** A member workspace: its id, name or `"team/name"`, sent verbatim. */
  workspace: string;
  /** Each service port → the workspace port that answers it (`{ 8080: 3000 }`). */
  ports?: Record<number, number>;
}

/** What `Netgroups.createWorkspace` takes: a bare name, and the size for the job. */
export interface CreateMember {
  workspace: string;
  image?: string;
  /** nixpkgs attributes, optionally pinned (`attr@version`). */
  packages?: string[];
  /** Seconds unused (600..=2592000) before the workspace is deleted; absent, never. */
  ttlSecs?: number;
  /** Variable name to a literal value or a `"${{ secrets.NAME }}"` reference to the owner's secrets. */
  env?: Record<string, string>;
  /** Cores, 1..=8. */
  cpu?: number;
  /** GB of memory, 1..=32. */
  memoryGb?: number;
}

/**
 * Netgroups, over `/v1/netgroups`: some of YOUR workspaces in one team, joined to one environment,
 * with one idle clock. Many people's netgroups connect to the same environment and collaborate
 * through it; an intercept a netgroup takes is environment-wide, and the netgroup owns it — only it
 * can release it, and a member leaving or the netgroup ending releases it.
 *
 * A netgroup is named like an environment — `"name"` (personal) or `"team/name"` — or by its id; a
 * workspace by its id, name or `"team/name"`, sent verbatim.
 */
export class Netgroups {
  constructor(private c: Kloudlite) {}

  /** `environment`, when given, must be the netgroup's team's: an id, a name or `"team/name"`;
   * without one it connects to nothing until `connect`. `ttlSecs` (600..=2592000) deletes it
   * after that long unused; `idleSecs` (60..=1800) idle-stops its members after that long unused,
   * in place of the region's window. */
  create({ netgroup, environment, ttlSecs, idleSecs }: NetgroupRef & { environment?: string; ttlSecs?: number; idleSecs?: number }) {
    const [team, name] = owned(netgroup);
    return this.c.request("POST", "/v1/netgroups", { name, team, environment, ttl_secs: ttlSecs, idle_secs: idleSecs });
  }

  /** Seconds unused before its members idle-stop (60..=1800); `null` follows the region's window again. */
  setIdle({ netgroup, secs }: NetgroupRef & { secs: number | null }) {
    return this.at("PUT", netgroup, "/idle", { idle_secs: secs });
  }

  /** Seconds unused before the netgroup is deleted (600..=2592000); `null` clears it. */
  setTtl({ netgroup, ttlSecs }: NetgroupRef & { ttlSecs: number | null }) {
    return this.at("PUT", netgroup, "/ttl", { ttl_secs: ttlSecs });
  }

  list({ team }: { team?: string } = {}) {
    return this.c.request<unknown[]>("GET", "/v1/netgroups", undefined, { team });
  }

  /** The netgroup with its `workspaces` and the `intercepts` it holds. */
  get({ netgroup }: NetgroupRef) {
    return this.at("GET", netgroup);
  }

  /** Releases its intercepts, deletes the workspaces made in it and lets the joined ones go. */
  delete({ netgroup }: NetgroupRef) {
    return this.at("DELETE", netgroup);
  }

  /** Sets, switches or (`null`) clears the netgroup's environment. Its intercepts in the old
   * environment are released first. */
  connect({ netgroup, environment }: NetgroupRef & { environment: string | null }) {
    return this.at("PUT", netgroup, "/environment", { environment });
  }

  /** Stop every workspace in the netgroup (202, `{stopped: [ids]}`). */
  stop({ netgroup }: NetgroupRef) {
    return this.at("POST", netgroup, "/stop");
  }

  /** Start the netgroup's environment and every workspace in it. */
  start({ netgroup }: NetgroupRef) {
    return this.at("POST", netgroup, "/start");
  }

  /** Create a workspace `workspace` (a bare name) in the netgroup, in its team (201); it is deleted with the netgroup. */
  createWorkspace({ netgroup, workspace, image, packages, ttlSecs, env, cpu, memoryGb }: NetgroupRef & CreateMember) {
    return this.at("POST", netgroup, "/workspaces", {
      name: workspace, image, packages, ttl_secs: ttlSecs, env, cpu, memory_gb: memoryGb,
    });
  }

  /** A standalone workspace of yours (a device one too) joins: it follows the netgroup's idle clock and reaches its environment. */
  join({ netgroup, workspace }: NetgroupRef & { workspace: string }) {
    return this.at("POST", netgroup, "/workspaces", { workspace });
  }

  /** The workspace leaves and is standalone again, its intercepts released; `delete` deletes it
   * instead (a capsule, or a workspace made in the netgroup). */
  leave({ netgroup, workspace, delete: del }: NetgroupRef & { workspace: string; delete?: boolean }) {
    const [owner, name] = owned(netgroup);
    return this.c.request("DELETE", `/v1/netgroups/${seg(name)}/workspaces/${seg(workspace)}`, undefined, {
      owner,
      delete: del ? "true" : undefined,
    });
  }

  /**
   * Create a capsule in the netgroup (202), in its team and reaching its environment.
   * Same inputs as {@link Capsules.create} (`team` must be the netgroup's).
   */
  async createCapsule({ netgroup, ...opts }: NetgroupRef & CreateCapsule): Promise<Capsule> {
    const doc = await this.at<CapsuleDoc>("POST", netgroup, "/capsules", capsuleBody(opts));
    return new Capsule(this.c, doc);
  }

  /**
   * Send everything that calls `service` in the environment to `workspace` (a member), `ports`
   * mapping each service port to the workspace port that answers it (`{ 8080: 3000 }`).
   */
  intercept({ netgroup, service, workspace, ports = {} }: Intercept) {
    return this.at("POST", netgroup, "/intercepts", {
      service,
      workspace,
      ports: Object.entries(ports ?? {}).map(([s, w]) => ({ service: Number(s), workspace: Number(w) })),
    });
  }

  release({ netgroup, service }: NetgroupRef & { service: string }) {
    return this.at("DELETE", netgroup, `/intercepts/${seg(service)}`);
  }

  private at<T = unknown>(method: string, netgroup: string, tail = "", body?: unknown) {
    const [owner, name] = owned(netgroup);
    return this.c.request<T>(method, `/v1/netgroups/${seg(name)}${tail}`, body, { owner });
  }
}

/** A btrfs volume, by its name. */
export interface VolumeRef {
  volume: string;
}

/** `"mine"` (default) is your own secret in the team `owner`; `"team"` is the team's shared one and needs an admin. */
export type SecretScope = "mine" | "team";

/**
 * An owner's named secrets, over `/v1/secrets`. A value goes in and never comes back: `list`
 * returns names with who and when. Reference one from a workspace env as `"${{ secrets.NAME }}"`.
 * `scope` `"mine"` (default) is `PUT /v1/secrets/{owner}/mine/{name}`; `"team"` the team's shared
 * `PUT /v1/secrets/{owner}/{name}`.
 */
export class Secrets {
  constructor(private readonly c: Kloudlite) {}

  async set({ owner, name, value, scope }: { owner: string; name: string; value: string; scope?: SecretScope }): Promise<void> {
    await this.c.request("PUT", path(owner, scope, name), { value });
  }

  list({ owner, scope }: { owner: string; scope?: SecretScope }) {
    return this.c.request<{ name: string; updated_at: string; updated_by: string }[]>("GET", path(owner, scope));
  }

  /** 409 while a workspace or environment still references it; the body names them. */
  async delete({ owner, name, scope }: { owner: string; name: string; scope?: SecretScope }): Promise<void> {
    await this.c.request("DELETE", path(owner, scope, name));
  }
}

function path(owner: string, scope: SecretScope = "mine", name?: string): string {
  if (scope !== "mine" && scope !== "team") throw new Error(`scope is 'mine' or 'team', got ${JSON.stringify(scope)}`);
  return `/v1/secrets/${seg(owner)}${scope === "mine" ? "/mine" : ""}${name === undefined ? "" : `/${seg(name)}`}`;
}

/** The provider accounts linked to an owner, over `/v1/connectors`. */
export class Connectors {
  constructor(private readonly c: Kloudlite) {}

  /** Connectors by name; `owner` is a handle or team slug, default your own. */
  list({ owner }: { owner?: string } = {}) {
    return this.c.request<unknown[]>("GET", "/v1/connectors", undefined, { owner });
  }

  /** Remove a connector (204); a team's needs an admin. */
  async delete({ name }: { name: string }): Promise<void> {
    await this.c.request("DELETE", `/v1/connectors/${seg(name)}`);
  }
}

/**
 * The btrfs volumes behind workspaces and environments: their snapshots, restore targets, and
 * the two deletes — over `/v1/volumes`.
 */
export class Volumes {
  constructor(private readonly c: Kloudlite) {}

  /** `kind` is `workspace` or `environment`; `owner` a handle or team slug; `label` keeps the volumes carrying it. */
  list({ kind, owner, label }: { kind?: "workspace" | "environment"; owner?: string; label?: string } = {}) {
    return this.c.request<unknown[]>("GET", "/v1/volumes", undefined, { kind, owner, label });
  }

  /** A volume by its id, named or not: its disks and its snapshots, newest first. */
  getById({ volume }: VolumeRef) {
    return this.c.request("GET", `/v1/volumes/${seg(volume)}`);
  }

  /**
   * Refused (409) for a sync point or a running worktree's base; deleting a detached volume's
   * last snapshot deletes the volume.
   */
  deleteSnapshot({ volume, snapshot }: VolumeRef & { snapshot: string }) {
    return this.c.request("DELETE", `/v1/volumes/${seg(volume)}/snapshots/${seg(snapshot)}`);
  }

  /** Takes a DETACHED volume (by its id) with all its snapshots; refused while a working copy remains. */
  deleteById({ volume }: VolumeRef) {
    return this.c.request("DELETE", `/v1/volumes/${seg(volume)}`);
  }

  /**
   * One named volume; `owner` is your handle or a team slug. It carries `description`, `labels`
   * and `tags` (each tag with the number of the snapshot it is on).
   */
  get({ owner, name }: { owner: string; name: string }) {
    return this.c.request("GET", named(owner, name));
  }

  /**
   * Set or clear the description and the labels; an absent field is left as it is, `""` removes
   * the description and `[]` the labels. Answers the volume.
   */
  describe({ owner, name, description, labels }: { owner: string; name: string; description?: string; labels?: string[] }) {
    return this.c.request("PATCH", named(owner, name), { description, labels });
  }

  /**
   * Put `tag` on a snapshot, or move it there: give `version` (the snapshot number) or `snapshot`
   * (a snapshot id), not both. Answers the volume.
   */
  setTag({ owner, name, tag, version, snapshot }: { owner: string; name: string; tag: string; version?: number; snapshot?: string }) {
    return this.c.request("PUT", named(owner, name, `/tags/${seg(tag)}`), { version, snapshot });
  }

  /** Remove a tag (204); its snapshot stays. */
  deleteTag({ owner, name, tag }: { owner: string; name: string; tag: string }) {
    return this.c.request("DELETE", named(owner, name, `/tags/${seg(tag)}`));
  }

  /** The storage commits of a named volume, newest first; each row carries the `tags` on it. */
  versions({ owner, name }: { owner: string; name: string }) {
    return this.c.request("GET", named(owner, name, "/versions"));
  }

  /** Delete a named volume and every snapshot on it (204); the name is free again. */
  delete({ owner, name }: { owner: string; name: string }) {
    return this.c.request("DELETE", named(owner, name));
  }

  /** Delete storage commit `n` (204); deleting the last one deletes the volume. A tagged snapshot is a 409. */
  deleteVersion({ owner, name, n }: { owner: string; name: string; n: number }) {
    return this.c.request("DELETE", named(owner, name, `/versions/${Math.trunc(n)}`));
  }
}

function named(owner: string, name: string, tail = ""): string {
  return `/v1/volumes/${seg(owner)}/${seg(name)}${tail}`;
}

export type CapsulePhase = "pending" | "starting" | "running" | "terminated";

/** Why a capsule ended; set once its phase is `terminated`. */
export type CapsuleReason =
  | "Terminated" | "Timeout" | "Idle" | "Exited" | "Failed" | "Unplaceable" | "SourceGone" | "Lost"
  | "EnvironmentGone";

/** A capsule as `/v1/capsules` answers it — wire spelling, as every other doc here. */
export interface CapsuleDoc {
  id: string;
  owner: string;
  team: string | null;
  region: string;
  image: string;
  packages: string[];
  phase: CapsulePhase;
  reason: CapsuleReason | null;
  /** The command's exit code once it exited; `null` when it ended another way. */
  exit_code: number | null;
  message: string | null;
  created_at: string | null;
  started_at: string | null;
  finished_at: string | null;
  timeout_secs: number;
  network: "internet" | "none";
  cpu: number;
  memory_gb: number;
  disk_gb: number;
  from: { workspace: string } | { snapshot: string } | null;
  /** The netgroup it is a member of, or null. */
  netgroup: string | null;
}

/** `cmd` is required; every other field is optional and absent means the server's default. */
export interface CreateCapsule {
  /** The program and its arguments, a non-empty array of strings. */
  cmd: string[];
  image?: string;
  /** nixpkgs attributes, optionally pinned (`attr@version`). */
  packages?: string[];
  /** Start from a copy of one of YOUR workspaces: its id, `"name"` or `"team/name"`. */
  fromWorkspace?: string;
  /** Start from a volume name, `name@N` or snapshot id the caller may read (exclusive with `fromWorkspace`). */
  fromSnapshot?: string;
  team?: string;
  /** Run `cmd` on a pty. */
  tty?: boolean;
  /** Keep input open for `attach`. */
  stdin?: boolean;
  /** Lifetime in seconds from the moment it runs (server default 300, 10..=86 400). */
  timeoutS?: number;
  network?: "internet" | "none";
  env?: Record<string, string>;
  /** Cores (1..=8). */
  cpu?: number;
  memoryGb?: number;
  diskGb?: number;
}

/**
 * {@link Capsules.run}: every {@link CreateCapsule} field; `timeoutS` is how long to wait for the
 * command (absent: until it exits) and, when given, sizes the capsule's own lifetime to cover it
 * plus a minute.
 */
export type RunCapsule = CreateCapsule;

export interface RunResult {
  /** `null` when the capsule ended some other way than the command exiting. */
  exitCode: number | null;
  /** The capsule keeps one stream, so this holds the output and error output together. */
  stdout: string;
  /** Always `""`. */
  stderr: string;
  /** The capsule's id — already terminated. */
  capsule: string;
}

/** A box: `"name"` (your own), `"team/name"` (a team's), or its id. */
export interface BoxRef {
  box: string;
}

/** An MCP server attached to a box, under `as` (default the server's name). */
export interface McpAttachment {
  /** The server's id. */
  server: string;
  as?: string;
  vars?: Record<string, string>;
  tools?: string[];
}

/** The settings of a box's `code` capability (see `Boxes.enable`). */
export interface CodeSettings {
  limits?: { memoryMb?: number; cellTimeoutMs?: number };
  mcp?: McpAttachment[];
  attachKode?: boolean;
}

/** Boxes, over `/v1/boxes`: a folder of files on a volume of its own size cap, with no VM. With its `code` capability on it also runs JavaScript cells over the files, and the names a cell saves outlive it. */
export class Boxes {
  constructor(private readonly c: Kloudlite) {}

  /** 201 with the box. `capabilities` (`["code"]`) turns on what it does beyond holding files; `code` is the settings of `enable`. */
  create({ box, sizeGb, capabilities, code }: BoxRef & { sizeGb: number; capabilities?: string[]; code?: CodeSettings }) {
    const [team, name] = owned(box);
    return this.c.request("POST", "/v1/boxes", { name, team, size_gb: sizeGb, capabilities, code });
  }

  /** Your boxes (or `team`'s); `shared` adds those shared with you. */
  list({ team, shared }: { team?: string; shared?: boolean } = {}) {
    return this.c.request<unknown[]>("GET", "/v1/boxes", undefined, { team, shared: shared ? "1" : undefined });
  }

  get({ box }: BoxRef) {
    return this.at("GET", box);
  }

  /** 202; its files and saved state go with it. */
  delete({ box }: BoxRef) {
    return this.at("DELETE", box);
  }

  /** Grow while the quota has room; a shrink below the bytes it holds is a 409. */
  resize({ box, sizeGb }: BoxRef & { sizeGb: number }) {
    return this.at("PUT", box, "/size", { size_gb: sizeGb });
  }

  /** Share it with `team`, `mode` `"read"` (default) or `"write"`; again changes the mode. */
  share({ box, team, mode = "read" }: BoxRef & { team: string; mode?: "read" | "write" }) {
    return this.at("PUT", box, "/shares", { team, mode });
  }

  unshare({ box, team }: BoxRef & { team: string }) {
    return this.at("DELETE", box, "/shares", { team });
  }

  /** All fourteen capabilities as `{name, on, available, sensitive}`. */
  capabilities({ box }: BoxRef) {
    return this.at<{ name: string; on: boolean; available: boolean; sensitive: boolean }[]>("GET", box, "/capabilities");
  }

  /** Turn `capability` on; the settings given replace the kept ones. `settings` is the capability's own body (`mail`: `{name, allow}`, `publish`: `{path}`, `browser`: `{locale, viewport, ...}`); `code` also has the fields below, and `attachKode` (server default true) attaches Kode's own tools as `kode`. */
  enable({ box, capability = "code", memoryMb, cellTimeoutMs, mcp, attachKode, settings }: BoxRef & {
    capability?: string;
    memoryMb?: number;
    cellTimeoutMs?: number;
    mcp?: McpAttachment[];
    attachKode?: boolean;
    settings?: Record<string, unknown>;
  }) {
    const limits = memoryMb === undefined && cellTimeoutMs === undefined ? undefined : { memoryMb, cellTimeoutMs };
    const body = limits === undefined && mcp === undefined && attachKode === undefined && settings === undefined ? undefined : { limits, mcp, attachKode, ...settings };
    return this.at("PUT", box, `/capabilities/${seg(capability)}`, body);
  }

  /** Turn any `capability` off; its settings and files stay. */
  disable({ box, capability = "code" }: BoxRef & { capability?: string }) {
    return this.at("DELETE", box, `/capabilities/${seg(capability)}`);
  }

  /** Run one cell: a door from `POST /door`, then `POST {url}/cells`. A retry with the same `requestId` (a fresh one by default) answers the first run's answer. */
  async run<T = unknown>({ box, code, timeoutMs, requestId }: BoxRef & { code: string; timeoutMs?: number; requestId?: string }): Promise<T> {
    const door = await this.at<{ url: string; token: string }>("POST", box, "/door");
    return new Ide({ url: door.url, token: door.token }).http<T>("POST", "/cells", {
      code, timeoutMs, requestId: requestId ?? crypto.randomUUID(),
    });
  }

  /** Replace the box's MCP attachments. */
  setMcp({ box, attachments }: BoxRef & { attachments: McpAttachment[] }) {
    return this.at("PUT", box, "/mcp", attachments);
  }

  /** Change one attachment's var overrides or tools; each given replaces. */
  updateMcp({ box, alias, vars, tools }: BoxRef & { alias: string; vars?: Record<string, string>; tools?: string[] }) {
    return this.at("PATCH", box, `/mcp/${seg(alias)}`, { vars, tools });
  }

  detachMcp({ box, alias }: BoxRef & { alias: string }) {
    return this.at("DELETE", box, `/mcp/${seg(alias)}`);
  }

  /** Check one attachment with its effective vars. */
  checkMcp({ box, alias }: BoxRef & { alias: string }) {
    return this.at("POST", box, `/mcp/${seg(alias)}/check`);
  }

  /** The saved names with kind and size; with `name`, that one's value. */
  state({ box, name }: BoxRef & { name?: string }) {
    return this.at("GET", box, "/state", undefined, { name });
  }

  /** The ledger entries after cell `since` (default 0). */
  ledger({ box, since }: BoxRef & { since?: number }) {
    return this.at<unknown[]>("GET", box, "/ledger", undefined, { since });
  }

  checkpoint({ box }: BoxRef) {
    return this.at("POST", box, "/checkpoint");
  }

  // Capabilities, `<cap>_<verb>`: each posts a door (`POST /files`) for the mode its route needs (write when it changes the box) and calls it.

  /** `{matches: [{path, line, text}], truncated}`. */
  grep({ box, pattern, path, limit }: BoxRef & { pattern: string; path?: string; limit?: number }) {
    return this.work("read", box, "GET", "/grep", undefined, { pattern, path, limit }, "files");
  }

  diff({ box, path, to }: BoxRef & { path: string; to: string }) {
    return this.work("read", box, "GET", "/diff", undefined, { path, to }, "files");
  }

  /** Archive `path` into `to` (`.zip`, `.tar`, `.tar.gz`, `.tar.zst`). */
  pack({ box, path, to }: BoxRef & { path: string; to: string }) {
    return this.work("write", box, "POST", "/pack", { path, to }, {}, "files");
  }

  unpack({ box, path, to }: BoxRef & { path: string; to: string }) {
    return this.work("write", box, "POST", "/unpack", { path, to }, {}, "files");
  }

  // Files: the box's own folder, through the files door (`/list`, `/content`, ...).

  /** `{entries: [{name, type, size, ...}], next_cursor}`; every page is followed, so `next_cursor` is null. */
  async ls({ box, path = "/" }: BoxRef & { path?: string }) {
    const entries: unknown[] = [];
    let cursor: string | undefined;
    do {
      const r = await this.work<{ entries?: unknown[]; next_cursor?: string | null }>("read", box, "GET", "/list", undefined, { path, cursor }, "files");
      entries.push(...(r.entries ?? []));
      cursor = r.next_cursor || undefined;
    } while (cursor);
    return { entries, next_cursor: null };
  }

  stat({ box, path }: BoxRef & { path: string }) {
    return this.work("read", box, "GET", "/stat", undefined, { path }, "files");
  }

  /** A file's bytes. */
  async read({ box, path }: BoxRef & { path: string }): Promise<Uint8Array> {
    return new Uint8Array(await (await this.file("read", box, "GET", "/content", { path })).arrayBuffer());
  }

  async readText({ box, path }: BoxRef & { path: string }): Promise<string> {
    return new TextDecoder().decode(await this.read({ box, path }));
  }

  /** Create or replace a file from bytes or a string, up to 64 MiB (`upload` takes more): `{path, size, etag}`. */
  async write({ box, path, data, makeParents = false }: BoxRef & { path: string; data: string | Uint8Array; makeParents?: boolean }) {
    const body = typeof data === "string" ? new TextEncoder().encode(data) : data;
    if (body.length > FILES_PUT_MAX) throw new Error("write takes at most 64 MiB; use upload for a larger file");
    return (await this.file("write", box, "PUT", "/content", { path, mkdirs: makeParents || undefined }, body)).json();
  }

  mkdir({ box, path, parents = false }: BoxRef & { path: string; parents?: boolean }) {
    return this.work("write", box, "POST", "/mkdir", { path, parents }, {}, "files");
  }

  move({ box, src, dst, overwrite = false }: BoxRef & { src: string; dst: string; overwrite?: boolean }) {
    return this.work("write", box, "POST", "/move", { from: src, to: dst, overwrite }, {}, "files");
  }

  async rm({ box, path, recursive = false }: BoxRef & { path: string; recursive?: boolean }): Promise<void> {
    await this.file("write", box, "DELETE", "/content", { path, recursive: recursive || undefined });
  }

  /** Stream a file to `localPath` (Node 22.3+ or Bun); returns the byte count. */
  async download({ box, path, localPath }: BoxRef & { path: string; localPath: string }): Promise<number> {
    const resp = await this.file("read", box, "GET", "/content", { path }, undefined, false);
    const proc = (globalThis as { process?: { getBuiltinModule?: (n: string) => any } }).process; // eslint-disable-line @typescript-eslint/no-explicit-any
    const fs = proc?.getBuiltinModule?.("node:fs");
    const stream = proc?.getBuiltinModule?.("node:stream");
    const sp = proc?.getBuiltinModule?.("node:stream/promises");
    if (!fs || !stream || !sp) throw new Error("download needs Node 22.3 or later, or Bun");
    await sp.pipeline(stream.Readable.fromWeb(resp.body), fs.createWriteStream(localPath));
    return fs.statSync(localPath).size as number;
  }

  /** Stream `localPath` up (Node 22.3+ or Bun). Up to 64 MiB is one PUT; a larger file goes up in 16 MiB chunks
   * (`POST /uploads`, `PUT /uploads/{id}?offset=`, `POST /uploads/{id}/commit`). */
  async upload({ box, localPath, path, makeParents = true }: BoxRef & { localPath: string; path: string; makeParents?: boolean }) {
    const fs = (globalThis as { process?: { getBuiltinModule?: (n: string) => any } }).process?.getBuiltinModule?.("node:fs"); // eslint-disable-line @typescript-eslint/no-explicit-any
    if (!fs?.openAsBlob) throw new Error("upload needs Node 22.3 or later, or Bun");
    const blob: Blob = await fs.openAsBlob(localPath);
    if (blob.size <= FILES_PUT_MAX) {
      return (await this.file("write", box, "PUT", "/content", { path, mkdirs: makeParents || undefined }, blob, false)).json();
    }
    const { upload } = await this.work<{ upload: string }>("write", box, "POST", "/uploads", {}, { path, size: blob.size }, "files");
    for (let off = 0; off < blob.size; off += FILES_CHUNK) {
      await this.file("write", box, "PUT", `/uploads/${upload}`, { offset: off }, blob.slice(off, off + FILES_CHUNK), false);
    }
    return this.work("write", box, "POST", `/uploads/${upload}/commit`, {}, {}, "files");
  }

  /** A raw request to the files door; `timed` false for a streamed body, which has no overall limit. */
  private async file(mode: "read" | "write", box: string, method: string, path: string, query: Query, body?: Uint8Array | Blob, timed = true): Promise<Response> {
    const door = await this.at<{ url: string; token: string }>("POST", box, "/files", { mode });
    const q = new URLSearchParams();
    for (const [k, v] of Object.entries(query)) if (v !== undefined) q.set(k, String(v));
    const headers: Record<string, string> = { "User-Agent": USER_AGENT, Authorization: `Bearer ${door.token}` };
    if (body !== undefined) headers["Content-Type"] = "application/octet-stream";
    const resp = await fetch(`${door.url}${path}${q.toString() ? `?${q}` : ""}`, { method, headers, body: body as BodyInit | undefined, signal: timed ? AbortSignal.timeout(30_000) : undefined });
    if (!resp.ok) throw apiError(resp.status, await resp.text());
    return resp;
  }

  browserStart({ box }: BoxRef) {
    return this.at("POST", box, "/browser/start");
  }

  browserStop({ box }: BoxRef) {
    return this.at("POST", box, "/browser/stop");
  }

  /** One action of the `browser` tool, as `BrowserSandboxes.act`: `browserAction({ box, action: "navigate", url })`. */
  browserAction({ box, action, ...args }: BoxRef & { action: string; [arg: string]: unknown }) {
    return this.at("POST", box, "/browser/actions", { action, ...args });
  }

  /** Keep the TOTP secret of an `otpauth://totp/` URI; it never comes back out. */
  authenticatorAdd({ box, uri, name }: BoxRef & { uri: string; name?: string }) {
    return this.at("POST", box, "/authenticator", { uri, name });
  }

  authenticatorList({ box }: BoxRef) {
    return this.at("GET", box, "/authenticator");
  }

  authenticatorCode({ box, name }: BoxRef & { name: string }) {
    return this.at("POST", box, `/authenticator/${seg(name)}/code`);
  }

  authenticatorRm({ box, name }: BoxRef & { name: string }) {
    return this.at("DELETE", box, `/authenticator/${seg(name)}`);
  }

  /** SQL over the box's files and tables (a write door); `to` writes the rows to a file. */
  dataQuery({ box, sql, to }: BoxRef & { sql: string; to?: string }) {
    return this.work("write", box, "POST", "/data/query", { sql, to });
  }

  dataTables({ box }: BoxRef) {
    return this.work("read", box, "GET", "/data/tables");
  }

  dataDescribe({ box, name, path }: BoxRef & { name?: string; path?: string }) {
    return this.work("read", box, "GET", "/data/describe", undefined, { name, path });
  }

  documentsText({ box, doc }: BoxRef & { doc: string }) {
    return this.work("read", box, "POST", "/documents/text", { doc });
  }

  documentsInfo({ box, doc }: BoxRef & { doc: string }) {
    return this.work("read", box, "POST", "/documents/info", { doc });
  }

  documentsConvert({ box, doc, out, sheet }: BoxRef & { doc: string; out: string; sheet?: string }) {
    return this.work("write", box, "POST", "/documents/convert", { doc, out, sheet });
  }

  documentsRender({ box, doc, out, pages, dpi }: BoxRef & { doc: string; out: string; pages?: string; dpi?: number }) {
    return this.work("write", box, "POST", "/documents/render", { doc, out, pages, dpi });
  }

  documentsOcr({ box, doc, pages }: BoxRef & { doc: string; pages?: string }) {
    return this.work("read", box, "POST", "/documents/ocr", { doc, pages });
  }

  /** `op` is `merge` (`docs`), `split` (`doc`) or `pages` (keep `pages` of `doc`). */
  documentsPdf({ box, op, out, doc, docs, pages }: BoxRef & { op: string; out: string; doc?: string; docs?: string[]; pages?: string }) {
    return this.work("write", box, "POST", "/documents/pdf", { op, out, doc, docs, pages });
  }

  documentsWrite({ box, out, blocks, sheets, template, replace }: BoxRef & {
    out: string;
    blocks?: unknown[];
    sheets?: unknown[];
    template?: string;
    replace?: Record<string, string>;
  }) {
    return this.work("write", box, "POST", "/documents/write", { out, blocks, sheets, template, replace });
  }

  mediaProbe({ box, path }: BoxRef & { path: string }) {
    return this.work("read", box, "GET", "/media/probe", undefined, { path });
  }

  mediaConvert({ box, path, to, height }: BoxRef & { path: string; to: string; height?: number }) {
    return this.work("write", box, "POST", "/media/convert", { path, to, height });
  }

  mediaTrim({ box, path, to, endS, startS, height }: BoxRef & { path: string; to: string; endS: number; startS?: number; height?: number }) {
    return this.work("write", box, "POST", "/media/trim", { path, to, start_s: startS, end_s: endS, height });
  }

  mediaThumbnail({ box, path, to, atS, height }: BoxRef & { path: string; to: string; atS?: number; height?: number }) {
    return this.work("write", box, "POST", "/media/thumbnail", { path, to, at_s: atS, height });
  }

  mediaFrames({ box, path, to, everyS, maxFrames, height }: BoxRef & { path: string; to: string; everyS?: number; maxFrames?: number; height?: number }) {
    return this.work("write", box, "POST", "/media/frames", { path, to, every_s: everyS, max_frames: maxFrames, height });
  }

  mediaTranscribe({ box, path, to, transcript, language }: BoxRef & { path: string; to?: string; transcript?: string; language?: string }) {
    return this.work("write", box, "POST", "/media/transcribe", { path, to, transcript, language });
  }

  /** A long media call answers `running` with its id; poll it here. */
  mediaJob({ box, jobId }: BoxRef & { jobId: string }) {
    return this.work("read", box, "GET", "/media/job", undefined, { id: jobId });
  }

  gitClone({ box, url, repo, branch, depth, token, gitUser }: BoxRef & { url: string; repo?: string; branch?: string; depth?: number; token?: string; gitUser?: string }) {
    return this.work("write", box, "POST", "/git/clone", { url, repo, branch, depth, token, user: gitUser });
  }

  gitStatus({ box, repo }: BoxRef & { repo: string }) {
    return this.work("read", box, "GET", "/git/status", undefined, { repo });
  }

  gitLog({ box, repo, rev, count }: BoxRef & { repo: string; rev?: string; count?: number }) {
    return this.work("read", box, "GET", "/git/log", undefined, { repo, rev, limit: count });
  }

  gitDiff({ box, repo, rev, against, staged, file }: BoxRef & { repo: string; rev?: string; against?: string; staged?: boolean; file?: string }) {
    return this.work("read", box, "GET", "/git/diff", undefined, { repo, from: rev, to: against, staged: staged || undefined, path: file });
  }

  gitShow({ box, repo, rev, file }: BoxRef & { repo: string; rev?: string; file?: string }) {
    return this.work("read", box, "GET", "/git/show", undefined, { repo, rev, path: file });
  }

  /** `op` `list` (default, a read door), `create` or `switch` (a write door). */
  gitBranch({ box, repo, op, branch, rev }: BoxRef & { repo: string; op?: string; branch?: string; rev?: string }) {
    return this.work(op === undefined || op === "list" ? "read" : "write", box, "POST", "/git/branch", { repo, op, name: branch, from: rev });
  }

  gitAdd({ box, repo, paths }: BoxRef & { repo: string; paths: string[] }) {
    return this.work("write", box, "POST", "/git/add", { repo, paths });
  }

  gitCommit({ box, repo, message }: BoxRef & { repo: string; message: string }) {
    return this.work("write", box, "POST", "/git/commit", { repo, message });
  }

  gitPull({ box, repo, token, gitUser }: BoxRef & { repo: string; token?: string; gitUser?: string }) {
    return this.work("write", box, "POST", "/git/pull", { repo, token, user: gitUser });
  }

  gitPush({ box, repo, branch, token, gitUser }: BoxRef & { repo: string; branch?: string; token?: string; gitUser?: string }) {
    return this.work("write", box, "POST", "/git/push", { repo, branch, token, user: gitUser });
  }

  /** Ask the person a question; `kind` is `approve`, `choice`, `text` or `secret`. Answering is the console's alone. 201 with the question's `id`. */
  askQuestion({ box, kind, question, options }: BoxRef & { kind: string; question: string; options?: string[] }) {
    return this.at("POST", box, "/ask", { kind, question, options });
  }

  askList({ box }: BoxRef) {
    return this.at("GET", box, "/ask");
  }

  /** One long-poll; `answer` is null until answered, so call again. */
  askWait({ box, questionId, wait }: BoxRef & { questionId: string; wait?: number }) {
    return this.at("GET", box, `/ask/${seg(questionId)}`, undefined, { wait });
  }

  askCancel({ box, questionId }: BoxRef & { questionId: string }) {
    return this.at("DELETE", box, `/ask/${seg(questionId)}`);
  }

  mailAddress({ box }: BoxRef) {
    return this.work("read", box, "GET", "/mail/address", undefined, {}, "files");
  }

  /** The inbox, newest first. */
  mailList({ box, limit }: BoxRef & { limit?: number }) {
    return this.work("read", box, "GET", "/mail/list", undefined, { limit }, "files");
  }

  /** One inbox message by its path; `saveTo` also saves its attachments there (a write door). */
  mailRead({ box, message, saveTo }: BoxRef & { message: string; saveTo?: string }) {
    return this.work(saveTo ? "write" : "read", box, saveTo ? "POST" : "GET", "/mail/read", undefined, { path: message, to: saveTo }, "files");
  }

  mailSend({ box, recipients, subject, text, html, attachments, replyTo }: BoxRef & {
    recipients: string[];
    subject: string;
    text?: string;
    html?: string;
    attachments?: string[];
    replyTo?: string;
  }) {
    return this.work("write", box, "POST", "/mail/send", { to: recipients, subject, text, html, attachments, reply_to: replyTo });
  }

  mailSent({ box, limit }: BoxRef & { limit?: number }) {
    return this.work("read", box, "GET", "/mail/sent", undefined, { limit });
  }

  sheetList({ box }: BoxRef) {
    return this.work("read", box, "GET", "/sheet/list");
  }

  sheetCreate({ box, workbook }: BoxRef & { workbook: string }) {
    return this.work("write", box, "POST", "/sheet/create", { workbook });
  }

  sheetRead({ box, workbook, sheet, range }: BoxRef & { workbook: string; sheet?: string; range?: string }) {
    return this.work("read", box, "GET", "/sheet/read", undefined, { workbook, sheet, range });
  }

  sheetWrite({ box, workbook, cells, sheet }: BoxRef & { workbook: string; cells: unknown; sheet?: string }) {
    return this.work("write", box, "POST", "/sheet/write", { workbook, sheet, cells });
  }

  sheetImport({ box, workbook, xlsx }: BoxRef & { workbook: string; xlsx: string }) {
    return this.work("write", box, "POST", "/sheet/import", { workbook, xlsx });
  }

  sheetExport({ box, workbook, xlsx }: BoxRef & { workbook: string; xlsx: string }) {
    return this.work("write", box, "POST", "/sheet/export", { workbook, xlsx });
  }

  sheetDelete({ box, workbook }: BoxRef & { workbook: string }) {
    return this.work("write", box, "POST", "/sheet/delete", { workbook });
  }

  boardNote({ box, note }: BoxRef & { note: string }) {
    return this.work("write", box, "POST", "/board/notes", { note });
  }

  boardNotes({ box, after }: BoxRef & { after?: number }) {
    return this.work("read", box, "GET", "/board/notes", undefined, { after });
  }

  boardGet({ box, key }: BoxRef & { key: string }) {
    return this.work("read", box, "GET", "/board/kv", undefined, { key });
  }

  /** Set a key; with `version` only if it is still that version (compare-and-swap). */
  boardSet({ box, key, value, version }: BoxRef & { key: string; value: unknown; version?: number }) {
    return this.work("write", box, "PUT", "/board/kv", { key, value, version });
  }

  boardDelete({ box, key, version }: BoxRef & { key: string; version?: number }) {
    return this.work("write", box, "DELETE", "/board/kv", undefined, { key, version });
  }

  boardKeys({ box, prefix }: BoxRef & { prefix?: string }) {
    return this.work("read", box, "GET", "/board/keys", undefined, { prefix });
  }

  /** A lease lock; the answer's fence token goes to `boardRenew` and `boardUnlock`. */
  boardLock({ box, lock, ttlSecs }: BoxRef & { lock: string; ttlSecs?: number }) {
    return this.work("write", box, "POST", "/board/lock", { lock, ttl_secs: ttlSecs });
  }

  boardRenew({ box, lock, fence, ttlSecs }: BoxRef & { lock: string; fence: number; ttlSecs?: number }) {
    return this.work("write", box, "POST", "/board/renew", { lock, fence, ttl_secs: ttlSecs });
  }

  boardUnlock({ box, lock, fence }: BoxRef & { lock: string; fence: number }) {
    return this.work("write", box, "POST", "/board/unlock", { lock, fence });
  }

  boardPublish({ box, event }: BoxRef & { event: unknown }) {
    return this.work("write", box, "POST", "/board/events", { event });
  }

  boardEvents({ box, after, waitSecs }: BoxRef & { after?: number; waitSecs?: number }) {
    return this.work("read", box, "GET", "/board/events", undefined, { after, wait_secs: waitSecs });
  }

  searchQuery({ box, query, path, fileType, limit }: BoxRef & { query: string; path?: string; fileType?: string; limit?: number }) {
    return this.work("read", box, "POST", "/search/query", { query, path, type: fileType, limit });
  }

  searchIndex({ box }: BoxRef) {
    return this.work("read", box, "POST", "/search/index", {});
  }

  searchStatus({ box }: BoxRef) {
    return this.work("read", box, "GET", "/search/status");
  }

  /** Delete the index (a write door). */
  searchReset({ box }: BoxRef) {
    return this.work("write", box, "POST", "/search/reset", {});
  }

  /** Call a box's files door: `POST /files` for `mode`, then `path` under its url, moved to `/boxwork/` for the work service (`"files"` keeps `kode-files`). */
  private async work<T = unknown>(mode: "read" | "write", box: string, method: string, path: string, body?: ToolArgs, query: Query = {}, svc: "boxwork" | "files" = "boxwork"): Promise<T> {
    const door = await this.at<{ url: string; token: string }>("POST", box, "/files", { mode });
    const q = new URLSearchParams();
    for (const [k, v] of Object.entries(query)) if (v !== undefined) q.set(k, String(v));
    return new Ide({ url: svc === "files" ? door.url : door.url.replace("/files/", "/boxwork/"), token: door.token }).http<T>(method, path + (q.toString() ? `?${q}` : ""), body);
  }

  private at<T = unknown>(method: string, box: string, tail = "", body?: unknown, query: Query = {}) {
    const [owner, name] = owned(box);
    return this.c.request<T>(method, `/v1/boxes/${seg(name)}${tail}`, body, { owner, ...query });
  }
}

/** An MCP server: `"name"`, `"team/name"`, or its id. */
export interface McpServerRef {
  server: string;
}

/** A variable of an MCP server; `${NAME}` in its `url` or `headers` is filled from it. */
export interface McpVar {
  name: string;
  default?: string;
  secret?: boolean;
  description?: string;
}

export interface McpServerFields {
  url?: string;
  description?: string;
  headers?: Record<string, string>;
  vars?: McpVar[];
  tools?: string[];
  protocolVersion?: string;
}

/** MCP servers that boxes attach, over `/v1/mcp-servers`. */
export class McpServers {
  constructor(private readonly c: Kloudlite) {}

  /** 201 `{id, status}`; the first check runs before the answer. */
  create({ server, ...fields }: McpServerRef & McpServerFields & { url: string }) {
    const [team, name] = owned(server);
    return this.c.request("POST", "/v1/mcp-servers", { name, team, ...fields });
  }

  /** Your servers (or `team`'s) and the built-in `kode`. */
  list({ team }: { team?: string } = {}) {
    return this.c.request<unknown[]>("GET", "/v1/mcp-servers", undefined, { team });
  }

  get({ server }: McpServerRef) {
    return this.at("GET", server);
  }

  /** Change the given fields, then re-check. */
  update({ server, ...fields }: McpServerRef & McpServerFields) {
    return this.at("PATCH", server, "", fields);
  }

  /** 204, or 409 `IN_USE` naming the boxes that attach it. */
  delete({ server }: McpServerRef) {
    return this.at("DELETE", server);
  }

  /** Check it now with the defaults. */
  check({ server }: McpServerRef) {
    return this.at("POST", server, "/check");
  }

  /** Its tools with input schemas, fetched live; `via` (`box/alias`) uses that attachment's vars. */
  tools({ server, via }: McpServerRef & { via?: string }) {
    return this.at("GET", server, "/tools", undefined, { via });
  }

  private at<T = unknown>(method: string, server: string, tail = "", body?: unknown, query: Query = {}) {
    const [owner, name] = owned(server);
    return this.c.request<T>(method, `/v1/mcp-servers/${seg(name)}${tail}`, body, { owner, ...query });
  }
}

/** Where a browser action acts: a `ref` from the latest snapshot, visible `text` (`nth` 0-based, `exact` whole-name), or a viewport point. */
export type BrowserTarget = ({ ref: string } | { text: string; nth?: number; exact?: boolean } | { x: number; y: number }) & { tab?: string };

export interface ClickOptions {
  target: BrowserTarget;
  button?: "left" | "right" | "middle";
  count?: number;
  modifiers?: ("Alt" | "Control" | "Meta" | "Shift")[];
}

/** What a click changed: the URL (`navigated`), a tab it opened (now active), a dialog it opened. */
export interface ClickResult {
  url?: string;
  navigated?: boolean;
  opened_tab?: unknown;
  dialog?: unknown;
  message?: string;
  [k: string]: unknown;
}

export interface SnapshotResult {
  tab: string;
  url: string;
  title: string;
  tree: string;
  refs: number;
  truncated: boolean;
  /** Pass as `offset` for the next page of lines. */
  next_offset?: number;
  /** Why the page looks like a challenge (captcha): only a person may go on; see `askHuman`. */
  challenge?: string;
  hint?: string;
}

export interface AskHumanResult {
  state: "handed_back" | "waiting" | "timed_out";
  handedBack: boolean;
  controller?: unknown;
  remaining_secs?: number;
  hint?: string;
}

/** One `ask_human` call is held up to 50 s by the service; the client waits past that. */
const ASK_HUMAN_CALL_MS = 70_000;

/** A browser sandbox: `"name"`, `"team/name"`, or its id (`bs-…`). */
export interface BrowserSandboxRef {
  sandbox: string;
}

/** Cloud Chromium browsers that keep cookies, storage, tabs and downloads, over `/v1/browser-sandboxes`. */
export class BrowserSandboxes {
  constructor(private readonly c: Kloudlite) {}

  /** 201; it starts running unless `running` is false. */
  create({ sandbox, sizeGb, locale, timezone, viewport, tabs, memoryMb, running, idleStopMinutes }: BrowserSandboxRef & {
    sizeGb: number;
    locale?: string;
    timezone?: string;
    viewport?: { width: number; height: number };
    tabs?: number;
    memoryMb?: number;
    running?: boolean;
    idleStopMinutes?: number;
  }) {
    const [team, name] = owned(sandbox);
    const limits = tabs === undefined && memoryMb === undefined ? undefined : { tabs, memoryMb };
    return this.c.request("POST", "/v1/browser-sandboxes", {
      name, team, sizeGb, locale, timezone, viewport, limits, running, idleStopMinutes,
    });
  }

  list({ team }: { team?: string } = {}) {
    return this.c.request<unknown[]>("GET", "/v1/browser-sandboxes", undefined, { team });
  }

  get({ sandbox }: BrowserSandboxRef) {
    return this.at("GET", sandbox);
  }

  /** 202; its state, downloads and snapshots go with it. */
  delete({ sandbox }: BrowserSandboxRef) {
    return this.at("DELETE", sandbox);
  }

  resize({ sandbox, sizeGb }: BrowserSandboxRef & { sizeGb: number }) {
    return this.at("PUT", sandbox, "/size", { sizeGb });
  }

  /** Minutes unused before a running browser stops itself (0..=1440, 0 never); from the next start. */
  setIdle({ sandbox, minutes }: BrowserSandboxRef & { minutes: number }) {
    return this.at("PATCH", sandbox, "", { idleStopMinutes: minutes });
  }

  /** 409 `RUNNING_LIMIT` past 3 running; 503 `NO_CAPACITY` means try again. */
  start({ sandbox }: BrowserSandboxRef) {
    return this.at("POST", sandbox, "/start");
  }

  /** Saves the state and closes the browser. */
  stop({ sandbox }: BrowserSandboxRef) {
    return this.at("POST", sandbox, "/stop");
  }

  /** One action of the `browser` tool; `args` are its own arguments, e.g. `{ url }` for `navigate`. */
  act<T = unknown>({ sandbox, action, args = {} }: BrowserSandboxRef & { action: string; args?: ToolArgs }) {
    return this.at<T>("POST", sandbox, "/actions", { ...args, action });
  }

  /** The page as an accessibility tree with refs; `scope` (a ref or text) narrows it, `offset` (lines) pages on from `next_offset`. */
  snapshot({ sandbox, tab, scope, maxChars, interactiveOnly, offset }: BrowserSandboxRef & {
    tab?: string; scope?: string; maxChars?: number; interactiveOnly?: boolean; offset?: number;
  }) {
    return this.act<SnapshotResult>({ sandbox, action: "snapshot", args: { tab, scope, max_chars: maxChars, interactive_only: interactiveOnly, offset } });
  }

  click({ sandbox, target, button, count, modifiers }: BrowserSandboxRef & ClickOptions) {
    return this.act<ClickResult>({ sandbox, action: "click", args: { ...target, button, count, modifiers } });
  }

  dblclick({ sandbox, target, button, modifiers }: BrowserSandboxRef & Omit<ClickOptions, "count">) {
    return this.act<ClickResult>({ sandbox, action: "dblclick", args: { ...target, button, modifiers } });
  }

  /** Drag `target` onto `to` (a target) or the point `toX`/`toY`. */
  drag({ sandbox, target, to, toX, toY }: BrowserSandboxRef & { target: BrowserTarget; to?: BrowserTarget; toX?: number; toY?: number }) {
    return this.act({ sandbox, action: "drag", args: { ...target, to, to_x: toX, to_y: toY } });
  }

  hover({ sandbox, target }: BrowserSandboxRef & { target: BrowserTarget }) {
    return this.act({ sandbox, action: "hover", args: { ...target } });
  }

  focus({ sandbox, target }: BrowserSandboxRef & { target: BrowserTarget }) {
    return this.act({ sandbox, action: "focus", args: { ...target } });
  }

  /** Type `value` into `target`; `submit` presses Enter after. */
  type({ sandbox, target, value, submit }: BrowserSandboxRef & { target: BrowserTarget; value: string; submit?: boolean }) {
    return this.act({ sandbox, action: "type", args: { ...target, value, submit } });
  }

  select({ sandbox, target, value }: BrowserSandboxRef & { target: BrowserTarget; value: string }) {
    return this.act({ sandbox, action: "select", args: { ...target, value } });
  }

  /** Put a file into a file input: `path` in the sandbox's files area, or `name` with `contentB64`. */
  upload({ sandbox, target, path, name, contentB64 }: BrowserSandboxRef & { target: BrowserTarget; path?: string; name?: string; contentB64?: string }) {
    return this.act({ sandbox, action: "upload", args: { ...target, path, name, content_b64: contentB64 } });
  }

  /** No target: the page; a target alone: into view; `direction` with `amount` (CSS px) wheels at the target or the viewport. */
  scroll({ sandbox, target, direction, amount }: BrowserSandboxRef & { target?: BrowserTarget; direction?: "up" | "down" | "left" | "right"; amount?: number }) {
    return this.act({ sandbox, action: "scroll", args: { ...target, direction, amount } });
  }

  /** `innerText` of `target`, the page, or a downloaded `file`. */
  readText({ sandbox, target, maxChars, file }: BrowserSandboxRef & { target?: BrowserTarget; maxChars?: number; file?: string }) {
    return this.act<{ text: string; chars: number; truncated: boolean }>({ sandbox, action: "read_text", args: { ...target, max_chars: maxChars, file } });
  }

  /** Wait for one of `text`, `selector`, `url` (contains), `ref` or `idle`; `gone` waits for it to go away. */
  waitFor({ sandbox, text, selector, url, ref, idle, gone, timeoutMs, tab }: BrowserSandboxRef & {
    text?: string; selector?: string; url?: string; ref?: string; idle?: boolean; gone?: boolean; timeoutMs?: number; tab?: string;
  }) {
    return this.act({ sandbox, action: "wait_for", args: { text, selector, url, ref, idle, gone, timeout_ms: timeoutMs, tab } });
  }

  /** Answer the tab's open JS dialog. */
  dialog({ sandbox, accept, promptText, tab }: BrowserSandboxRef & { accept: boolean; promptText?: string; tab?: string }) {
    return this.act({ sandbox, action: "dialog", args: { accept, prompt_text: promptText, tab } });
  }

  switchTab({ sandbox, tab }: BrowserSandboxRef & { tab: string }) {
    return this.act({ sandbox, action: "switch_tab", args: { tab } });
  }

  /** Play, pause, seek (to `time` seconds), mute or unmute a `<video>`/`<audio>`. */
  media({ sandbox, target, op, time }: BrowserSandboxRef & { target: BrowserTarget; op: "play" | "pause" | "seek" | "mute" | "unmute"; time?: number }) {
    return this.act({ sandbox, action: "media", args: { ...target, op, time } });
  }

  /** Finished downloads (`files`) and those still running (`in_progress`). */
  downloads({ sandbox }: BrowserSandboxRef) {
    return this.act<{ files: unknown[]; in_progress: unknown[] }>({ sandbox, action: "downloads" });
  }

  /**
   * Ask a person to take over (a captcha, a login) and wait until they hand back or `waitSecs` runs out. The service holds
   * each call up to 50 s and answers `waiting`; this calls again (the same ask) until the state is not `waiting`.
   */
  async askHuman({ sandbox, reason, waitSecs }: BrowserSandboxRef & { reason: string; waitSecs?: number }): Promise<AskHumanResult> {
    const [owner, name] = owned(sandbox);
    for (;;) {
      const { body } = await this.c[RAW]("POST", `/v1/browser-sandboxes/${seg(name)}/actions`, { action: "ask_human", reason, wait_secs: waitSecs }, { owner }, { timeoutMs: ASK_HUMAN_CALL_MS });
      const r = body as AskHumanResult;
      if (r.state !== "waiting") return r;
    }
  }

  /** `"take"`: a person takes control from the agent; `"release"` hands it back. */
  control({ sandbox, action }: BrowserSandboxRef & { action: "take" | "release" }) {
    return this.at("POST", sandbox, "/control", { action });
  }

  private at<T = unknown>(method: string, sandbox: string, tail = "", body?: unknown) {
    const [owner, name] = owned(sandbox);
    return this.c.request<T>(method, `/v1/browser-sandboxes/${seg(name)}${tail}`, body, { owner });
  }
}

/** A tool box: `"name"`, `"team/name"`, or its id (`tb-…`). */
export interface ToolBoxRef {
  box: string;
}

export type DoorMode = "control" | "view";

/** `POST …/door`: the box's service at `url`, `token` its bearer until `expires_at` (unix seconds). */
export interface ToolBoxDoor {
  url: string;
  token: string;
  expires_at: number;
  mode: DoorMode;
  embed_url?: string;
}

/** An action's answer: the engine's text, and each PNG it wrote (`png` base64 when at most 8 MiB, else the path only). */
export interface ActResult {
  text: string;
  images: { path: string; bytes: number; png?: string }[];
}

/** `export`'s answer: the files it wrote, relative to the box's `files/` (as `download` and `read` take them). */
export interface ExportResult extends ActResult {
  paths: string[];
}

export type FormaView = "quad" | "front" | "back" | "right" | "left" | "top" | "iso";

/**
 * Messages the embedded viewer (`embedUrl`) posts to its parent page: `ready` once it shows the box, one `event` per
 * action the box runs, one `render` per new frame on screen, and `pick` when someone clicks a part in the 3D tab.
 */
export type ToolBoxEmbedMessage =
  | { type: "kode:toolbox:ready"; kind: string; mode: "view" | "control"; who: string; views: string[] }
  | { type: "kode:toolbox:event"; seq: number; action: string; actor: string; ok: boolean; code?: string; summary: string }
  | { type: "kode:toolbox:render"; seq: number; view: string; size: number }
  | { type: "kode:toolbox:pick"; name: string };

/** The most one `read` answers (the guest's `ACTION_OUTPUT_INLINE_MAX`); `download` reads in chunks of it. */
export const TOOLBOX_READ_MAX = 1024 * 1024;
/** Above the longest action timeout (30 min). */
const TOOLBOX_ACT_MS = 1_830_000;

/**
 * Tool boxes, over `/v1/tool-boxes`: one engine of a KIND (phase 1: `forma`, 3D modeling) in a VM of its own, with state
 * that outlives stop and start. Actions go through the box's door: `POST /door`, then `POST {url}/act/{action}`. A writing
 * action needs a `control` door, which only the box's one agent gets (403 `NOT_CONTROLLER` for anyone else).
 */
export class ToolBoxes {
  constructor(private readonly c: Kloudlite) {}

  /** The catalog: each kind's id, classes and whole manifest (actions with input schemas). */
  kinds() {
    return this.c.request<unknown[]>("GET", "/v1/tool-kinds");
  }

  /** 201 with the box; it starts running unless `running` is false. `fromBox` (with `fromSnapshot`, else its newest) clones. */
  create({ box, kind, class: klass, sizeGb, running, idleStopMinutes, fromBox, fromSnapshot }: ToolBoxRef & {
    kind: string;
    class?: string;
    sizeGb?: number;
    running?: boolean;
    idleStopMinutes?: number;
    fromBox?: string;
    fromSnapshot?: string | number;
  }) {
    const [team, name] = owned(box);
    return this.c.request("POST", "/v1/tool-boxes", {
      name, kind, team, class: klass, sizeGb, running, idleStopMinutes,
      from: fromBox ? { box: fromBox, snapshot: fromSnapshot } : undefined,
    });
  }

  list({ team, kind }: { team?: string; kind?: string } = {}) {
    return this.c.request<unknown[]>("GET", "/v1/tool-boxes", undefined, { team, kind });
  }

  get({ box }: ToolBoxRef) {
    return this.at("GET", box);
  }

  /** 202; its disk and snapshots go with it. The owner or a team admin only. */
  delete({ box }: ToolBoxRef) {
    return this.at("DELETE", box);
  }

  /** 409 `RUNNING_LIMIT` past 2 running per owner. */
  start({ box }: ToolBoxRef) {
    return this.at("POST", box, "/start");
  }

  stop({ box }: ToolBoxRef) {
    return this.at("POST", box, "/stop");
  }

  /** A class or size applies at the next start; a size only grows. */
  patch({ box, idleStopMinutes, class: klass, sizeGb }: ToolBoxRef & { idleStopMinutes?: number; class?: string; sizeGb?: number }) {
    return this.at("PATCH", box, "", { idleStopMinutes, class: klass, sizeGb });
  }

  /** Give control to `agent` (`token:<id16>` or `netgroup:<name>`); `null` frees it for the next agent that opens a control door. */
  handoff({ box, agent }: ToolBoxRef & { agent: string | null }) {
    return this.at("POST", box, "/handoff", { agent });
  }

  /** `"take"`: a person takes control of the box; `"release"` hands it back. */
  control({ box, action }: ToolBoxRef & { action: "take" | "release" }) {
    return this.at("POST", box, "/control", { action });
  }

  /** Move a stopped box to its kind's newest version (empties the journal). */
  upgrade({ box }: ToolBoxRef) {
    return this.at("POST", box, "/upgrade");
  }

  door({ box, mode }: ToolBoxRef & { mode: DoorMode }) {
    return this.at<ToolBoxDoor>("POST", box, "/door", { mode });
  }

  /**
   * An iframe-able live viewer of the box at the gateway (the token is in the URL fragment). It posts
   * {@link ToolBoxEmbedMessage}s to the parent page.
   */
  async embedUrl({ box, mode = "view", ttlSecs }: ToolBoxRef & { mode?: DoorMode; ttlSecs?: number }): Promise<string> {
    const d = await this.at<ToolBoxDoor>("POST", box, "/door", { mode, embed: true, ttlSecs });
    if (!d.embed_url) throw new Error("the door answer carried no embed_url");
    return d.embed_url;
  }

  /** Run one action of the box's kind (or a built-in) through a control door; `input` is checked against its schema. */
  act<T = ActResult>({ box, action, input = {} }: ToolBoxRef & { action: string; input?: ToolArgs }): Promise<T> {
    return this.through<T>(box, "control", "POST", `/act/${seg(action)}`, input);
  }

  /** Forma: run Forma code against the scene; `out` paths are built, rendered and exported in the same call. */
  eval({ box, ...input }: ToolBoxRef & { code: string; strict?: boolean; out?: string[]; part?: string; scene?: boolean; size?: number; view?: FormaView }) {
    return this.act({ box, action: "eval", input });
  }

  /** Forma: read the scene (invariants), one `part`, `lint`, or a language `topic`; writes nothing. */
  inspect({ box, ...input }: ToolBoxRef & { topic?: string; part?: string; lint?: boolean }) {
    return this.act({ box, action: "inspect", input });
  }

  /** Forma: scene checkpoints: `checkpoint`/`rollback` a `tag`, `undo`, or `reset` (also empties the journal). */
  tx({ box, ...input }: ToolBoxRef & { action: "checkpoint" | "rollback" | "undo" | "reset"; tag?: string }) {
    return this.act({ box, action: "tx", input });
  }

  /** Forma: write the scene (or one `part`) to `path` or `paths` (.glb .step .stl .3mf .obj .svg .png); answers the paths written. */
  async export({ box, ...input }: ToolBoxRef & { path?: string; paths?: string[]; part?: string; scene?: boolean; size?: number; view?: FormaView }): Promise<ExportResult> {
    const r = await this.act({ box, action: "export", input });
    return { ...r, paths: input.paths ?? (input.path ? [input.path] : []) };
  }

  /** The entries of a directory under `files/` (the root by default). */
  files({ box, path }: ToolBoxRef & { path?: string }) {
    return this.through<{ files: { name: string; dir: boolean; size: number }[] }>(box, "view", "POST", "/act/files", { path });
  }

  /** At most `length` (≤ 1 MiB) bytes of a file from `offset`: `text` when UTF-8, else `base64`. */
  read({ box, path, offset, length }: ToolBoxRef & { path: string; offset?: number; length?: number }) {
    return this.through<{ text?: string; base64?: string }>(box, "view", "POST", "/act/read", { path, offset, length });
  }

  /** Write text (at most 1 MiB) to a file under `files/`. */
  write({ box, path, content }: ToolBoxRef & { path: string; content: string }) {
    return this.through<{ written: string }>(box, "control", "POST", "/act/write", { path, content });
  }

  /** The kind's manifest, the engine's own descriptions and the built-ins. */
  describe({ box }: ToolBoxRef) {
    return this.through(box, "view", "GET", "/describe");
  }

  /** A whole file's bytes, read through `read` 1 MiB at a time over one view door. */
  async download({ box, path }: ToolBoxRef & { path: string }): Promise<Uint8Array> {
    const d = await this.door({ box, mode: "view" });
    const ide = new Ide({ url: d.url, token: d.token });
    const parts: Uint8Array[] = [];
    let size = 0;
    for (;;) {
      const r = await ide.http<{ text?: string; base64?: string }>("POST", "/act/read", { path, offset: size, length: TOOLBOX_READ_MAX });
      const b = r.base64 !== undefined ? Uint8Array.from(atob(r.base64), (ch) => ch.charCodeAt(0)) : new TextEncoder().encode(r.text ?? "");
      parts.push(b);
      size += b.length;
      if (b.length < TOOLBOX_READ_MAX) break;
    }
    const out = new Uint8Array(size);
    let at = 0;
    for (const p of parts) {
      out.set(p, at);
      at += p.length;
    }
    return out;
  }

  /** The box's recent actions (the last 200), read through the api. */
  history({ box }: ToolBoxRef) {
    return this.at<unknown[]>("GET", box, "/history");
  }

  /** Newest first. */
  snapshots({ box }: ToolBoxRef) {
    return this.at<unknown[]>("GET", box, "/snapshots");
  }

  /** 202 `{snapshot, version}`; a running box is 409: stop it first. */
  takeSnapshot({ box, message }: ToolBoxRef & { message?: string }) {
    return this.at<{ snapshot: string; version: number }>("POST", box, "/snapshots", { message });
  }

  /** A stopped box's disk goes back to `snapshot` (a version or an id) before its next start. */
  restore({ box, snapshot }: ToolBoxRef & { snapshot: string | number }) {
    return this.at("POST", box, "/restore", { from: snapshot });
  }

  private async through<T>(box: string, mode: DoorMode, method: string, path: string, body?: ToolArgs): Promise<T> {
    const d = await this.door({ box, mode });
    return new Ide({ url: d.url, token: d.token, timeoutMs: TOOLBOX_ACT_MS }).http<T>(method, path, body);
  }

  private at<T = unknown>(method: string, box: string, tail = "", body?: unknown) {
    const [owner, name] = owned(box);
    return this.c.request<T>(method, `/v1/tool-boxes/${seg(name)}${tail}`, body, { owner });
  }
}

/** A wait that ran out its `timeoutS` — the thing waited on carries on. */
export class TimeoutError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "TimeoutError";
  }
}

const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

/** The `POST /v1/capsules` body; refuses a missing `cmd` before anything is sent. */
function capsuleBody(o: CreateCapsule) {
  if (!Array.isArray(o.cmd) || o.cmd.length === 0 || !o.cmd.every((a) => typeof a === "string")) {
    throw new Error("cmd is required: the program and its arguments as a non-empty array of strings");
  }
  // JSON.stringify drops undefined, so an unset option is absent from the body.
  return {
    cmd: o.cmd, image: o.image, packages: o.packages,
    from_workspace: o.fromWorkspace, from_snapshot: o.fromSnapshot, team: o.team,
    tty: o.tty, stdin: o.stdin, timeout_secs: o.timeoutS, network: o.network,
    env: o.env, cpu: o.cpu, memory_gb: o.memoryGb, disk_gb: o.diskGb,
  };
}

/**
 * Throwaway, isolated machines that run ONE command, over `/v1/capsules`. A capsule starts from
 * an image, from one of your workspaces (`fromWorkspace`) or from a pushed snapshot
 * (`fromSnapshot`), runs `cmd`, and ends when it exits or after `timeoutS` (server default 300):
 *
 *     const sb = await kl.capsules.create({ cmd: ["python3", "-c", "print(6 * 7)"], packages: ["python3"] });
 *     const code = await sb.wait();
 *     console.log(code, await sb.logs());
 *
 * A netgroup's capsule is made with {@link Netgroups.createCapsule}.
 */
export class Capsules {
  constructor(private readonly c: Kloudlite) {}

  /** Returns immediately (202), usually still `pending`; nothing waits for it to run. */
  async create(opts: CreateCapsule): Promise<Capsule> {
    const doc = await this.c.request<CapsuleDoc>("POST", "/v1/capsules", capsuleBody(opts));
    return new Capsule(this.c, doc);
  }

  /** One capsule by id (a name does not resolve). */
  async get({ capsule }: { capsule: string }): Promise<Capsule> {
    return new Capsule(this.c, await this.c.request<CapsuleDoc>("GET", `/v1/capsules/${seg(capsule)}`));
  }

  /**
   * ONE page of the caller's capsules, newest first (`limit` 1..=200, default 50); `team` scopes
   * to that team. {@link listPage} also answers the next cursor.
   */
  async list(o: { team?: string; limit?: number; cursor?: string } = {}): Promise<Capsule[]> {
    return (await this.listPage(o)).capsules;
  }

  /** A page, and the `X-Next-Cursor` to pass as `cursor` for the next one (`null` on the last page). */
  async listPage({ team, limit, cursor }: { team?: string; limit?: number; cursor?: string } = {}): Promise<{ capsules: Capsule[]; nextCursor: string | null }> {
    const r = await this.c[RAW]("GET", "/v1/capsules", undefined, { team, limit, cursor });
    return {
      capsules: ((r.body as CapsuleDoc[] | null) ?? []).map((d) => new Capsule(this.c, d)),
      nextCursor: r.headers.get("X-Next-Cursor"),
    };
  }

  /**
   * One command in a fresh capsule: create, wait for it to exit, read the output, and terminate —
   * ALWAYS, also when anything before it threw (a terminate that fails after an earlier error never
   * hides it). `timeoutS` bounds the wait ({@link TimeoutError}; absent waits as long as it takes).
   */
  async run(opts: RunCapsule): Promise<RunResult> {
    const { timeoutS } = opts;
    // A command allowed longer than the capsule's default lifetime must not be cut by it: the
    // capsule outlives the wait by a minute, within the server's 10 s..24 h.
    const lifetime = timeoutS == null ? opts.timeoutS : Math.min(86_400, Math.max(10, Math.ceil(timeoutS) + 60));
    const sb = await this.create({ ...opts, timeoutS: lifetime });
    let exitCode: number | null, stdout: string;
    try {
      exitCode = await sb.wait({ timeoutS });
      stdout = await sb.logs();
    } catch (e) {
      await sb.terminate().catch(() => {}); // never mask the failure that got us here
      throw e;
    }
    await sb.terminate();
    return { exitCode, stdout, stderr: "", capsule: sb.id };
  }
}

/**
 * A handle on one capsule: `id`, `phase` (`pending`, `starting`, `running`, `terminated`),
 * `reason` once terminated, `exitCode`, and the whole server {@link doc} as of the last answer —
 * {@link refresh} re-reads it.
 */
export class Capsule {
  constructor(
    private readonly c: Kloudlite,
    /** The last doc the server answered; {@link refresh} re-reads it. */
    public doc: CapsuleDoc,
  ) {}

  get id(): string {
    return this.doc.id;
  }

  get phase(): CapsulePhase {
    return this.doc.phase;
  }

  /** Why it ended — `null` until it is `terminated`. */
  get reason(): CapsuleReason | null {
    return this.doc.reason ?? null;
  }

  /** The command's exit code once it exited; `null` before, or when it ended another way. */
  get exitCode(): number | null {
    return this.doc.exit_code ?? null;
  }

  async refresh(): Promise<this> {
    this.doc = await this.c.request<CapsuleDoc>("GET", this.path());
    return this;
  }

  /**
   * Poll until `running` (0.5 s, backing off to 2 s; each poll is a GET). Rejects with an {@link ApiError} (409)
   * naming the reason if it is `terminated` instead, or a {@link TimeoutError} after `timeoutS`.
   */
  async waitRunning({ timeoutS = 120 }: { timeoutS?: number } = {}): Promise<this> {
    const deadline = Date.now() + timeoutS * 1000;
    for (let delay = 500; ; delay = Math.min(delay * 1.5, 2000)) {
      await this.refresh();
      if (this.phase === "running") return this;
      if (this.phase === "terminated") throw this.ended();
      const left = deadline - Date.now();
      if (left <= delay) throw new TimeoutError(`capsule ${this.id} not running after ${timeoutS}s (phase ${this.phase})`);
      await sleep(delay);
    }
  }

  /**
   * The main process's output (stdout and stderr together) as text: the live output while it
   * runs, the last 256 KiB after. `follow: true` holds until the process ends. 409 while the
   * capsule has no output yet (still starting).
   */
  async logs({ follow = false }: { follow?: boolean } = {}): Promise<string> {
    const r = await this.c[RAW]("GET", this.path("/logs"), undefined, { follow: follow ? "true" : undefined },
      { text: true, timeoutMs: follow ? null : undefined });
    return r.body as string;
  }

  /** Not in this SDK: `GET /v1/capsules/{id}/attach` is a WebSocket and this client uses only `fetch`. */
  attach(_o: { cols?: number; rows?: number } = {}): never {
    throw new Error("capsule attach is a WebSocket and is not in the TypeScript SDK");
  }

  /** Stop it for good (202, or 200 if already ended); the record stays until {@link delete}. */
  async terminate(): Promise<this> {
    this.doc = (await this.c.request<CapsuleDoc>("POST", this.path("/terminate"))) ?? this.doc;
    return this;
  }

  /**
   * Block until it has ended and answer its exit code (`null` when it ended some other way than
   * the command exiting; `reason` says how). Waits in steps of at most 20 s, the most the api
   * holds one open; a {@link TimeoutError} past `timeoutS` (absent: no limit).
   */
  async wait({ timeoutS }: { timeoutS?: number } = {}): Promise<number | null> {
    const deadline = timeoutS === undefined ? undefined : Date.now() + timeoutS * 1000;
    for (;;) {
      const leftMs = deadline === undefined ? 20_000 : Math.trunc(deadline - Date.now());
      if (leftMs <= 0) throw new TimeoutError(`capsule ${this.id} still ${this.phase} after ${timeoutS} s`);
      const out = await this.c.request<Partial<CapsuleDoc> | null>("POST", this.path("/wait"), { timeout_ms: Math.min(leftMs, 20_000) });
      const { phase, reason, exit_code, message } = out ?? {};
      this.doc = {
        ...this.doc,
        ...(phase !== undefined && { phase }), ...(reason !== undefined && { reason }),
        ...(exit_code !== undefined && { exit_code }), ...(message !== undefined && { message }),
      };
      if (this.phase === "terminated") return this.exitCode;
    }
  }

  /** Delete the record (204); a capsule still running dies with it. */
  async delete(): Promise<void> {
    await this.c.request("DELETE", this.path());
  }

  private path(tail = ""): string {
    return `/v1/capsules/${seg(this.id)}${tail}`;
  }

  private ended(): ApiError {
    const why = this.reason ?? "unknown reason";
    return new ApiError(409, `capsule ${this.id} is terminated (${why})${this.doc.message ? `: ${this.doc.message}` : ""}`);
  }
}

/** A pipeline definition: the JSON of the pipeline definition reference. `name` is the pipeline's. */
export type PipelineDefinition = { name: string } & Record<string, unknown>;

/** A pipeline document, as the definition routes answer it. */
export interface PipelineDoc {
  owner: string;
  name: string;
  /** The version shown, and the newest one. */
  version: number;
  latestVersion: number;
  createdBy: string;
  createdAtMs: number;
  definitionSha256: string;
  definition: PipelineDefinition;
  triggers: { schedule?: unknown[]; webhook?: boolean; after?: unknown };
  webhook: { set: boolean };
  /** The webhook URL with its secret: only in the answer of the save that made it. */
  webhookUrl?: string;
}

/** One row of `GET /v1/pipelines/{owner}`. */
export interface PipelineSummary {
  name: string;
  latestVersion: number;
  updatedAtMs: number;
  triggers: { schedule?: unknown[]; webhook?: boolean; after?: unknown };
}

/** One row of `GET /v1/pipelines/{owner}/{name}/versions`. */
export interface PipelineVersion {
  version: number;
  createdBy: string;
  createdAtMs: number;
  definitionSha256: string;
}

export type RunState = "queued" | "running" | "success" | "failure" | "cancelled";
export type JobState = "pending" | "running" | "success" | "failure" | "skipped" | "cancelled";

/** One job of a run, matrix instances expanded: `key` is unique in the run (`test (postgres16)`). */
export interface RunJob {
  key: string;
  /** The job's name in the definition — what `needs` names. */
  job: string;
  matrix: Record<string, unknown>;
  needs: string[];
  state: JobState;
  capsule: string | null;
  startedAtMs: number | null;
  finishedAtMs: number | null;
  exitCode: number | null;
  failedStep: string | null;
  detail: string | null;
  /** What the job started from; absent for an empty home. */
  home?: { volume: string; name?: string; version?: number; snapshot: string };
  /** What the job saved; absent until the save is ready. */
  saved?: { volume: string; name?: string; version?: number; snapshot: string };
}

/** A run as `/v1` answers it — the wire's camelCase, as stored. */
export interface RunDoc {
  id: string;
  /** Per owner and pipeline, from 1: the name people say out loud. */
  number: number;
  pipeline: string;
  owner: string;
  /** The version the run was planned from; it cannot change. */
  pipelineVersion: number;
  definitionSha256: string;
  event: "manual" | "schedule" | "webhook" | "pipeline";
  inputs: Record<string, unknown>;
  /** As requested: an environment, `{ clone: name }`, or `null` for the pipeline's own. */
  environment: string | { clone: string } | null;
  requestedBy: string;
  requestedAtMs: number;
  state: RunState;
  cancelRequested: boolean;
  startedAtMs: number | null;
  finishedAtMs: number | null;
  detail: string | null;
  jobs: RunJob[];
  /** The version's definition: only when reading one run, and only while the version exists. */
  definition: PipelineDefinition | null;
}

/** One page of a job's log from a byte offset; poll with `next` until `complete`. */
export interface LogPage {
  data: string;
  next: number;
  /** The job has ended and every byte was returned. */
  complete: boolean;
  state: JobState;
}

/**
 * {@link Pipelines.run}: start `pipeline` of `owner`. `version` defaults to the newest.
 * `environment` runs every job that names none in that environment; `clone` instead in a per-run
 * copy of it — one or the other.
 */
export interface RunPipeline {
  owner: string;
  pipeline: string;
  version?: number;
  /** String values of the inputs the pipeline declares. */
  inputs?: Record<string, string>;
  environment?: string;
  clone?: string;
}

/** A job of a run: its index in `jobs`, or its `key`. */
export type JobRef = number | string;

const RUN_TERMINAL: readonly RunState[] = ["success", "failure", "cancelled"];

/**
 * Pipelines, over `/v1/pipelines`: a JSON definition stored as numbered versions, run job by job
 * in capsules.
 *
 *     await kl.pipelines.create({ owner: "acme", definition });
 *     const run = await kl.pipelines.run({ owner: "acme", pipeline: "test", inputs: { target: "staging" } });
 *     for await (const chunk of run.follow({ job: "test" })) process.stdout.write(chunk);
 *     console.log(await run.wait()); // "success"
 */
export class Pipelines {
  constructor(private readonly c: Kloudlite) {}

  private base(owner: string, name?: string): string {
    return `/v1/pipelines/${seg(owner)}` + (name === undefined ? "" : `/${seg(name)}`);
  }

  /** Save `definition` (its `name` is the pipeline's) as version 1. A webhook trigger's URL is in `webhookUrl`, this once. 409 if the name exists. */
  create({ owner, definition }: { owner: string; definition: PipelineDefinition }) {
    return this.c.request<PipelineDoc>("POST", this.base(owner), definition);
  }

  /**
   * Replace the definition: a changed one is the next version, an equal one saves nothing. To roll
   * back, send an old definition. A concurrent save rejects with an {@link ApiError} 409 (`changed; retry`).
   */
  update({ owner, name, definition }: { owner: string; name: string; definition: PipelineDefinition }) {
    return this.c.request<PipelineDoc>("PUT", this.base(owner, name), definition);
  }

  list({ owner }: { owner: string }) {
    return this.c.request<PipelineSummary[]>("GET", this.base(owner));
  }

  /** `version` defaults to the latest. */
  get({ owner, name, version }: { owner: string; name: string; version?: number }) {
    return this.c.request<PipelineDoc>("GET", this.base(owner, name), undefined, { version });
  }

  /** Oldest first. */
  versions({ owner, name }: { owner: string; name: string }) {
    return this.c.request<PipelineVersion[]>("GET", `${this.base(owner, name)}/versions`);
  }

  /** Delete the pipeline and its versions; finished runs stay. 409 while a run is queued or running. */
  async delete({ owner, name }: { owner: string; name: string }): Promise<void> {
    await this.c.request("DELETE", this.base(owner, name));
  }

  /** 409 for the latest version or one a queued or running run uses. */
  async deleteVersion({ owner, name, version }: { owner: string; name: string; version: number }): Promise<void> {
    await this.c.request("DELETE", `${this.base(owner, name)}/versions/${version}`);
  }

  /** A new webhook secret; the old URL stops at once. The URL is shown only here. */
  rotateWebhook({ owner, name }: { owner: string; name: string }) {
    return this.c.request<{ webhookUrl: string }>("POST", `${this.base(owner, name)}/webhook/rotate`);
  }

  /**
   * Start a run by hand and answer it at once (202), `queued`. A version that cannot run rejects
   * with an {@link ApiError} 422 whose message lists every reason, and nothing is recorded.
   */
  async run({ owner, pipeline, version, inputs, environment, clone }: RunPipeline): Promise<Run> {
    if (environment !== undefined && clone !== undefined) throw new Error("pass environment or clone, not both");
    const body = { version, inputs, environment: clone !== undefined ? { clone } : environment };
    return new Run(this.c, await this.c.request<RunDoc>("POST", `${this.base(owner, pipeline)}/runs`, body));
  }

  /** The pipeline's runs, newest first (`limit` default 50, at most 200). */
  async runs({ owner, pipeline, limit }: { owner: string; pipeline: string; limit?: number }): Promise<Run[]> {
    const docs = await this.c.request<RunDoc[]>("GET", `${this.base(owner, pipeline)}/runs`, undefined, { limit });
    return (docs ?? []).map((d) => new Run(this.c, d));
  }

  /** One run by its id (`1760400000000-0a1b2c`). */
  async getRun({ owner, pipeline, run }: { owner: string; pipeline: string; run: string }): Promise<Run> {
    return new Run(this.c, await this.c.request<RunDoc>("GET", `${this.base(owner, pipeline)}/runs/${seg(run)}`));
  }
}

/** One pipeline run: the last doc seen ({@link doc}) plus the calls on it. */
export class Run {
  constructor(
    private readonly c: Kloudlite,
    /** The last doc the server answered; {@link refresh} re-reads it. */
    public doc: RunDoc,
  ) {}

  get id(): string {
    return this.doc.id;
  }

  get number(): number {
    return this.doc.number;
  }

  get state(): RunState {
    return this.doc.state;
  }

  get jobs(): RunJob[] {
    return this.doc.jobs ?? [];
  }

  async refresh(): Promise<this> {
    this.doc = await this.c.request<RunDoc>("GET", this.path());
    return this;
  }

  /**
   * Ask it to stop: a queued run is cancelled at once, a running one once its worker has ended
   * its capsules — {@link wait} sees it reach `cancelled`.
   */
  async cancel(): Promise<this> {
    this.doc = (await this.c.request<RunDoc>("POST", this.path("/cancel"))) ?? this.doc;
    return this;
  }

  /**
   * Poll every `pollS` (default 5) until the run has ended and answer its final state; a
   * {@link TimeoutError} after `timeoutS` (absent: no limit).
   */
  async wait({ timeoutS, pollS = 5 }: { timeoutS?: number; pollS?: number } = {}): Promise<RunState> {
    const deadline = timeoutS === undefined ? Infinity : Date.now() + timeoutS * 1000;
    while (!RUN_TERMINAL.includes(this.state)) {
      await this.refresh();
      if (RUN_TERMINAL.includes(this.state)) break;
      const left = deadline - Date.now();
      if (left <= 0) throw new TimeoutError(`run ${this.id} still ${this.state} after ${timeoutS}s`);
      await sleep(Math.min(pollS * 1000, left));
    }
    return this.state;
  }

  /** The job's whole log so far (combined stdout and stderr), every page of it. */
  async logs({ job }: { job: JobRef }): Promise<string> {
    const index = this.jobIndex(job);
    let out = "";
    for (let offset = 0; ; ) {
      const page = await this.page(index, offset);
      out += page.data ?? "";
      const next = page.next ?? offset;
      if (page.complete || next <= offset) return out;
      offset = next;
    }
  }

  /**
   * The job's log in chunks as it is written — from the first byte, polling every `pollS`
   * (default 5) while nothing new has landed — ending once the job has ended and every byte was
   * yielded: `for await (const chunk of run.follow({ job: "test" }))`.
   */
  async *follow({ job, pollS = 5 }: { job: JobRef; pollS?: number }): AsyncGenerator<string> {
    const index = this.jobIndex(job);
    for (let offset = 0; ; ) {
      const page = await this.page(index, offset);
      if (page.data) yield page.data;
      if (page.complete) return;
      const next = page.next ?? offset;
      if (next <= offset) await sleep(pollS * 1000);
      offset = Math.max(offset, next);
    }
  }

  private path(tail = ""): string {
    return `/v1/pipelines/${seg(this.doc.owner)}/${seg(this.doc.pipeline)}/runs/${seg(this.id)}${tail}`;
  }

  private page(index: number, offset: number): Promise<LogPage> {
    return this.c.request<LogPage>("GET", this.path(`/jobs/${index}/logs`), undefined, { offset });
  }

  private jobIndex(job: JobRef): number {
    const keys = this.jobs.map((j) => j.key);
    if (typeof job === "number") {
      if (!Number.isInteger(job) || job < 0 || job >= keys.length) {
        throw new Error(`run ${this.id} has ${keys.length} jobs, no job ${job}`);
      }
      return job;
    }
    const i = keys.indexOf(job);
    if (i < 0) throw new Error(`run ${this.id} has no job ${JSON.stringify(job)}; its jobs are ${JSON.stringify(keys)}`);
    return i;
  }
}

/** The server answers errors as `{"error": …}` or plain text; take either. */
/** The error of a non-2xx answer: `{code, message|error, hint?}`, `{error}`, or plain text. */
function apiError(status: number, raw: string): ApiError {
  const text = raw.trim();
  try {
    const p = JSON.parse(text);
    if (p && typeof p === "object" && ("error" in p || "code" in p || "message" in p)) {
      const code = typeof p.code === "string" ? p.code : undefined;
      const hint = typeof p.hint === "string" ? p.hint : code ? ERROR_HINTS[code as ErrorCode] : undefined;
      return new ApiError(status, String(p.message ?? p.error ?? code), code, hint);
    }
  } catch {
    // plain text
  }
  return new ApiError(status, text || "request failed");
}
