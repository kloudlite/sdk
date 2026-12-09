// Kloudlite SDK for Java — one file, no dependencies (java.net.http). Needs Java 11 or later.
//
// Auth is a Bearer token (a CLI token). Every module hangs off the one client:
//
//   Kloudlite kl = new Kloudlite();   // import io.kloudlite.Kloudlite; the login of `kode`; see "Discovery" below
//   String workspaces = kl.workspaces().list(null);
//
// Discovery: the API origin and the token each come from the first source that has one:
// 1. Options.baseUrl() / Options.token(); 2. the environment KODE_URL / KODE_TOKEN (KLOUDLITE_URL /
// KLOUDLITE_TOKEN still work); 3. "api" / "token" in the `kode` login, config.json in KODE_CONFIG_DIR
// (KLOUDLITE_CONFIG_DIR still works), else $XDG_CONFIG_HOME/kode, else ~/.config/kode. "/v1" is added
// to the origin. With no token, or an expired login, the constructor throws IllegalStateException
// carrying the sentence "no Kode login: pass token(), set KODE_TOKEN, or run kode login".
//
// Java has no named arguments, so no call ever takes two inputs by position unless both are
// plain names (get("acme/dev"), connect("dev", "shop")): every other method takes ONE params
// object — a nested class named <Verb><Noun> with a fluent setter per field. A missing
// required field is an IllegalArgumentException("<field> is required") before anything is sent.
//
// Methods return the raw JSON body as a String; bring your own JSON mapper. The two
// exceptions are capsules() and pipelines().run/runs/getRun, which hand back live handles
// (CapsuleHandle, Run) — each still exposes its raw JSON.

package io.kloudlite;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.NoSuchElementException;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

public class Kloudlite {
    public static final String VERSION = "0.9.0";
    static final String NO_LOGIN = "no Kode login: pass token(), set KODE_TOKEN, or run kode login";
    static final String EXPIRED = "the Kode login has expired: run kode login";
    /** The CLI moved its api here; a saved login against the old host is read as the new one (kode config.rs MOVED). */
    private static final Map<String, String> MOVED_API = Map.of("https://dev.kloudlite.io", "https://dev.kodespace.io");
    private static final long FILES_PUT_MAX = 64L * 1024 * 1024; // one PUT body at most; a larger file goes up in chunks
    private static final int FILES_CHUNK = 16 * 1024 * 1024;

    static {
        String v = System.getProperty("java.specification.version", "0");
        if (v.startsWith("1.") || Integer.parseInt(v) < 11) {
            throw new IllegalStateException("Kloudlite.java needs Java 11 or later, found " + v);
        }
    }

    /**
     * A non-2xx answer: {@code status} is the HTTP code, {@code message} the server's text;
     * {@code code} and {@code hint} are set when the server answered {@code {code, message, hint?}}
     * (the hint falls back to {@link #ERROR_HINTS}). Both are null otherwise.
     */
    public static class ApiException extends IOException {
        public final int status;
        public final String message;
        public final String code;
        public final String hint;

        public ApiException(int status, String message) {
            this(status, message, null, null);
        }

        public ApiException(int status, String message, String code, String hint) {
            super(status + ": " + message + (code == null ? "" : " [" + code + "]"));
            this.status = status;
            this.message = message;
            this.code = code;
            this.hint = hint;
        }
    }

    /** What to do about each code of a tool box or browser sandbox, when the server sends no {@code hint}. */
    public static final Map<String, String> ERROR_HINTS = Map.ofEntries(
        Map.entry("STOPPED", "start the box, then repeat the action; nothing starts one implicitly"),
        Map.entry("RUNNING_LIMIT", "stop another running box first, or create this one with running: false"),
        Map.entry("NO_CAPACITY", "no capacity right now; retry in a little while"),
        Map.entry("QUEUE_FULL", "the box has 16 actions waiting; wait for some to finish, then retry"),
        Map.entry("HUMAN_IN_CONTROL", "a person holds control; wait until they hand back, then retry (read-only actions still run)"),
        Map.entry("NOT_CONTROLLER", "another agent controls this box; ask its owner to hand it off (handoff), or open a view door"),
        Map.entry("VIEW_ONLY", "a view door cannot write; open a control door"),
        Map.entry("BAD_INPUT", "check the input against the action's schema (describe, or kinds)"),
        Map.entry("NO_SUCH_ACTION", "list the kind's actions with describe or kinds"),
        Map.entry("ACTION_TIMEOUT", "the action ran past its timeout; split the work into smaller actions"),
        Map.entry("ENGINE_RESTARTED", "the engine died and was restarted with the scene replayed; retry the action"),
        Map.entry("TOO_LARGE", "ask for less: read with offset and length, or write a smaller file"),
        Map.entry("BAD_PATH", "use a relative path under files/ with one of the kind's extensions, no .. and no symlink out"),
        Map.entry("ENGINE_ERROR", "the engine refused the input; fix it from the message (nothing was journaled)"),
        Map.entry("JOURNAL_FULL", "the engine journal is full: tx reset, then rebuild the scene from a script in files/"),
        Map.entry("ENGINE_MISMATCH", "the box's engine would not start or lacks a tool; upgrade the box"),
        Map.entry("KIND_MISMATCH", "the box's disk was made for another kind version; upgrade the box"),
        Map.entry("AMBIGUOUS", "add nth (0-based) or exact: true, or use a ref from a snapshot"),
        Map.entry("DIALOG_OPEN", "answer it with dialog (accept true or false, promptText for a prompt), then retry"),
        Map.entry("HUMAN_NEEDED", "call askHuman with a reason and wait until the person hands back; never try to solve or get around it"));

    /** How to reach the API; every field is optional and falls back as the header's "Discovery" says. */
    public static final class Options {
        private String baseUrl, token;

        public Options baseUrl(String v) { baseUrl = v; return this; }
        public Options token(String v) { token = v; return this; }
    }

    private final String baseUrl;
    private final String token;
    private final HttpClient http;
    private final Workspaces workspaces = new Workspaces();
    private final Environments environments = new Environments();
    private final Netgroups netgroups = new Netgroups();
    private final Volumes volumes = new Volumes();
    private final Secrets secrets = new Secrets();
    private final Connectors connectors = new Connectors();
    private final Capsules capsules = new Capsules();
    private final Pipelines pipelines = new Pipelines();
    private final Boxes boxes = new Boxes();
    private final McpServers mcpServers = new McpServers();
    private final BrowserSandboxes browserSandboxes = new BrowserSandboxes();
    private final ToolBoxes toolBoxes = new ToolBoxes();

    /** The login of {@code kode}: argument-free discovery. */
    public Kloudlite() {
        this(new Options());
    }

    public Kloudlite(Options opts) {
        this(opts, System::getenv, System.getProperty("user.home"));
    }

    /** {@code env} and {@code home} are parameters so a test can point discovery at a scratch folder. */
    Kloudlite(Options opts, java.util.function.UnaryOperator<String> env, String home) {
        String url = blankToNull(opts.baseUrl), tok = blankToNull(opts.token);
        if (url == null) url = first(env, "KODE_URL", "KLOUDLITE_URL");
        if (tok == null) tok = first(env, "KODE_TOKEN", "KLOUDLITE_TOKEN");
        boolean expired = false;
        if (url == null || tok == null) {
            Map<String, Object> cfg = login(env, home);
            if (url == null) {
                url = blankToNull(text(cfg.get("api")));
                if (url != null) url = MOVED_API.getOrDefault(url.replaceAll("/+$", ""), url);
            }
            if (tok == null && (tok = blankToNull(text(cfg.get("token")))) != null) {
                String exp = text(cfg.get("expires_at"));
                try {
                    expired = exp != null && !java.time.Instant.parse(exp).isAfter(java.time.Instant.now());
                } catch (java.time.format.DateTimeParseException e) {
                    expired = false;
                }
            }
        }
        if (tok == null) throw new IllegalStateException(NO_LOGIN);
        if (expired) throw new IllegalStateException(EXPIRED);
        if (url == null) {
            throw new IllegalStateException(
                "no Kode API URL: pass baseUrl(), set KODE_URL, or run kode login");
        }
        url = url.replaceAll("/+$", "");
        this.baseUrl = url.endsWith("/v1") ? url.substring(0, url.length() - 3) : url; // paths carry /v1
        this.token = tok;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    }

    private static String blankToNull(String v) {
        return v == null || v.isEmpty() ? null : v;
    }

    private static String first(java.util.function.UnaryOperator<String> env, String... names) {
        for (String n : names) {
            String v = blankToNull(env.apply(n));
            if (v != null) return v;
        }
        return null;
    }

    /**
     * {@code config.json} of the {@code kode} login, from the CLI's folder (bins/kode/src/config.rs):
     * KODE_CONFIG_DIR, else $XDG_CONFIG_HOME/kode, else ~/.config/kode. Empty when absent or unreadable.
     */
    private static Map<String, Object> login(java.util.function.UnaryOperator<String> env, String home) {
        String dir = first(env, "KODE_CONFIG_DIR", "KLOUDLITE_CONFIG_DIR"), xdg = first(env, "XDG_CONFIG_HOME");
        Path p = dir != null ? Path.of(dir) : xdg != null ? Path.of(xdg, "kode") : Path.of(home, ".config", "kode");
        try {
            return JsonReader.parsed(Files.readString(p.resolve("config.json")));
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
    }

    /** Btrfs-backed dev workspaces: {@code /v1/workspaces}. */
    public Workspaces workspaces() {
        return workspaces;
    }

    /** Multi-service environments: {@code /v1/environments}. */
    public Environments environments() {
        return environments;
    }

    /** Netgroups: {@code /v1/netgroups}. */
    public Netgroups netgroups() {
        return netgroups;
    }

    /** An owner's named secrets: {@code /v1/secrets}. */
    public Secrets secrets() {
        return secrets;
    }

    /** The volumes behind workspaces and environments: {@code /v1/volumes}. */
    public Volumes volumes() {
        return volumes;
    }

    /** The provider accounts linked to an owner: {@code /v1/connectors}. */
    public Connectors connectors() {
        return connectors;
    }

    /** Disposable capsules that run one command: {@code /v1/capsules}. */
    public Capsules capsules() {
        return capsules;
    }

    /** Pipelines and their runs: {@code /v1/pipelines}. */
    public Pipelines pipelines() {
        return pipelines;
    }

    /** Boxes of files that can run JavaScript cells: {@code /v1/boxes}. */
    public Boxes boxes() {
        return boxes;
    }

    /** MCP servers that boxes attach: {@code /v1/mcp-servers}. */
    public McpServers mcpServers() {
        return mcpServers;
    }

    /** Cloud browsers that keep their state: {@code /v1/browser-sandboxes}. */
    public BrowserSandboxes browserSandboxes() {
        return browserSandboxes;
    }

    /** Engines of a kind (phase 1: {@code forma}, 3D modeling) in a VM of their own: {@code /v1/tool-boxes}. */
    public ToolBoxes toolBoxes() {
        return toolBoxes;
    }

    /** The caller's own ceiling and what is against it. */
    public String quota() throws IOException, InterruptedException {
        return quota(null);
    }

    /** The ceiling and what is against it; a null owner means the caller's own. */
    public String quota(String owner) throws IOException, InterruptedException {
        return api("GET", owner == null ? "/v1/quota" : "/v1/quota?owner=" + seg(owner), null);
    }

    /**
     * The low-level escape hatch: one HTTP round trip with any body or query. Returns the
     * answer's raw JSON body, and throws {@link ApiException} on any non-2xx status.
     */
    public static final class RawRequest {
        private String method, path, body;
        private final List<String> query = new ArrayList<>();

        public RawRequest method(String v) { method = v; return this; }
        public RawRequest path(String v) { path = v; return this; }
        /** The raw JSON body; null sends none. */
        public RawRequest body(String v) { body = v; return this; }
        /** One query parameter, appended in call order; a null value drops it. */
        public RawRequest query(String key, String value) { query.add(key); query.add(value); return this; }

        private String target() {
            return need(path, "path") + Kloudlite.query(query.toArray(new String[0]));
        }
    }

    /** A bodiless round trip — method and path are the one positional pair, being HTTP's own. */
    public String request(String method, String path) throws IOException, InterruptedException {
        return api(method, path, null);
    }

    public String request(RawRequest r) throws IOException, InterruptedException {
        return api(need(r.method, "method"), r.target(), r.body);
    }

    private String api(String method, String path, String jsonBody) throws IOException, InterruptedException {
        return exchange(method, path, jsonBody, "application/json", Duration.ofSeconds(30)).body();
    }

    /** One round trip; {@code timeout} null means none (a followed log). */
    private HttpResponse<String> exchange(String method, String path, String jsonBody, String accept,
            Duration timeout) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + path))
            .header("User-Agent", "kloudlite-sdk-java/" + VERSION)
            .header("Accept", accept)
            .method(method, jsonBody == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(jsonBody));
        if (timeout != null) b.timeout(timeout);
        if (jsonBody != null) b.header("Content-Type", "application/json");
        b.header("Authorization", "Bearer " + token);
        HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() > 299) {
            throw apiError(resp.statusCode(), resp.body());
        }
        return resp;
    }

    /**
     * Btrfs-backed dev workspaces, over {@code /v1/workspaces}. A workspace is named by ONE
     * string — {@code "name"} for the caller's own, {@code "team/name"} for a team's — or by its
     * id; pushes cut snapshots, kept on the workspace's VOLUME — see {@link Volumes} for
     * history, restore targets and deletion.
     */
    public class Workspaces {
        /** {@code workspace} ("name" or "team/name") is split into the body's {@code name} and {@code team}. 202. */
        public String create(CreateWorkspace p) throws IOException, InterruptedException {
            String[] on = owned(need(p.workspace, "workspace"));
            return api("POST", "/v1/workspaces", new Json()
                .str("name", on[1])
                .num("quota_gb", need(p.quotaGb, "quotaGb"))
                .str("team", on[0])
                .str("image", p.image)
                .raw("packages", p.packages == null ? null : strings(p.packages))
                .num("ttl_secs", p.ttlSecs)
                .raw("env", p.env == null ? null : stringMap(p.env))
                .toString());
        }

        /** Replace the whole env (literals or {@code "${{ secrets.NAME }}"}); takes effect on the next start. */
        public String setEnv(String workspace, Map<String, String> env) throws IOException, InterruptedException {
            return setEnv(workspace, env, null);
        }

        /** As {@link #setEnv(String, Map)}; {@code restartOnEnvChange} true also restarts a running workspace. */
        public String setEnv(String workspace, Map<String, String> env, Boolean restartOnEnvChange)
                throws IOException, InterruptedException {
            return api("PUT", path(need(workspace, "workspace"), "/env"), new Json()
                .raw("env", stringMap(need(env, "env")))
                .bool("restartOnEnvChange", restartOnEnvChange).toString());
        }

        /** Seconds unused before the workspace is deleted (600..=2592000); {@code null} clears it. Not for a capsule or a bench. */
        public String setTtl(String workspace, Long ttlSecs) throws IOException, InterruptedException {
            return api("PUT", path(need(workspace, "workspace"), "/ttl"), "{\"ttl_secs\":" + ttlSecs + "}");
        }

        /** The caller's workspaces; a non-null team scopes to their workspaces in that team. */
        public String list(String team) throws IOException, InterruptedException {
            return api("GET", team == null ? "/v1/workspaces" : "/v1/workspaces?team=" + seg(team), null);
        }

        public String get(String workspace) throws IOException, InterruptedException {
            return api("GET", path(workspace, ""), null);
        }

        /** Runs the worktree finalizer: the volume survives while a pushed snapshot references it. */
        public String delete(String workspace) throws IOException, InterruptedException {
            return api("DELETE", path(workspace, ""), null);
        }

        public String start(String workspace) throws IOException, InterruptedException {
            return api("POST", path(workspace, "/start"), null);
        }

        /** A stop cuts a sync point and tears the workspace down — seconds, never waiting on a replica. */
        public String stop(String workspace) throws IOException, InterruptedException {
            return api("POST", path(workspace, "/stop"), null);
        }

        /** Restart a running workspace so it gets the current env (202); 409 when not running. */
        public String restart(String workspace) throws IOException, InterruptedException {
            return api("POST", path(workspace, "/restart"), null);
        }

        /**
         * Push a SNAPSHOT of the working copy — the one durable, restorable state, a storage
         * commit of the volume (202). {@code volume} names the volume and is required on its first
         * push; {@code description}, {@code labels} and {@code tag} are as in
         * {@link TakeWorkspaceSnapshot}.
         */
        public String takeSnapshot(TakeWorkspaceSnapshot p) throws IOException, InterruptedException {
            return api("POST", path(need(p.workspace, "workspace"), "/snapshots"), snapshotBody(
                p.message, p.volume, p.description, p.labels, p.tag, p.ttlSecs, p.never));
        }

        /** The old name of {@link #takeSnapshot}. */
        public String push(TakeWorkspaceSnapshot p) throws IOException, InterruptedException {
            return takeSnapshot(p);
        }

        /**
         * A new workspace {@code to} from this one's state, cut at the moment of the request; the
         * answer's {@code based_on} names exactly what it grafted onto.
         */
        public String clone(CloneWorkspace p) throws IOException, InterruptedException {
            String ws = need(p.workspace, "workspace");
            return api("POST", path(ws, "/clone"), obj("name", need(p.to, "to"), "task", p.task));
        }

        /**
         * A new workspace {@code to} grafted onto a PUSHED snapshot (a volume name — its
         * snapshot tagged {@code base}, else its newest — {@code name@N},
         * {@code name@<tag>} or a snapshot id) — also one whose workspace is long gone. {@code team} (or
         * {@code to} as "team/name") is required for a team's volume. Unset overrides mean
         * "whatever the snapshot froze".
         */
        public String restore(RestoreWorkspace p) throws IOException, InterruptedException {
            String snapshot = need(p.snapshot, "snapshot");
            String[] on = owned(need(p.to, "to"));
            return api("POST", "/v1/workspaces/restore", new Json()
                .str("name", on[1])
                .str("snapshot_id", snapshot)
                .str("team", p.team != null ? p.team : on[0])
                .str("image", p.image)
                .raw("packages", p.packages == null ? null : strings(p.packages))
                .num("quota_gb", p.quotaGb)
                .toString());
        }

        /** Replace the package list; pinned entries are locked before anything is written. */
        public String setPackages(SetPackages p) throws IOException, InterruptedException {
            String ws = need(p.workspace, "workspace");
            return api("PATCH", path(ws, ""), "{\"packages\":" + strings(need(p.packages, "packages")) + "}");
        }

        /** Re-resolve every pinned package — the only call that moves existing locks. */
        public String updatePackages(String workspace) throws IOException, InterruptedException {
            return api("POST", path(workspace, "/packages/update"), null);
        }

        /** The workspace's tool-server address and token — answered to the owner alone. */
        public String tools(String workspace) throws IOException, InterruptedException {
            return api("GET", path(workspace, "/tools"), null);
        }

        /**
         * An {@link Ide} bound to this workspace's tool server. The address is a private IP:
         * reachable from inside Kloudlite (a bench); from a laptop, tunnel with
         * {@code kl-connect ws ide} and use
         * {@code new Ide(new IdeOptions().url("http://127.0.0.1:7788").token(token))}.
         */
        public Ide ide(String workspace) throws IOException, InterruptedException {
            String doc = tools(workspace);
            String address = field(doc, "address");
            if (address == null) {
                throw new ApiException(502, "the tools answer named no address");
            }
            return new Ide(new IdeOptions().url("http://" + address).token(field(doc, "token")));
        }

        private String path(String workspace, String tail) {
            return at("/v1/workspaces/", workspace, tail);
        }
    }

    // ── workspace params ───────────────────────────────────────────────────

    /** {@link Workspaces#create}: {@code workspace} and {@code quotaGb} are required. */
    public static final class CreateWorkspace {
        private String workspace, image;
        private Long quotaGb, ttlSecs;
        private List<String> packages;
        private Map<String, String> env;

        public CreateWorkspace workspace(String v) { workspace = v; return this; }
        public CreateWorkspace quotaGb(long v) { quotaGb = v; return this; }
        public CreateWorkspace image(String v) { image = v; return this; }
        /** nixpkgs attributes, optionally pinned ({@code attr@version}). */
        public CreateWorkspace packages(String... v) { packages = Arrays.asList(v); return this; }
        /** Seconds unused (600..=2592000) before the workspace is deleted; unset, never. */
        public CreateWorkspace ttlSecs(long v) { ttlSecs = v; return this; }
        /** Variable to a literal value or a {@code "${{ secrets.NAME }}"} reference to the owner's secrets. */
        public CreateWorkspace env(Map<String, String> v) { env = v; return this; }
    }

    /**
     * {@link Workspaces#takeSnapshot}: {@code ttlSecs} (3600..=31536000) or {@code never(true)} set
     * the expiry. {@code description} and {@code labels} describe the volume (a given one replaces
     * the stored one). {@code tag} puts that tag on the new snapshot, moving it from
     * wherever it was; unset, the snapshot is untagged (a volume's first is tagged {@code base}).
     * The answer carries {@code tag}.
     */
    public static final class TakeWorkspaceSnapshot {
        private String workspace, message, volume, description, tag;
        private List<String> labels;
        private Long ttlSecs;
        private Boolean never;

        public TakeWorkspaceSnapshot workspace(String v) { workspace = v; return this; }
        public TakeWorkspaceSnapshot message(String v) { message = v; return this; }
        public TakeWorkspaceSnapshot volume(String v) { volume = v; return this; }
        public TakeWorkspaceSnapshot description(String v) { description = v; return this; }
        public TakeWorkspaceSnapshot labels(String... v) { labels = Arrays.asList(v); return this; }
        public TakeWorkspaceSnapshot tag(String v) { tag = v; return this; }
        public TakeWorkspaceSnapshot ttlSecs(long v) { ttlSecs = v; return this; }
        public TakeWorkspaceSnapshot never(boolean v) { never = v; return this; }
    }

    public static final class CloneWorkspace {
        private String workspace, to, task;

        public CloneWorkspace workspace(String v) { workspace = v; return this; }
        public CloneWorkspace to(String v) { to = v; return this; }
        public CloneWorkspace task(String v) { task = v; return this; }
    }

    /** {@link Workspaces#restore}: {@code snapshot} is sent as {@code snapshot_id}, {@code to} as {@code name} (and {@code team}). */
    public static final class RestoreWorkspace {
        private String snapshot, to, team, image;
        private List<String> packages;
        private Long quotaGb;

        public RestoreWorkspace snapshot(String v) { snapshot = v; return this; }
        public RestoreWorkspace to(String v) { to = v; return this; }
        public RestoreWorkspace team(String v) { team = v; return this; }
        public RestoreWorkspace image(String v) { image = v; return this; }
        public RestoreWorkspace packages(String... v) { packages = Arrays.asList(v); return this; }
        public RestoreWorkspace quotaGb(long v) { quotaGb = v; return this; }
    }

    /** {@link Workspaces#setPackages}: the WHOLE new list; {@code packages()} with none clears it. */
    public static final class SetPackages {
        private String workspace;
        private List<String> packages;

        public SetPackages workspace(String v) { workspace = v; return this; }
        public SetPackages packages(String... v) { packages = Arrays.asList(v); return this; }
    }

    /** Where a tool server lives: {@code url} is required, {@code token} null means none. */
    public static final class IdeOptions {
        private String url, token;

        public IdeOptions url(String v) { url = v; return this; }
        public IdeOptions token(String v) { token = v; return this; }
    }

    /**
     * A workspace's tool server ({@code kl ide serve}): the full tool set over plain HTTP —
     * {@link #list} answers every tool with its JSON schema (the authority on arguments) and
     * {@link #call} runs one with a raw JSON args object; the typed methods cover every tool,
     * and an unset optional means "the tool's own default".
     */
    public static class Ide {
        private final String url;
        private final String token; // null = none
        private Duration timeout = Duration.ofSeconds(630);
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

        public Ide(IdeOptions opts) {
            this.url = need(opts.url, "url").replaceAll("/+$", "");
            this.token = opts.token;
        }

        /** Every tool, with its JSON schema. */
        public String list() throws IOException, InterruptedException {
            return send("GET", "/tools", null);
        }

        /** Run one tool by name; {@code argsJson} is the JSON object its schema names. */
        public String call(String tool, String argsJson) throws IOException, InterruptedException {
            return send("POST", "/tools/" + seg(tool), argsJson == null ? "{}" : argsJson);
        }

        // ── files ─────────────────────────────────────────────────────────

        /** One file, the whole of it. */
        public String read(String path) throws IOException, InterruptedException {
            return call("read", obj("path", path));
        }

        public String read(ReadFiles p) throws IOException, InterruptedException {
            return call("read", new Json().str("path", p.path)
                .raw("paths", p.paths == null ? null : strings(p.paths))
                .num("offset", p.offset).num("limit", p.limit).toString());
        }

        public String write(WriteFile p) throws IOException, InterruptedException {
            return call("write", obj("path", need(p.path, "path"), "content", need(p.content, "content")));
        }

        /** All or nothing across the whole call: {@code path} + {@code edits}, or {@code files}. */
        public String edit(EditFiles p) throws IOException, InterruptedException {
            return call("edit", new Json().str("path", p.path).raw("edits", p.edits).raw("files", p.files).toString());
        }

        /** Apply a unified diff; it never applies in part. An unset cwd means the working directory. */
        public String patch(ApplyPatch p) throws IOException, InterruptedException {
            return call("patch", obj("diff", need(p.diff, "diff"), "cwd", p.cwd));
        }

        public String glob(GlobFiles p) throws IOException, InterruptedException {
            return call("glob", obj("pattern", need(p.pattern, "pattern"), "cwd", p.cwd));
        }

        public String grep(GrepFiles p) throws IOException, InterruptedException {
            return call("grep", new Json().str("pattern", need(p.pattern, "pattern")).str("cwd", p.cwd)
                .str("glob", p.glob).str("mode", p.mode).num("context", p.context)
                .bool("ignore_case", p.ignoreCase).num("max", p.max).toString());
        }

        // ── commands and processes ────────────────────────────────────────

        /** Run a shell command and wait. */
        public String exec(String cmd) throws IOException, InterruptedException {
            return call("exec", obj("cmd", cmd));
        }

        /** {@code background(true)} answers {@code {id}} and the command becomes a process. */
        public String exec(ExecCommand p) throws IOException, InterruptedException {
            return call("exec", new Json().raw("cmd", need(p.cmd, "cmd")).str("cwd", p.cwd)
                .raw("env", p.env == null ? null : stringMap(p.env)).num("timeout_ms", p.timeoutMs)
                .num("head", p.head).num("tail", p.tail).bool("quiet", p.quiet).bool("background", p.background != null ? p.background : p.detach)
                .toString());
        }

        public String processList() throws IOException, InterruptedException {
            return call("process_list", "{}");
        }

        public String processOutput(GetProcessOutput p) throws IOException, InterruptedException {
            return call("process_output", new Json().str("id", need(p.process, "process"))
                .num("since", p.since).num("since_err", p.sinceErr).toString());
        }

        public String processWrite(WriteProcess p) throws IOException, InterruptedException {
            return call("process_write", obj("id", need(p.process, "process"), "data", need(p.data, "data")));
        }

        /** {@code signal} is TERM (the tool's default) or KILL; it reaches the process group. */
        public String processKill(KillProcess p) throws IOException, InterruptedException {
            return call("process_kill", obj("id", need(p.process, "process"), "signal", p.signal));
        }

        // ── watches ───────────────────────────────────────────────────────

        public String watch(StartWatch p) throws IOException, InterruptedException {
            return call("watch", new Json().raw("paths", p.paths == null ? null : strings(p.paths))
                .raw("cmd", p.cmd).str("pattern", p.pattern).bool("once", p.once).toString());
        }

        public String watchPoll(PollWatch p) throws IOException, InterruptedException {
            return call("watch_poll", new Json().str("id", need(p.watch, "watch")).num("since", p.since).toString());
        }

        public String watchStop(String watch) throws IOException, InterruptedException {
            return call("watch_stop", obj("id", watch));
        }

        // ── containers (the hidden per-owner builder) ─────────────────────

        public String containerBuild(BuildContainer p) throws IOException, InterruptedException {
            return call("container_build", new Json().raw("tags", strings(need(p.tags, "tags")))
                .str("context", p.context).str("file", p.file)
                .raw("build_args", p.buildArgs == null ? null : strings(p.buildArgs))
                .str("platform", p.platform).bool("no_cache", p.noCache).num("timeout_ms", p.timeoutMs)
                .num("head", p.head).num("tail", p.tail).toString());
        }

        /** Copy an image the registry already holds to more tags — there is no local store. */
        public String containerPush(PushContainer p) throws IOException, InterruptedException {
            return call("container_push", new Json().str("src", need(p.src, "src"))
                .raw("dst", strings(need(p.dst, "dst"))).toString());
        }

        private String send(String method, String path, String jsonBody)
                throws IOException, InterruptedException {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url + path))
                // exec may legitimately run for ten minutes; the request outlasts it.
                .timeout(timeout)
                .header("User-Agent", "kloudlite-sdk-java/" + VERSION)
                .header("Accept", "application/json")
                .method(method, jsonBody == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(jsonBody));
            if (jsonBody != null) b.header("Content-Type", "application/json");
            if (token != null) b.header("Authorization", "Bearer " + token);
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() > 299) {
                throw apiError(resp.statusCode(), resp.body());
            }
            return resp.body();
        }
    }

    // ── tool server params (a process or watch is sent as the wire field `id`) ──

    public static final class ReadFiles {
        private String path;
        private List<String> paths;
        private Long offset, limit;

        public ReadFiles path(String v) { path = v; return this; }
        public ReadFiles paths(String... v) { paths = Arrays.asList(v); return this; }
        public ReadFiles offset(long v) { offset = v; return this; }
        public ReadFiles limit(long v) { limit = v; return this; }
    }

    public static final class WriteFile {
        private String path, content;

        public WriteFile path(String v) { path = v; return this; }
        public WriteFile content(String v) { content = v; return this; }
    }

    /** {@code edits} and {@code files} are raw JSON arrays, as the tool's schema shapes them. */
    public static final class EditFiles {
        private String path, edits, files;

        public EditFiles path(String v) { path = v; return this; }
        public EditFiles edits(String editsJson) { edits = editsJson; return this; }
        public EditFiles files(String filesJson) { files = filesJson; return this; }
    }

    public static final class ApplyPatch {
        private String diff, cwd;

        public ApplyPatch diff(String v) { diff = v; return this; }
        public ApplyPatch cwd(String v) { cwd = v; return this; }
    }

    public static final class GlobFiles {
        private String pattern, cwd;

        public GlobFiles pattern(String v) { pattern = v; return this; }
        public GlobFiles cwd(String v) { cwd = v; return this; }
    }

    public static final class GrepFiles {
        private String pattern, cwd, glob, mode;
        private Long context, max;
        private Boolean ignoreCase;

        public GrepFiles pattern(String v) { pattern = v; return this; }
        public GrepFiles cwd(String v) { cwd = v; return this; }
        public GrepFiles glob(String v) { glob = v; return this; }
        /** content, files or count. */
        public GrepFiles mode(String v) { mode = v; return this; }
        public GrepFiles context(long v) { context = v; return this; }
        public GrepFiles ignoreCase(boolean v) { ignoreCase = v; return this; }
        public GrepFiles max(long v) { max = v; return this; }
    }

    /** {@code cmd} is a shell string or an argv list — the tool takes either. */
    public static final class ExecCommand {
        private String cmd, cwd; // cmd held as JSON: a string or an array
        private Map<String, String> env;
        private Long timeoutMs, head, tail;
        private Boolean quiet, background, detach;

        public ExecCommand cmd(String shell) { cmd = shell == null ? null : quote(shell); return this; }
        public ExecCommand cmd(List<String> argv) { cmd = argv == null ? null : strings(argv); return this; }
        public ExecCommand cwd(String v) { cwd = v; return this; }
        public ExecCommand env(Map<String, String> v) { env = v; return this; }
        public ExecCommand timeoutMs(long v) { timeoutMs = v; return this; }
        public ExecCommand head(long v) { head = v; return this; }
        public ExecCommand tail(long v) { tail = v; return this; }
        public ExecCommand quiet(boolean v) { quiet = v; return this; }
        public ExecCommand background(boolean v) { background = v; return this; }
        /** @deprecated use {@link #background(boolean)}; sent as {@code background}. */
        @Deprecated public ExecCommand detach(boolean v) { detach = v; return this; }
    }

    /** {@code since}/{@code sinceErr} are byte offsets into stdout/stderr; pass back {@code next}/{@code next_err}. */
    public static final class GetProcessOutput {
        private String process;
        private Long since, sinceErr;

        public GetProcessOutput process(String v) { process = v; return this; }
        public GetProcessOutput since(long v) { since = v; return this; }
        public GetProcessOutput sinceErr(long v) { sinceErr = v; return this; }
    }

    public static final class WriteProcess {
        private String process, data;

        public WriteProcess process(String v) { process = v; return this; }
        public WriteProcess data(String v) { data = v; return this; }
    }

    public static final class KillProcess {
        private String process, signal;

        public KillProcess process(String v) { process = v; return this; }
        public KillProcess signal(String v) { signal = v; return this; }
    }

    /** Watch {@code paths}, or a {@code cmd}'s output for {@code pattern}; {@code once} ends at the first hit. */
    public static final class StartWatch {
        private List<String> paths;
        private String cmd, pattern; // cmd held as JSON: a string or an array
        private Boolean once;

        public StartWatch paths(String... v) { paths = Arrays.asList(v); return this; }
        public StartWatch cmd(String shell) { cmd = shell == null ? null : quote(shell); return this; }
        public StartWatch cmd(List<String> argv) { cmd = argv == null ? null : strings(argv); return this; }
        public StartWatch pattern(String v) { pattern = v; return this; }
        public StartWatch once(boolean v) { once = v; return this; }
    }

    public static final class PollWatch {
        private String watch;
        private Long since;

        public PollWatch watch(String v) { watch = v; return this; }
        public PollWatch since(long v) { since = v; return this; }
    }

    /** Each of {@code tags} is {@code name[:tag]}; {@code buildArgs} are {@code KEY=VALUE}. */
    public static final class BuildContainer {
        private List<String> tags, buildArgs;
        private String context, file, platform;
        private Boolean noCache;
        private Long timeoutMs, head, tail;

        public BuildContainer tags(String... v) { tags = Arrays.asList(v); return this; }
        public BuildContainer context(String v) { context = v; return this; }
        public BuildContainer file(String v) { file = v; return this; }
        public BuildContainer buildArgs(String... v) { buildArgs = Arrays.asList(v); return this; }
        public BuildContainer platform(String v) { platform = v; return this; }
        public BuildContainer noCache(boolean v) { noCache = v; return this; }
        public BuildContainer timeoutMs(long v) { timeoutMs = v; return this; }
        public BuildContainer head(long v) { head = v; return this; }
        public BuildContainer tail(long v) { tail = v; return this; }
    }

    public static final class PushContainer {
        private String src;
        private List<String> dst;

        public PushContainer src(String v) { src = v; return this; }
        public PushContainer dst(String... v) { dst = Arrays.asList(v); return this; }
    }

    /**
     * One container of an environment, built fluently and rendered with every field the server
     * requires: {@code new Service().name("db").image("postgres:16").port(5432)
     * .env("POSTGRES_PASSWORD", "dev").mount("pgdata", "/var/lib/postgresql/data")}. A mount's
     * folder is a folder of the environment's own disk.
     */
    public static class Service {
        private String name;
        private String image;
        private final List<String> ports = new ArrayList<>();
        private final List<String> env = new ArrayList<>();
        private final List<String> command = new ArrayList<>();
        private final List<String> mounts = new ArrayList<>();

        public Service name(String v) {
            name = v;
            return this;
        }

        public Service image(String v) {
            image = v;
            return this;
        }

        public Service port(int port) {
            ports.add(Integer.toString(port));
            return this;
        }

        public Service env(String key, String value) {
            env.add(quote(key) + ":" + quote(value));
            return this;
        }

        public Service command(String... argv) {
            for (String a : argv) command.add(quote(a));
            return this;
        }

        public Service mount(String folder, String path) {
            mounts.add(obj("folder", folder, "path", path));
            return this;
        }

        String toJson() {
            return "{\"name\":" + quote(need(name, "name")) + ",\"image\":" + quote(need(image, "image"))
                + ",\"ports\":[" + String.join(",", ports) + "]"
                + ",\"env\":{" + String.join(",", env) + "}"
                + ",\"command\":[" + String.join(",", command) + "]"
                + ",\"mounts\":[" + String.join(",", mounts) + "]}";
        }
    }

    /**
     * Multi-service environments, over {@code /v1/environments}: a set of containers sharing one
     * disk. An environment is named by ONE string — {@code "name"} for the caller's own,
     * {@code "team/name"} for a team's — or by its id ({@code env-…}).
     */
    public class Environments {
        /**
         * An unset {@code quotaGb} means the default. {@code snapshot} grows it from a pushed
         * snapshot — also one of a deleted environment — and then no {@code services} means the
         * ones that snapshot froze.
         */
        public String create(CreateEnvironment p) throws IOException, InterruptedException {
            return api("POST", "/v1/environments",
                body(need(p.environment, "environment"), p.quotaGb, p.snapshot, p.services, p.ttlSecs));
        }

        /** The caller's environments and their teams'; a non-null owner narrows to one handle or team. */
        public String list(String owner) throws IOException, InterruptedException {
            return api("GET", owner == null ? "/v1/environments" : "/v1/environments?owner=" + seg(owner), null);
        }

        public String get(String environment) throws IOException, InterruptedException {
            return api("GET", path(environment, ""), null);
        }

        /** Replace the WHOLE service list. A removed service keeps its folders, so re-adding finds its data. */
        public String setServices(SetServices p) throws IOException, InterruptedException {
            String env = need(p.environment, "environment");
            return api("PATCH", path(env, ""), new Json()
                .raw("services", array(need(p.services, "services")))
                .bool("restartOnEnvChange", p.restartOnEnvChange).toString());
        }

        public String start(String environment) throws IOException, InterruptedException {
            return api("POST", path(environment, "/start"), null);
        }

        public String stop(String environment) throws IOException, InterruptedException {
            return api("POST", path(environment, "/stop"), null);
        }

        /** Restart one service so it gets the current env (202); 409 when the environment is not running. */
        public String restart(String environment, String service) throws IOException, InterruptedException {
            return api("POST", path(need(environment, "environment"),
                "/services/" + seg(need(service, "service")) + "/restart"), null);
        }

        /** Seconds unused before the environment is deleted (600..=2592000); {@code null} clears it. */
        public String setTtl(String environment, Long ttlSecs) throws IOException, InterruptedException {
            return api("PUT", path(need(environment, "environment"), "/ttl"), "{\"ttl_secs\":" + ttlSecs + "}");
        }

        /** The volume survives while a pushed snapshot references it. */
        public String delete(String environment) throws IOException, InterruptedException {
            return api("DELETE", path(environment, ""), null);
        }

        /**
         * Push a SNAPSHOT of every service's data and the service list, a storage commit (202).
         * {@code volume} names the volume and is required on its first push; {@code description},
         * {@code labels} and {@code tag} are as in {@link TakeWorkspaceSnapshot}.
         */
        public String takeSnapshot(TakeEnvironmentSnapshot p) throws IOException, InterruptedException {
            return api("POST", path(need(p.environment, "environment"), "/snapshots"), snapshotBody(
                p.message, p.volume, p.description, p.labels, p.tag, p.ttlSecs, p.never));
        }

        /** The old name of {@link #takeSnapshot}. */
        public String push(TakeEnvironmentSnapshot p) throws IOException, InterruptedException {
            return takeSnapshot(p);
        }

        /**
         * A new environment {@code to} ("name" or "team/name"): a copy of the live disk, or of one
         * of this environment's snapshots when {@code snapshot} is set ({@code services} and
         * {@code quotaGb} apply only then).
         */
        public String clone(CloneEnvironment p) throws IOException, InterruptedException {
            String env = need(p.environment, "environment");
            return api("POST", path(env, "/clone"), body(need(p.to, "to"), p.quotaGb, p.snapshot, p.services, p.ttlSecs));
        }

        /**
         * Put THIS environment back to one of its own snapshots, services and data (202). A
         * persistent service the snapshot lacks is a 409 naming it; list it in {@code discard}
         * to accept losing its data.
         */
        public String restore(RestoreEnvironment p) throws IOException, InterruptedException {
            String env = need(p.environment, "environment"), snapshot = need(p.snapshot, "snapshot");
            return api("POST", path(env, "/restore"),
                new Json().str("snapshot_id", snapshot)
                    .raw("discard", p.discard.isEmpty() ? null : strings(p.discard)).toString());
        }

        private String path(String environment, String tail) {
            return at("/v1/environments/", environment, tail);
        }

        private String body(String env, Long quotaGb, String snapshot, List<Service> services, Long ttlSecs) {
            String[] on = owned(env);
            String b = obj("name", on[1], "owner", on[0], "snapshot_id", snapshot);
            StringBuilder out = new StringBuilder(b.substring(0, b.length() - 1));
            if (quotaGb != null) out.append(",\"quota_gb\":").append(quotaGb);
            if (!services.isEmpty()) out.append(",\"services\":").append(array(services));
            if (ttlSecs != null) out.append(",\"ttl_secs\":").append(ttlSecs);
            return out.append('}').toString();
        }

        private String array(List<Service> services) {
            List<String> parts = new ArrayList<>();
            for (Service sv : services) parts.add(sv.toJson());
            return "[" + String.join(",", parts) + "]";
        }
    }

    // ── environment params ─────────────────────────────────────────────────

    public static final class CreateEnvironment {
        private String environment, snapshot;
        private Long ttlSecs;
        private List<Service> services = List.of();
        private Long quotaGb;

        public CreateEnvironment environment(String v) { environment = v; return this; }
        public CreateEnvironment services(Service... v) { services = Arrays.asList(v); return this; }
        public CreateEnvironment quotaGb(long v) { quotaGb = v; return this; }
        public CreateEnvironment snapshot(String v) { snapshot = v; return this; }
        /** Seconds unused (600..=2592000) before the environment is deleted; unset, never. */
        public CreateEnvironment ttlSecs(long v) { ttlSecs = v; return this; }
    }

    /** {@link Environments#setServices}: {@code services()} with none empties the environment. */
    public static final class SetServices {
        private String environment;
        private List<Service> services;
        private Boolean restartOnEnvChange;

        public SetServices environment(String v) { environment = v; return this; }
        public SetServices services(Service... v) { services = Arrays.asList(v); return this; }
        /** True also restarts a service whose env changed; unset, it is only marked {@code restartRequired}. */
        public SetServices restartOnEnvChange(boolean v) { restartOnEnvChange = v; return this; }
    }

    /** {@link Environments#takeSnapshot}: {@code ttlSecs} (3600..=31536000) or {@code never(true)} set the expiry. */
    public static final class TakeEnvironmentSnapshot {
        private String environment, message, volume, description, tag;
        private List<String> labels;
        private Long ttlSecs;
        private Boolean never;

        public TakeEnvironmentSnapshot environment(String v) { environment = v; return this; }
        public TakeEnvironmentSnapshot message(String v) { message = v; return this; }
        public TakeEnvironmentSnapshot volume(String v) { volume = v; return this; }
        /** As in {@link TakeWorkspaceSnapshot}. */
        public TakeEnvironmentSnapshot description(String v) { description = v; return this; }
        public TakeEnvironmentSnapshot labels(String... v) { labels = Arrays.asList(v); return this; }
        public TakeEnvironmentSnapshot tag(String v) { tag = v; return this; }
        public TakeEnvironmentSnapshot ttlSecs(long v) { ttlSecs = v; return this; }
        public TakeEnvironmentSnapshot never(boolean v) { never = v; return this; }
    }

    public static final class CloneEnvironment {
        private String environment, to, snapshot;
        private List<Service> services = List.of();
        private Long quotaGb, ttlSecs;

        public CloneEnvironment environment(String v) { environment = v; return this; }
        public CloneEnvironment to(String v) { to = v; return this; }
        public CloneEnvironment snapshot(String v) { snapshot = v; return this; }
        public CloneEnvironment services(Service... v) { services = Arrays.asList(v); return this; }
        public CloneEnvironment quotaGb(long v) { quotaGb = v; return this; }
        public CloneEnvironment ttlSecs(long v) { ttlSecs = v; return this; }
    }

    public static final class RestoreEnvironment {
        private String environment, snapshot;
        private List<String> discard = List.of();

        public RestoreEnvironment environment(String v) { environment = v; return this; }
        public RestoreEnvironment snapshot(String v) { snapshot = v; return this; }
        /** Persistent services whose data the caller accepts losing. */
        public RestoreEnvironment discard(String... services) { discard = Arrays.asList(services); return this; }
    }

    /**
     * Netgroups, over {@code /v1/netgroups}: some of YOUR workspaces in one team, joined to one
     * environment, with one idle clock. Many people's netgroups connect to the same environment
     * and collaborate through it; an intercept a netgroup takes is environment-wide, and the
     * netgroup owns it — only it can release it, and a member leaving or the netgroup ending
     * releases it. A netgroup is named like an environment ({@code "name"} or
     * {@code "team/name"}) or by its id; a workspace by its id, name or {@code "team/name"}, sent
     * verbatim.
     */
    public class Netgroups {
        /** {@code environment}, when set, must be the netgroup's team's: an id, a name or "team/name"; without one it connects to nothing until {@link #connect}. */
        public String create(CreateNetgroup p) throws IOException, InterruptedException {
            String[] on = owned(need(p.netgroup, "netgroup"));
            return api("POST", "/v1/netgroups", new Json()
                .str("name", on[1])
                .str("team", on[0])
                .str("environment", p.environment)
                .num("ttl_secs", p.ttlSecs)
                .num("idle_secs", p.idleSecs)
                .toString());
        }

        /** Seconds unused before its members idle-stop (60..=1800); {@code null} follows the region's window again. */
        public String setIdle(String netgroup, Long secs) throws IOException, InterruptedException {
            return api("PUT", path(need(netgroup, "netgroup"), "/idle"), "{\"idle_secs\":" + secs + "}");
        }

        /** Seconds unused before the netgroup is deleted (600..=2592000); {@code null} clears it. */
        public String setTtl(String netgroup, Long ttlSecs) throws IOException, InterruptedException {
            return api("PUT", path(need(netgroup, "netgroup"), "/ttl"), "{\"ttl_secs\":" + ttlSecs + "}");
        }

        public String list(String team) throws IOException, InterruptedException {
            return api("GET", "/v1/netgroups" + query("team", team), null);
        }

        /** The netgroup with its workspaces and the intercepts it holds. */
        public String get(String netgroup) throws IOException, InterruptedException {
            return api("GET", path(netgroup, ""), null);
        }

        /** Releases its intercepts, deletes the workspaces made in it and lets the joined ones go. */
        public String delete(String netgroup) throws IOException, InterruptedException {
            return api("DELETE", path(netgroup, ""), null);
        }

        /**
         * Sets or switches the netgroup's environment (an id, a name or "team/name"); {@code null}
         * clears it. Its intercepts in the old environment are released first.
         */
        public String connect(String netgroup, String environment) throws IOException, InterruptedException {
            return api("PUT", path(need(netgroup, "netgroup"), "/environment"),
                environment == null ? "{\"environment\":null}" : obj("environment", environment));
        }

        /** Stop every workspace in the netgroup (202, {@code {"stopped": [ids]}}). */
        public String stop(String netgroup) throws IOException, InterruptedException {
            return api("POST", path(netgroup, "/stop"), null);
        }

        /** Start the netgroup's environment and every workspace in it. */
        public String start(String netgroup) throws IOException, InterruptedException {
            return api("POST", path(netgroup, "/start"), null);
        }

        /** Create a workspace {@code p.workspace} (a bare name) in the netgroup, in its team (201); it is deleted with the netgroup. */
        public String createWorkspace(String netgroup, CreateMember p) throws IOException, InterruptedException {
            return api("POST", path(need(netgroup, "netgroup"), "/workspaces"), new Json()
                .str("name", need(p.workspace, "workspace"))
                .str("image", p.image)
                .raw("packages", p.packages == null ? null : strings(p.packages))
                .num("ttl_secs", p.ttlSecs)
                .raw("env", p.env == null ? null : stringMap(p.env))
                .num("cpu", p.cpu)
                .num("memory_gb", p.memoryGb)
                .toString());
        }

        /** A standalone workspace of yours (a device one too) joins: it follows the netgroup's idle clock and reaches its environment. */
        public String join(String netgroup, String workspace) throws IOException, InterruptedException {
            return api("POST", path(need(netgroup, "netgroup"), "/workspaces"), obj("workspace", need(workspace, "workspace")));
        }

        /**
         * The workspace leaves and is standalone again, its intercepts released; {@code delete}
         * deletes it instead (a capsule, or a workspace made in the netgroup).
         */
        public String leave(String netgroup, String workspace, boolean delete) throws IOException, InterruptedException {
            String[] on = owned(need(netgroup, "netgroup"));
            return api("DELETE", "/v1/netgroups/" + seg(on[1]) + "/workspaces/" + seg(need(workspace, "workspace"))
                + query("owner", on[0], "delete", delete ? "true" : null), null);
        }

        /**
         * Create a capsule in the netgroup (202), in its team and reaching its environment. Same
         * inputs as {@link Capsules#create} ({@code team} must be the netgroup's).
         */
        public CapsuleHandle createCapsule(String netgroup, CreateCapsule p) throws IOException, InterruptedException {
            String body = p.body();
            return new CapsuleHandle(api("POST", path(need(netgroup, "netgroup"), "/capsules"), body));
        }

        /**
         * Send everything that calls {@code service} in the environment to {@code workspace} (a
         * member). {@code ports} maps a service port to the workspace port answering it.
         */
        public String intercept(InterceptService p) throws IOException, InterruptedException {
            String netgroup = need(p.netgroup, "netgroup");
            String service = need(p.service, "service"), workspace = need(p.workspace, "workspace");
            List<String> pm = new ArrayList<>();
            if (p.ports != null) {
                for (Map.Entry<Integer, Integer> e : p.ports.entrySet()) {
                    pm.add("{\"service\":" + e.getKey() + ",\"workspace\":" + e.getValue() + "}");
                }
            }
            String b = obj("service", service, "workspace", workspace);
            return api("POST", path(netgroup, "/intercepts"),
                b.substring(0, b.length() - 1) + ",\"ports\":[" + String.join(",", pm) + "]}");
        }

        public String release(ReleaseService p) throws IOException, InterruptedException {
            String netgroup = need(p.netgroup, "netgroup");
            return api("DELETE", path(netgroup, "/intercepts/" + seg(need(p.service, "service"))), null);
        }

        private String path(String netgroup, String tail) {
            return at("/v1/netgroups/", netgroup, tail);
        }
    }

    // ── netgroup params ─────────────────────────────────────────────────

    public static final class CreateNetgroup {
        private String netgroup, environment;
        private Long ttlSecs, idleSecs;

        public CreateNetgroup netgroup(String v) { netgroup = v; return this; }
        public CreateNetgroup environment(String v) { environment = v; return this; }
        /** Seconds unused (600..=2592000) before the netgroup is deleted; unset, never. */
        public CreateNetgroup ttlSecs(long v) { ttlSecs = v; return this; }
        /** Seconds unused (60..=1800) before its members idle-stop, in place of the region's window; unset follows the region's. */
        public CreateNetgroup idleSecs(long v) { idleSecs = v; return this; }
    }

    /** A workspace made in a netgroup: a bare name, and the size for the job. */
    public static final class CreateMember {
        private String workspace, image;
        private Long ttlSecs, cpu, memoryGb;
        private List<String> packages;
        private Map<String, String> env;

        public CreateMember workspace(String v) { workspace = v; return this; }
        public CreateMember image(String v) { image = v; return this; }
        /** nixpkgs attributes, optionally pinned ({@code attr@version}). */
        public CreateMember packages(String... v) { packages = Arrays.asList(v); return this; }
        /** Seconds unused (600..=2592000) before the workspace is deleted; unset, never. */
        public CreateMember ttlSecs(long v) { ttlSecs = v; return this; }
        /** Variable name to a literal value or a {@code "${{ secrets.NAME }}"} reference. */
        public CreateMember env(Map<String, String> v) { env = v; return this; }
        /** Cores, 1..=8. */
        public CreateMember cpu(long v) { cpu = v; return this; }
        /** GB of memory, 1..=32. */
        public CreateMember memoryGb(long v) { memoryGb = v; return this; }
    }

    /** {@code ports} keeps the map's own iteration order on the wire — use a LinkedHashMap to fix it. */
    public static final class InterceptService {
        private String netgroup, service, workspace;
        private Map<Integer, Integer> ports;

        public InterceptService netgroup(String v) { netgroup = v; return this; }
        public InterceptService service(String v) { service = v; return this; }
        public InterceptService workspace(String v) { workspace = v; return this; }
        public InterceptService ports(Map<Integer, Integer> v) { ports = v; return this; }
    }

    public static final class ReleaseService {
        private String netgroup, service;

        public ReleaseService netgroup(String v) { netgroup = v; return this; }
        public ReleaseService service(String v) { service = v; return this; }
    }

    // ── agent tools ─────────────────────────────────────────────────────

    /** {@code path} with more query pairs after any {@code ?owner=} that {@link #at} put there. */
    static String withQuery(String path, String... kv) {
        String q = query(kv);
        return q.isEmpty() || !path.contains("?") ? path + q : path + "&" + q.substring(1);
    }

    /** {@code {"from": snapshot}}, the body of every agent-tool restore. */
    static String fromBody(String snapshot) {
        return obj("from", need(snapshot, "snapshot"));
    }

    /** {@code {"box", "snapshot"?}}, the {@code from} of a browser or tool-box create; null when no box. */
    static String fromOf(String box, String snapshot) {
        return box == null ? null : new Json().str("box", box).str("snapshot", snapshot).toString();
    }

    /** A JSON object, or null when it has no field. */
    static String nonEmpty(Json j) {
        String s = j.toString();
        return s.equals("{}") ? null : s;
    }

    /**
     * Boxes, over {@code /v1/boxes}: a folder of files on a volume of its own size cap, with no VM.
     * With its {@code code} capability on it also runs JavaScript cells over the files, and the
     * names a cell saves outlive it. A box is named {@code "name"} (your own), {@code "team/name"}
     * (a team's) or by its id.
     */
    public class Boxes {
        /** 201 with the box. {@code capabilities} ("code") turn on what it does beyond holding files; {@code code} is the JSON settings of {@link #enable}. */
        public String create(CreateBox p) throws IOException, InterruptedException {
            String[] on = owned(need(p.box, "box"));
            return api("POST", "/v1/boxes", new Json()
                .str("name", on[1]).str("team", on[0])
                .num("size_gb", need(p.sizeGb, "sizeGb"))
                .raw("capabilities", p.capabilities == null ? null : strings(p.capabilities))
                .raw("code", p.code)
                .toString());
        }

        /** Your boxes (or {@code team}'s); {@code shared} adds those shared with you. */
        public String list(String team, boolean shared) throws IOException, InterruptedException {
            return api("GET", "/v1/boxes" + query("team", team, "shared", shared ? "1" : null), null);
        }

        public String get(String box) throws IOException, InterruptedException {
            return api("GET", path(box, ""), null);
        }

        /** 202; its files and saved state go with it. */
        public String delete(String box) throws IOException, InterruptedException {
            return api("DELETE", path(box, ""), null);
        }

        /** Grow while the quota has room; a shrink below the bytes it holds is a 409. */
        public String resize(String box, long sizeGb) throws IOException, InterruptedException {
            return api("PUT", path(box, "/size"), "{\"size_gb\":" + sizeGb + "}");
        }

        /** Share it with {@code team}, {@code mode} "read" (null) or "write"; again changes the mode. */
        public String share(String box, String team, String mode) throws IOException, InterruptedException {
            return api("PUT", path(box, "/shares"), obj("team", need(team, "team"), "mode", mode == null ? "read" : mode));
        }

        public String unshare(String box, String team) throws IOException, InterruptedException {
            return api("DELETE", path(box, "/shares"), obj("team", need(team, "team")));
        }

        /** All fourteen capabilities as {@code [{name, on, available, sensitive}]}. */
        public String capabilities(String box) throws IOException, InterruptedException {
            return api("GET", path(box, "/capabilities"), null);
        }

        /**
         * Turn a capability ({@code p.capability}, default "code") on; the settings given replace
         * the kept ones. {@code p.settings} is the capability's own JSON object ({@code mail}:
         * {@code {"name":…,"allow":[…]}}, {@code publish}: {@code {"path":…}}), merged after the
         * {@code code} fields. Unset {@code attachKode} attaches Kode's own tools as "kode".
         */
        public String enable(EnableCapability p) throws IOException, InterruptedException {
            List<String> mcp = new ArrayList<>();
            if (p.mcp != null) for (McpAttachment a : p.mcp) mcp.add(a.json());
            String body = nonEmpty(new Json()
                .raw("limits", nonEmpty(new Json().num("memoryMb", p.memoryMb).num("cellTimeoutMs", p.cellTimeoutMs)))
                .raw("mcp", p.mcp == null ? null : "[" + String.join(",", mcp) + "]")
                .bool("attachKode", p.attachKode));
            String more = p.settings == null ? "" : p.settings.trim().replaceAll("^\\{|\\}$", "").trim();
            if (!more.isEmpty()) body = body == null ? "{" + more + "}" : body.substring(0, body.length() - 1) + "," + more + "}";
            return api("PUT", capPath(p.box, p.capability), body);
        }

        /** Turn any capability off; its settings and files stay. {@code capability} null is "code". */
        public String disable(String box, String capability) throws IOException, InterruptedException {
            return api("DELETE", capPath(box, capability), null);
        }

        /**
         * Run one cell: a door from {@code POST /door}, then {@code POST {url}/cells}. A retry with
         * the same {@code requestId} (a fresh one when unset) answers the first run's answer.
         */
        public String run(RunCell p) throws IOException, InterruptedException {
            String door = api("POST", path(p.box, "/door"), null);
            Ide ide = new Ide(new IdeOptions().url(field(door, "url")).token(field(door, "token")));
            return ide.send("POST", "/cells", new Json()
                .str("code", need(p.code, "code"))
                .num("timeoutMs", p.timeoutMs)
                .str("requestId", p.requestId == null ? UUID.randomUUID().toString() : p.requestId)
                .toString());
        }

        /** Replace the box's MCP attachments. */
        public String setMcp(String box, McpAttachment... attachments) throws IOException, InterruptedException {
            List<String> xs = new ArrayList<>();
            for (McpAttachment a : attachments) xs.add(a.json());
            return api("PUT", path(box, "/mcp"), "[" + String.join(",", xs) + "]");
        }

        /** Change one attachment's var overrides or tools; each non-null replaces. */
        public String updateMcp(String box, String alias, Map<String, String> vars, List<String> tools)
                throws IOException, InterruptedException {
            return api("PATCH", path(box, "/mcp/" + seg(need(alias, "alias"))), new Json()
                .raw("vars", vars == null ? null : stringMap(vars))
                .raw("tools", tools == null ? null : strings(tools)).toString());
        }

        public String detachMcp(String box, String alias) throws IOException, InterruptedException {
            return api("DELETE", path(box, "/mcp/" + seg(need(alias, "alias"))), null);
        }

        /** Check one attachment with its effective vars. */
        public String checkMcp(String box, String alias) throws IOException, InterruptedException {
            return api("POST", path(box, "/mcp/" + seg(need(alias, "alias")) + "/check"), null);
        }

        /** The saved names with kind and size; with a non-null {@code name}, that one's value. */
        public String state(String box, String name) throws IOException, InterruptedException {
            return api("GET", withQuery(path(box, "/state"), "name", name), null);
        }

        /** The ledger entries after cell {@code since} (null is 0). */
        public String ledger(String box, Long since) throws IOException, InterruptedException {
            return api("GET", withQuery(path(box, "/ledger"), "since", since == null ? null : since.toString()), null);
        }

        public String checkpoint(String box) throws IOException, InterruptedException {
            return api("POST", path(box, "/checkpoint"), null);
        }

        // Capabilities, <cap><Verb>: each posts a door (POST /files) for the mode its route needs
        // (write when it changes the box) and calls it. Unset (null) optionals are left out; a
        // *Json argument is a JSON value. The answer is the JSON text.

        /** {@code {matches: [{path, line, text}], truncated}}. */
        public String grep(String box, String pattern, String path, Long limit) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/grep", "pattern", need(pattern, "pattern"), "path", path, "limit", str(limit)), null, true);
        }

        public String diff(String box, String path, String to) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/diff", "path", need(path, "path"), "to", need(to, "to")), null, true);
        }

        /** Archive {@code path} into {@code to} ({@code .zip}, {@code .tar}, {@code .tar.gz}, {@code .tar.zst}). */
        public String pack(String box, String path, String to) throws IOException, InterruptedException {
            return work("write", box, "POST", "/pack", obj("path", need(path, "path"), "to", need(to, "to")), true);
        }

        public String unpack(String box, String path, String to) throws IOException, InterruptedException {
            return work("write", box, "POST", "/unpack", obj("path", need(path, "path"), "to", need(to, "to")), true);
        }

        // Files: the box's own folder, through the files door (/list, /content, ...).

        /** {@code {entries: [{name, type, size, ...}], next_cursor}}: one page of up to 1000; see {@link #ls(String, String, String)}. */
        public String ls(String box, String path) throws IOException, InterruptedException {
            return ls(box, path, null);
        }

        /** The page after {@code cursor} (the last answer's {@code next_cursor}); null is the first page. */
        public String ls(String box, String path, String cursor) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/list", "path", need(path, "path"), "cursor", cursor), null, true);
        }

        public String stat(String box, String path) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/stat", "path", need(path, "path")), null, true);
        }

        /** A file's bytes. */
        public byte[] read(String box, String path) throws IOException, InterruptedException {
            HttpResponse<java.io.InputStream> r = file("read", box, "GET", withQuery("/content", "path", need(path, "path")), null, false);
            try (java.io.InputStream in = r.body()) {
                return in.readAllBytes();
            }
        }

        public String readText(String box, String path) throws IOException, InterruptedException {
            return new String(read(box, path), StandardCharsets.UTF_8);
        }

        /** Create or replace a file, up to 64 MiB ({@link #upload} takes more): {@code {path, size, etag}}. */
        public String write(String box, String path, byte[] data, boolean makeParents) throws IOException, InterruptedException {
            if (need(data, "data").length > FILES_PUT_MAX) {
                throw new IllegalArgumentException("write takes at most 64 MiB; use upload for a larger file");
            }
            return bodyText(file("write", box, "PUT", withQuery("/content", "path", need(path, "path"), "mkdirs", makeParents ? "true" : null),
                HttpRequest.BodyPublishers.ofByteArray(data), false));
        }

        public String write(String box, String path, String data, boolean makeParents) throws IOException, InterruptedException {
            return write(box, path, need(data, "data").getBytes(StandardCharsets.UTF_8), makeParents);
        }

        public String mkdir(String box, String path, boolean parents) throws IOException, InterruptedException {
            return work("write", box, "POST", "/mkdir", new Json().str("path", need(path, "path")).bool("parents", parents).toString(), true);
        }

        /** Rename {@code src} to {@code dst}; an existing {@code dst} is a 409. */
        public String move(String box, String src, String dst) throws IOException, InterruptedException {
            return work("write", box, "POST", "/move", new Json().str("from", need(src, "src")).str("to", need(dst, "dst")).toString(), true);
        }

        /** Delete a file or an empty folder; {@code recursive} also a folder with content. */
        public void rm(String box, String path, boolean recursive) throws IOException, InterruptedException {
            file("write", box, "DELETE", withQuery("/content", "path", need(path, "path"), "recursive", recursive ? "true" : null), null, false)
                .body().close();
        }

        /** Stream a file to {@code localPath}; answers the byte count. */
        public long download(String box, String path, String localPath) throws IOException, InterruptedException {
            HttpResponse<java.io.InputStream> r = file("read", box, "GET", withQuery("/content", "path", need(path, "path")), null, true);
            try (java.io.InputStream in = r.body()) {
                return Files.copy(in, Path.of(need(localPath, "localPath")), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }

        /**
         * Stream {@code localPath} up. Up to 64 MiB is one PUT; a larger file goes up in 16 MiB chunks
         * ({@code POST /uploads}, {@code PUT /uploads/{id}?offset=}, {@code POST /uploads/{id}/commit}).
         */
        public String upload(String box, String localPath, String path) throws IOException, InterruptedException {
            Path local = Path.of(need(localPath, "localPath"));
            long size = Files.size(local);
            if (size <= FILES_PUT_MAX) {
                return bodyText(file("write", box, "PUT", withQuery("/content", "path", need(path, "path"), "mkdirs", "true"),
                    HttpRequest.BodyPublishers.ofFile(local), true));
            }
            String id = field(work("write", box, "POST", withQuery("/uploads", "path", need(path, "path"), "size", Long.toString(size)), "{}", true), "upload");
            try (java.io.InputStream in = Files.newInputStream(local)) {
                for (long off = 0; off < size; ) {
                    byte[] chunk = in.readNBytes((int) Math.min(FILES_CHUNK, size - off));
                    file("write", box, "PUT", withQuery("/uploads/" + id, "offset", Long.toString(off)),
                        HttpRequest.BodyPublishers.ofByteArray(chunk), true).body().close();
                    off += chunk.length;
                }
            }
            return work("write", box, "POST", "/uploads/" + id + "/commit", "{}", true);
        }

        private String bodyText(HttpResponse<java.io.InputStream> r) throws IOException {
            try (java.io.InputStream in = r.body()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }

        /** A raw request to the files door; {@code stream} drops the time limit. A non-2xx answer is an ApiException. */
        private HttpResponse<java.io.InputStream> file(String mode, String box, String method, String path,
                HttpRequest.BodyPublisher body, boolean stream) throws IOException, InterruptedException {
            String door = api("POST", path(box, "/files"), obj("mode", mode));
            HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(field(door, "url") + path))
                .header("User-Agent", "kloudlite-sdk-java/" + VERSION)
                .header("Authorization", "Bearer " + field(door, "token"))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : body);
            if (body != null) b.header("Content-Type", "application/octet-stream");
            if (!stream) b.timeout(Duration.ofSeconds(30));
            HttpResponse<java.io.InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (r.statusCode() < 200 || r.statusCode() > 299) {
                try (java.io.InputStream in = r.body()) {
                    throw apiError(r.statusCode(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            return r;
        }

        public String browserStart(String box) throws IOException, InterruptedException {
            return api("POST", path(box, "/browser/start"), null);
        }

        public String browserStop(String box) throws IOException, InterruptedException {
            return api("POST", path(box, "/browser/stop"), null);
        }

        /** One action of the browser tool, as {@link BrowserSandboxes#act}; {@code argsJson} is a JSON object or null. */
        public String browserAction(String box, String action, String argsJson) throws IOException, InterruptedException {
            String inner = argsJson == null ? "" : argsJson.trim();
            inner = inner.isEmpty() ? "" : inner.substring(1, inner.length() - 1).trim();
            return api("POST", path(box, "/browser/actions"),
                "{\"action\":" + quote(need(action, "action")) + (inner.isEmpty() ? "" : "," + inner) + "}");
        }

        /** Keep the TOTP secret of an {@code otpauth://totp/} URI; it never comes back out. */
        public String authenticatorAdd(String box, String uri, String name) throws IOException, InterruptedException {
            return api("POST", path(box, "/authenticator"), obj("uri", need(uri, "uri"), "name", name));
        }

        public String authenticatorList(String box) throws IOException, InterruptedException {
            return api("GET", path(box, "/authenticator"), null);
        }

        public String authenticatorCode(String box, String name) throws IOException, InterruptedException {
            return api("POST", path(box, "/authenticator/" + seg(need(name, "name")) + "/code"), null);
        }

        public String authenticatorRm(String box, String name) throws IOException, InterruptedException {
            return api("DELETE", path(box, "/authenticator/" + seg(need(name, "name"))), null);
        }

        /** SQL over the box's files and tables (a write door); {@code to} writes the rows to a file. */
        public String dataQuery(String box, String sql, String to) throws IOException, InterruptedException {
            return work("write", box, "POST", "/data/query", obj("sql", need(sql, "sql"), "to", to), false);
        }

        public String dataTables(String box) throws IOException, InterruptedException {
            return work("read", box, "GET", "/data/tables", null, false);
        }

        public String dataDescribe(String box, String name, String path) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/data/describe", "name", name, "path", path), null, false);
        }

        public String documentsText(String box, String doc) throws IOException, InterruptedException {
            return work("read", box, "POST", "/documents/text", obj("doc", need(doc, "doc")), false);
        }

        public String documentsInfo(String box, String doc) throws IOException, InterruptedException {
            return work("read", box, "POST", "/documents/info", obj("doc", need(doc, "doc")), false);
        }

        public String documentsConvert(String box, String doc, String out, String sheet) throws IOException, InterruptedException {
            return work("write", box, "POST", "/documents/convert", obj("doc", need(doc, "doc"), "out", need(out, "out"), "sheet", sheet), false);
        }

        public String documentsRender(String box, String doc, String out, String pages, Long dpi) throws IOException, InterruptedException {
            return work("write", box, "POST", "/documents/render", new Json().str("doc", need(doc, "doc")).str("out", need(out, "out"))
                .str("pages", pages).num("dpi", dpi).toString(), false);
        }

        public String documentsOcr(String box, String doc, String pages) throws IOException, InterruptedException {
            return work("read", box, "POST", "/documents/ocr", obj("doc", need(doc, "doc"), "pages", pages), false);
        }

        /** {@code op} is "merge" ({@code docs}), "split" ({@code doc}) or "pages" (keep {@code pages} of {@code doc}). */
        public String documentsPdf(String box, String op, String out, String doc, List<String> docs, String pages)
                throws IOException, InterruptedException {
            return work("write", box, "POST", "/documents/pdf", new Json().str("op", need(op, "op")).str("out", need(out, "out"))
                .str("doc", doc).raw("docs", docs == null ? null : strings(docs)).str("pages", pages).toString(), false);
        }

        /** {@code blocksJson} and {@code sheetsJson} are JSON arrays, {@code replaceJson} a JSON object of strings; all optional. */
        public String documentsWrite(String box, String out, String blocksJson, String sheetsJson, String template, String replaceJson)
                throws IOException, InterruptedException {
            return work("write", box, "POST", "/documents/write", new Json().str("out", need(out, "out")).raw("blocks", blocksJson)
                .raw("sheets", sheetsJson).str("template", template).raw("replace", replaceJson).toString(), false);
        }

        public String mediaProbe(String box, String path) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/media/probe", "path", need(path, "path")), null, false);
        }

        public String mediaConvert(String box, String path, String to, Long height) throws IOException, InterruptedException {
            return work("write", box, "POST", "/media/convert", media(path, to, height).toString(), false);
        }

        public String mediaTrim(String box, String path, String to, Double startS, Double endS, Long height)
                throws IOException, InterruptedException {
            return work("write", box, "POST", "/media/trim", media(path, to, height).dbl("start_s", startS).dbl("end_s", need(endS, "endS")).toString(), false);
        }

        public String mediaThumbnail(String box, String path, String to, Double atS, Long height) throws IOException, InterruptedException {
            return work("write", box, "POST", "/media/thumbnail", media(path, to, height).dbl("at_s", atS).toString(), false);
        }

        public String mediaFrames(String box, String path, String to, Double everyS, Long maxFrames, Long height)
                throws IOException, InterruptedException {
            return work("write", box, "POST", "/media/frames", media(path, to, height).dbl("every_s", everyS).num("max_frames", maxFrames).toString(), false);
        }

        public String mediaTranscribe(String box, String path, String to, String transcript, String language)
                throws IOException, InterruptedException {
            return work("write", box, "POST", "/media/transcribe", media(path, to, null).str("transcript", transcript).str("language", language).toString(), false);
        }

        /** A long media call answers "running" with its id; poll it here. */
        public String mediaJob(String box, String jobId) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/media/job", "id", need(jobId, "jobId")), null, false);
        }

        private Json media(String path, String to, Long height) {
            return new Json().str("path", need(path, "path")).str("to", to).num("height", height);
        }

        public String gitClone(String box, String url, String repo, String branch, Long depth, String token, String gitUser)
                throws IOException, InterruptedException {
            return work("write", box, "POST", "/git/clone", new Json().str("url", need(url, "url")).str("repo", repo)
                .str("branch", branch).num("depth", depth).str("token", token).str("user", gitUser).toString(), false);
        }

        public String gitStatus(String box, String repo) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/git/status", "repo", need(repo, "repo")), null, false);
        }

        public String gitLog(String box, String repo, String rev, Long count) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/git/log", "repo", need(repo, "repo"), "rev", rev, "limit", str(count)), null, false);
        }

        public String gitDiff(String box, String repo, String rev, String against, boolean staged, String file)
                throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/git/diff", "repo", need(repo, "repo"), "from", rev, "to", against,
                "staged", staged ? "true" : null, "path", file), null, false);
        }

        public String gitShow(String box, String repo, String rev, String file) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/git/show", "repo", need(repo, "repo"), "rev", rev, "path", file), null, false);
        }

        /** {@code op} "list" (null; a read door), "create" or "switch" (a write door). */
        public String gitBranch(String box, String repo, String op, String branch, String rev) throws IOException, InterruptedException {
            return work(op == null || op.equals("list") ? "read" : "write", box, "POST", "/git/branch",
                obj("repo", need(repo, "repo"), "op", op, "name", branch, "from", rev), false);
        }

        public String gitAdd(String box, String repo, List<String> paths) throws IOException, InterruptedException {
            return work("write", box, "POST", "/git/add", new Json().str("repo", need(repo, "repo")).raw("paths", strings(need(paths, "paths"))).toString(), false);
        }

        public String gitCommit(String box, String repo, String message) throws IOException, InterruptedException {
            return work("write", box, "POST", "/git/commit", obj("repo", need(repo, "repo"), "message", need(message, "message")), false);
        }

        public String gitPull(String box, String repo, String token, String gitUser) throws IOException, InterruptedException {
            return work("write", box, "POST", "/git/pull", obj("repo", need(repo, "repo"), "token", token, "user", gitUser), false);
        }

        public String gitPush(String box, String repo, String branch, String token, String gitUser) throws IOException, InterruptedException {
            return work("write", box, "POST", "/git/push", obj("repo", need(repo, "repo"), "branch", branch, "token", token, "user", gitUser), false);
        }

        /** Ask the person a question; {@code kind} is approve, choice, text or secret. Answering is the console's alone. 201 with the question's {@code id}. */
        public String askQuestion(String box, String kind, String question, List<String> options) throws IOException, InterruptedException {
            return api("POST", path(box, "/ask"), new Json().str("kind", need(kind, "kind")).str("question", need(question, "question"))
                .raw("options", options == null ? null : strings(options)).toString());
        }

        public String askList(String box) throws IOException, InterruptedException {
            return api("GET", path(box, "/ask"), null);
        }

        /** One long-poll ({@code wait} seconds, null for the default); {@code answer} is null until answered, so call again. */
        public String askWait(String box, String questionId, Long wait) throws IOException, InterruptedException {
            return api("GET", withQuery(path(box, "/ask/" + seg(need(questionId, "questionId"))), "wait", str(wait)), null);
        }

        public String askCancel(String box, String questionId) throws IOException, InterruptedException {
            return api("DELETE", path(box, "/ask/" + seg(need(questionId, "questionId"))), null);
        }

        public String mailAddress(String box) throws IOException, InterruptedException {
            return work("read", box, "GET", "/mail/address", null, true);
        }

        /** The inbox, newest first. */
        public String mailList(String box, Long limit) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/mail/list", "limit", str(limit)), null, true);
        }

        /** One inbox message by its path; a non-null {@code saveTo} also saves its attachments there (a write door). */
        public String mailRead(String box, String message, String saveTo) throws IOException, InterruptedException {
            String p = withQuery("/mail/read", "path", need(message, "message"), "to", saveTo);
            return saveTo == null ? work("read", box, "GET", p, null, true) : work("write", box, "POST", p, null, true);
        }

        public String mailSend(String box, List<String> recipients, String subject, String text, String html,
                               List<String> attachments, String replyTo) throws IOException, InterruptedException {
            return work("write", box, "POST", "/mail/send", new Json().raw("to", strings(need(recipients, "recipients")))
                .str("subject", need(subject, "subject")).str("text", text).str("html", html)
                .raw("attachments", attachments == null ? null : strings(attachments)).str("reply_to", replyTo).toString(), false);
        }

        public String mailSent(String box, Long limit) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/mail/sent", "limit", str(limit)), null, false);
        }

        public String sheetList(String box) throws IOException, InterruptedException {
            return work("read", box, "GET", "/sheet/list", null, false);
        }

        public String sheetCreate(String box, String workbook) throws IOException, InterruptedException {
            return work("write", box, "POST", "/sheet/create", obj("workbook", need(workbook, "workbook")), false);
        }

        public String sheetRead(String box, String workbook, String sheet, String range) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/sheet/read", "workbook", need(workbook, "workbook"), "sheet", sheet, "range", range), null, false);
        }

        /** {@code cellsJson} is the JSON of the cells to write. */
        public String sheetWrite(String box, String workbook, String sheet, String cellsJson) throws IOException, InterruptedException {
            return work("write", box, "POST", "/sheet/write", new Json().str("workbook", need(workbook, "workbook")).str("sheet", sheet)
                .raw("cells", need(cellsJson, "cellsJson")).toString(), false);
        }

        public String sheetImport(String box, String workbook, String xlsx) throws IOException, InterruptedException {
            return work("write", box, "POST", "/sheet/import", obj("workbook", need(workbook, "workbook"), "xlsx", need(xlsx, "xlsx")), false);
        }

        public String sheetExport(String box, String workbook, String xlsx) throws IOException, InterruptedException {
            return work("write", box, "POST", "/sheet/export", obj("workbook", need(workbook, "workbook"), "xlsx", need(xlsx, "xlsx")), false);
        }

        public String sheetDelete(String box, String workbook) throws IOException, InterruptedException {
            return work("write", box, "POST", "/sheet/delete", obj("workbook", need(workbook, "workbook")), false);
        }

        public String boardNote(String box, String note) throws IOException, InterruptedException {
            return work("write", box, "POST", "/board/notes", obj("note", need(note, "note")), false);
        }

        public String boardNotes(String box, Long after) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/board/notes", "after", str(after)), null, false);
        }

        public String boardGet(String box, String key) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/board/kv", "key", need(key, "key")), null, false);
        }

        /** Set a key to {@code valueJson}; with a {@code version} only if it is still that version (compare-and-swap). */
        public String boardSet(String box, String key, String valueJson, Long version) throws IOException, InterruptedException {
            return work("write", box, "PUT", "/board/kv", new Json().str("key", need(key, "key")).raw("value", need(valueJson, "valueJson"))
                .num("version", version).toString(), false);
        }

        public String boardDelete(String box, String key, Long version) throws IOException, InterruptedException {
            return work("write", box, "DELETE", withQuery("/board/kv", "key", need(key, "key"), "version", str(version)), null, false);
        }

        public String boardKeys(String box, String prefix) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/board/keys", "prefix", prefix), null, false);
        }

        /** A lease lock; the answer's fence token goes to {@link #boardRenew} and {@link #boardUnlock}. */
        public String boardLock(String box, String lock, Long ttlSecs) throws IOException, InterruptedException {
            return work("write", box, "POST", "/board/lock", new Json().str("lock", need(lock, "lock")).num("ttl_secs", ttlSecs).toString(), false);
        }

        public String boardRenew(String box, String lock, long fence, Long ttlSecs) throws IOException, InterruptedException {
            return work("write", box, "POST", "/board/renew", new Json().str("lock", need(lock, "lock")).num("fence", fence).num("ttl_secs", ttlSecs).toString(), false);
        }

        public String boardUnlock(String box, String lock, long fence) throws IOException, InterruptedException {
            return work("write", box, "POST", "/board/unlock", new Json().str("lock", need(lock, "lock")).num("fence", fence).toString(), false);
        }

        public String boardPublish(String box, String eventJson) throws IOException, InterruptedException {
            return work("write", box, "POST", "/board/events", new Json().raw("event", need(eventJson, "eventJson")).toString(), false);
        }

        public String boardEvents(String box, Long after, Long waitSecs) throws IOException, InterruptedException {
            return work("read", box, "GET", withQuery("/board/events", "after", str(after), "wait_secs", str(waitSecs)), null, false);
        }

        public String searchQuery(String box, String query, String path, String fileType, Long limit) throws IOException, InterruptedException {
            return work("read", box, "POST", "/search/query", new Json().str("query", need(query, "query")).str("path", path)
                .str("type", fileType).num("limit", limit).toString(), false);
        }

        public String searchIndex(String box) throws IOException, InterruptedException {
            return work("read", box, "POST", "/search/index", "{}", false);
        }

        public String searchStatus(String box) throws IOException, InterruptedException {
            return work("read", box, "GET", "/search/status", null, false);
        }

        /** Delete the index (a write door). */
        public String searchReset(String box) throws IOException, InterruptedException {
            return work("write", box, "POST", "/search/reset", "{}", false);
        }

        /**
         * Call a box's files door: {@code POST /files} for {@code mode}, then {@code path} under its
         * url, moved to {@code /boxwork/} for the work service ({@code files}: keep {@code kode-files}).
         */
        private String work(String mode, String box, String method, String path, String body, boolean files)
                throws IOException, InterruptedException {
            String door = api("POST", path(box, "/files"), obj("mode", mode));
            String url = field(door, "url");
            return new Ide(new IdeOptions().url(files ? url : url.replace("/files/", "/boxwork/")).token(field(door, "token")))
                .send(method, path, body);
        }

        private String str(Long n) {
            return n == null ? null : n.toString();
        }

        private String capPath(String box, String capability) {
            return path(box, "/capabilities/" + seg(capability == null ? "code" : capability));
        }

        private String path(String box, String tail) {
            return at("/v1/boxes/", need(box, "box"), tail);
        }
    }

    public static final class CreateBox {
        private String box, code;
        private Long sizeGb;
        private List<String> capabilities;

        public CreateBox box(String v) { box = v; return this; }
        public CreateBox sizeGb(long v) { sizeGb = v; return this; }
        /** What it does beyond holding files: "code". */
        public CreateBox capabilities(String... v) { capabilities = Arrays.asList(v); return this; }
        /** The settings of {@link Boxes#enable} as a JSON object: {@code {"limits", "mcp", "attachKode"}}. */
        public CreateBox code(String v) { code = v; return this; }
    }

    public static final class EnableCapability {
        private String box, capability;
        private Long memoryMb, cellTimeoutMs;
        private List<McpAttachment> mcp;
        private Boolean attachKode;
        private String settings;

        public EnableCapability box(String v) { box = v; return this; }
        /** Unset is "code". */
        public EnableCapability capability(String v) { capability = v; return this; }
        public EnableCapability memoryMb(long v) { memoryMb = v; return this; }
        public EnableCapability cellTimeoutMs(long v) { cellTimeoutMs = v; return this; }
        public EnableCapability mcp(McpAttachment... v) { mcp = Arrays.asList(v); return this; }
        /** Unset attaches Kode's own tools as "kode". */
        public EnableCapability attachKode(boolean v) { attachKode = v; return this; }
        /** Another capability's own settings, a JSON object. */
        public EnableCapability settings(String json) { settings = json; return this; }
    }

    public static final class RunCell {
        private String box, code, requestId;
        private Long timeoutMs;

        public RunCell box(String v) { box = v; return this; }
        public RunCell code(String v) { code = v; return this; }
        public RunCell timeoutMs(long v) { timeoutMs = v; return this; }
        public RunCell requestId(String v) { requestId = v; return this; }
    }

    /** An MCP server (by id) attached to a box under {@code as} (default the server's name). */
    public static final class McpAttachment {
        private String server, as;
        private Map<String, String> vars;
        private List<String> tools;

        public McpAttachment server(String v) { server = v; return this; }
        public McpAttachment as(String v) { as = v; return this; }
        public McpAttachment vars(Map<String, String> v) { vars = v; return this; }
        public McpAttachment tools(String... v) { tools = Arrays.asList(v); return this; }

        String json() {
            return new Json().str("server", need(server, "server")).str("as", as)
                .raw("vars", vars == null ? null : stringMap(vars))
                .raw("tools", tools == null ? null : strings(tools)).toString();
        }
    }

    /**
     * MCP servers that boxes attach, over {@code /v1/mcp-servers}. A server is named
     * {@code "name"}, {@code "team/name"} or by its id.
     */
    public class McpServers {
        /** 201 {@code {id, status}}; the first check runs before the answer. */
        public String create(McpServer p) throws IOException, InterruptedException {
            String[] on = owned(need(p.server, "server"));
            need(p.url, "url");
            return api("POST", "/v1/mcp-servers", p.json(new Json().str("name", on[1]).str("team", on[0])));
        }

        /** Your servers (or {@code team}'s) and the built-in "kode". */
        public String list(String team) throws IOException, InterruptedException {
            return api("GET", "/v1/mcp-servers" + query("team", team), null);
        }

        public String get(String server) throws IOException, InterruptedException {
            return api("GET", path(server, ""), null);
        }

        /** Change the set fields, then re-check. */
        public String update(McpServer p) throws IOException, InterruptedException {
            return api("PATCH", path(p.server, ""), p.json(new Json()));
        }

        /** 204, or 409 IN_USE naming the boxes that attach it. */
        public String delete(String server) throws IOException, InterruptedException {
            return api("DELETE", path(server, ""), null);
        }

        /** Check it now with the defaults. */
        public String check(String server) throws IOException, InterruptedException {
            return api("POST", path(server, "/check"), null);
        }

        /** Its tools with input schemas, fetched live; a non-null {@code via} ("box/alias") uses that attachment's vars. */
        public String tools(String server, String via) throws IOException, InterruptedException {
            return api("GET", withQuery(path(server, "/tools"), "via", via), null);
        }

        private String path(String server, String tail) {
            return at("/v1/mcp-servers/", need(server, "server"), tail);
        }
    }

    /** The fields of an MCP server create or update; unset ones are left out. */
    public static final class McpServer {
        private String server, url, description, protocolVersion;
        private Map<String, String> headers;
        private List<McpVar> vars;
        private List<String> tools;

        public McpServer server(String v) { server = v; return this; }
        public McpServer url(String v) { url = v; return this; }
        public McpServer description(String v) { description = v; return this; }
        public McpServer headers(Map<String, String> v) { headers = v; return this; }
        public McpServer vars(McpVar... v) { vars = Arrays.asList(v); return this; }
        public McpServer tools(String... v) { tools = Arrays.asList(v); return this; }
        public McpServer protocolVersion(String v) { protocolVersion = v; return this; }

        String json(Json j) {
            List<String> vs = new ArrayList<>();
            if (vars != null) for (McpVar v : vars) vs.add(v.json());
            return j.str("url", url).str("description", description)
                .raw("headers", headers == null ? null : stringMap(headers))
                .raw("vars", vars == null ? null : "[" + String.join(",", vs) + "]")
                .raw("tools", tools == null ? null : strings(tools))
                .str("protocolVersion", protocolVersion).toString();
        }
    }

    /** A variable of an MCP server; {@code ${NAME}} in its url or headers is filled from it. */
    public static final class McpVar {
        private String name, defaultValue, description;
        private Boolean secret;

        public McpVar name(String v) { name = v; return this; }
        public McpVar defaultValue(String v) { defaultValue = v; return this; }
        public McpVar secret(boolean v) { secret = v; return this; }
        public McpVar description(String v) { description = v; return this; }

        String json() {
            return new Json().str("name", need(name, "name")).str("default", defaultValue)
                .bool("secret", secret).str("description", description).toString();
        }
    }

    /**
     * Cloud Chromium browsers that keep cookies, storage, tabs and downloads, over
     * {@code /v1/browser-sandboxes}. A sandbox is named {@code "name"}, {@code "team/name"} or by its id.
     */
    public class BrowserSandboxes {
        /** 201; it starts running unless {@code running(false)}. */
        public String create(CreateBrowserSandbox p) throws IOException, InterruptedException {
            String[] on = owned(need(p.sandbox, "sandbox"));
            return api("POST", "/v1/browser-sandboxes", new Json()
                .str("name", on[1]).str("team", on[0])
                .num("sizeGb", need(p.sizeGb, "sizeGb"))
                .str("locale", p.locale).str("timezone", p.timezone)
                .raw("viewport", p.width == null ? null : "{\"width\":" + p.width + ",\"height\":" + p.height + "}")
                .raw("limits", nonEmpty(new Json().num("tabs", p.tabs).num("memoryMb", p.memoryMb)))
                .bool("running", p.running)
                .num("idleStopMinutes", p.idleStopMinutes)
                .toString());
        }

        public String list(String team) throws IOException, InterruptedException {
            return api("GET", "/v1/browser-sandboxes" + query("team", team), null);
        }

        public String get(String sandbox) throws IOException, InterruptedException {
            return api("GET", path(sandbox, ""), null);
        }

        /** 202; its state, downloads and snapshots go with it. */
        public String delete(String sandbox) throws IOException, InterruptedException {
            return api("DELETE", path(sandbox, ""), null);
        }

        public String resize(String sandbox, long sizeGb) throws IOException, InterruptedException {
            return api("PUT", path(sandbox, "/size"), "{\"sizeGb\":" + sizeGb + "}");
        }

        /** Minutes unused before a running browser stops itself (0..=1440, 0 never); from the next start. */
        public String setIdle(String sandbox, long minutes) throws IOException, InterruptedException {
            return api("PATCH", path(sandbox, ""), "{\"idleStopMinutes\":" + minutes + "}");
        }

        /** 409 RUNNING_LIMIT past 3 running; 503 NO_CAPACITY means try again. */
        public String start(String sandbox) throws IOException, InterruptedException {
            return api("POST", path(sandbox, "/start"), null);
        }

        /** Saves the state and closes the browser. */
        public String stop(String sandbox) throws IOException, InterruptedException {
            return api("POST", path(sandbox, "/stop"), null);
        }

        /**
         * One action of the browser tool; {@code argsJson} is a JSON object of its own arguments
         * (e.g. {@code {"url": "https://example.com"}} for "navigate"), or null.
         */
        public String act(String sandbox, String action, String argsJson) throws IOException, InterruptedException {
            String inner = argsJson == null ? "" : argsJson.trim();
            inner = inner.isEmpty() ? "" : inner.substring(1, inner.length() - 1).trim();
            return api("POST", path(sandbox, "/actions"),
                "{\"action\":" + quote(need(action, "action")) + (inner.isEmpty() ? "" : "," + inner) + "}");
        }

        // ── typed helpers: each is one {@link #act} with the action's wire arguments ──

        /**
         * The page as an accessibility tree with refs: {@code {tab, url, title, tree, refs, truncated,
         * next_offset?, challenge?, hint?}}. {@code scope} (a ref or text) narrows it; {@code offset}
         * (lines) pages on from {@code next_offset}; {@code challenge} says why the page looks like a
         * captcha, which only a person may go on from (see {@link #askHuman}).
         */
        public String snapshot(BrowserSnapshot p) throws IOException, InterruptedException {
            return run(p.sandbox, "snapshot", new Json().str("tab", p.tab).str("scope", p.scope)
                .num("max_chars", p.maxChars).bool("interactive_only", p.interactiveOnly).num("offset", p.offset));
        }

        /** Answers what the click changed: {@code {url?, navigated?, opened_tab?, dialog?, message?}}. */
        public String click(BrowserClick p) throws IOException, InterruptedException {
            return run(p.sandbox, "click", Target.flat(new Json(), p.target).str("button", p.button)
                .num("count", p.count).raw("modifiers", p.modifiers == null ? null : strings(p.modifiers)));
        }

        public String dblclick(BrowserClick p) throws IOException, InterruptedException {
            return run(p.sandbox, "dblclick", Target.flat(new Json(), p.target).str("button", p.button)
                .raw("modifiers", p.modifiers == null ? null : strings(p.modifiers)));
        }

        /** Drag {@code target} onto {@code to} (a target) or the point {@code toX}/{@code toY}. */
        public String drag(BrowserDrag p) throws IOException, InterruptedException {
            Json j = Target.flat(new Json(), p.target);
            if (p.to != null) j.raw("to", p.to.into(new Json()).toString());
            return run(p.sandbox, "drag", j.dbl("to_x", p.toX).dbl("to_y", p.toY));
        }

        public String hover(BrowserOn p) throws IOException, InterruptedException {
            return run(p.sandbox, "hover", Target.flat(new Json(), p.target));
        }

        public String focus(BrowserOn p) throws IOException, InterruptedException {
            return run(p.sandbox, "focus", Target.flat(new Json(), p.target));
        }

        /** Type {@code value} into the target; {@code submit} presses Enter after. */
        public String type(BrowserType p) throws IOException, InterruptedException {
            return run(p.sandbox, "type", Target.flat(new Json(), p.target).str("value", need(p.value, "value"))
                .bool("submit", p.submit));
        }

        public String select(BrowserType p) throws IOException, InterruptedException {
            return run(p.sandbox, "select", Target.flat(new Json(), p.target).str("value", need(p.value, "value")));
        }

        /** Put a file into a file input: {@code path} in the sandbox's files area, or {@code name} with {@code contentB64}. */
        public String upload(BrowserUpload p) throws IOException, InterruptedException {
            return run(p.sandbox, "upload", Target.flat(new Json(), p.target).str("path", p.path)
                .str("name", p.name).str("content_b64", p.contentB64));
        }

        /** No target: the page; a target alone: into view; {@code direction} with {@code amount} (CSS px) wheels there. */
        public String scroll(BrowserScroll p) throws IOException, InterruptedException {
            return run(p.sandbox, "scroll", Target.flat(new Json(), p.target).str("direction", p.direction)
                .dbl("amount", p.amount));
        }

        /** {@code innerText} of the target, the page, or a downloaded {@code file}: {@code {text, chars, truncated}}. */
        public String readText(BrowserReadText p) throws IOException, InterruptedException {
            return run(p.sandbox, "read_text", Target.flat(new Json(), p.target).num("max_chars", p.maxChars)
                .str("file", p.file));
        }

        /** Wait for one of {@code text}, {@code selector}, {@code url} (contains), {@code ref} or {@code idle}; {@code gone} waits for it to go away. */
        public String waitFor(BrowserWaitFor p) throws IOException, InterruptedException {
            return run(p.sandbox, "wait_for", new Json().str("text", p.text).str("selector", p.selector)
                .str("url", p.url).str("ref", p.ref).bool("idle", p.idle).bool("gone", p.gone)
                .num("timeout_ms", p.timeoutMs).str("tab", p.tab));
        }

        /** Answer the tab's open JS dialog. */
        public String dialog(BrowserDialog p) throws IOException, InterruptedException {
            return run(p.sandbox, "dialog", new Json().bool("accept", need(p.accept, "accept"))
                .str("prompt_text", p.promptText).str("tab", p.tab));
        }

        public String switchTab(String sandbox, String tab) throws IOException, InterruptedException {
            return run(sandbox, "switch_tab", new Json().str("tab", need(tab, "tab")));
        }

        /** Play, pause, seek (to {@code time} seconds), mute or unmute a video or audio element. */
        public String media(BrowserMedia p) throws IOException, InterruptedException {
            return run(p.sandbox, "media", Target.flat(new Json(), need(p.target, "target"))
                .str("op", need(p.op, "op")).dbl("time", p.time));
        }

        /** Finished downloads and those still running: {@code {files, in_progress}}. */
        public String downloads(String sandbox) throws IOException, InterruptedException {
            return run(sandbox, "downloads", new Json());
        }

        /**
         * Ask a person to take over (a captcha, a login) and wait until they hand back or
         * {@code waitSecs} runs out. The service holds each call up to 50 s and answers
         * {@code waiting}; this calls again (the same ask) until the state is not {@code waiting}.
         * Answers {@code {state, handedBack, controller, remaining_secs?, hint?}}.
         */
        public String askHuman(BrowserAskHuman p) throws IOException, InterruptedException {
            String body = new Json().str("action", "ask_human").str("reason", need(p.reason, "reason"))
                .num("wait_secs", p.waitSecs).toString();
            while (true) {
                String r = exchange("POST", path(p.sandbox, "/actions"), body, "application/json",
                    Duration.ofSeconds(70)).body();
                if (!"waiting".equals(text(JsonReader.parsed(r).get("state")))) return r;
            }
        }

        private String run(String sandbox, String action, Json args) throws IOException, InterruptedException {
            return act(need(sandbox, "sandbox"), action, args.toString());
        }

        /** "take": a person takes control from the agent; "release" hands it back. */
        public String control(String sandbox, String action) throws IOException, InterruptedException {
            return api("POST", path(sandbox, "/control"), obj("action", need(action, "action")));
        }

        private String path(String sandbox, String tail) {
            return at("/v1/browser-sandboxes/", need(sandbox, "sandbox"), tail);
        }
    }

    public static final class CreateBrowserSandbox {
        private String sandbox, locale, timezone;
        private Long sizeGb, width, height, tabs, memoryMb, idleStopMinutes;
        private Boolean running;

        public CreateBrowserSandbox sandbox(String v) { sandbox = v; return this; }
        public CreateBrowserSandbox sizeGb(long v) { sizeGb = v; return this; }
        public CreateBrowserSandbox locale(String v) { locale = v; return this; }
        public CreateBrowserSandbox timezone(String v) { timezone = v; return this; }
        public CreateBrowserSandbox viewport(long w, long h) { width = w; height = h; return this; }
        public CreateBrowserSandbox tabs(long v) { tabs = v; return this; }
        public CreateBrowserSandbox memoryMb(long v) { memoryMb = v; return this; }
        public CreateBrowserSandbox running(boolean v) { running = v; return this; }
        /** 0..=1440, 0 never; unset is 30. */
        public CreateBrowserSandbox idleStopMinutes(long v) { idleStopMinutes = v; return this; }
    }

    /** Where a browser action acts: a ref from the latest snapshot, visible text, or a viewport point; plus an optional tab. */
    public static final class Target {
        private String ref, text, tab;
        private Long nth;
        private Boolean exact;
        private Double x, y;

        public static Target byRef(String ref) { Target t = new Target(); t.ref = ref; return t; }
        /** Visible text; {@code nth} (0-based) or {@code exact} (whole-name) settle several matches. */
        public static Target byText(String text) { Target t = new Target(); t.text = text; return t; }
        public static Target at(double x, double y) { Target t = new Target(); t.x = x; t.y = y; return t; }
        public Target nth(long v) { nth = v; return this; }
        public Target exact(boolean v) { exact = v; return this; }
        public Target tab(String v) { tab = v; return this; }

        Json into(Json j) {
            return j.str("ref", ref).str("text", text).num("nth", nth).bool("exact", exact)
                .dbl("x", x).dbl("y", y).str("tab", tab);
        }

        /** The target's fields flattened into {@code j}; a null target adds none. */
        static Json flat(Json j, Target t) {
            return t == null ? j : t.into(j);
        }
    }

    public static final class BrowserSnapshot {
        private String sandbox, tab, scope;
        private Long maxChars, offset;
        private Boolean interactiveOnly;

        public BrowserSnapshot sandbox(String v) { sandbox = v; return this; }
        public BrowserSnapshot tab(String v) { tab = v; return this; }
        public BrowserSnapshot scope(String v) { scope = v; return this; }
        public BrowserSnapshot maxChars(long v) { maxChars = v; return this; }
        public BrowserSnapshot interactiveOnly(boolean v) { interactiveOnly = v; return this; }
        public BrowserSnapshot offset(long v) { offset = v; return this; }
    }

    /** {@link BrowserSandboxes#click} and {@link BrowserSandboxes#dblclick} (which ignores {@code count}). */
    public static final class BrowserClick {
        private String sandbox, button;
        private Target target;
        private Long count;
        private List<String> modifiers;

        public BrowserClick sandbox(String v) { sandbox = v; return this; }
        public BrowserClick target(Target v) { target = need(v, "target"); return this; }
        /** left, right or middle. */
        public BrowserClick button(String v) { button = v; return this; }
        public BrowserClick count(long v) { count = v; return this; }
        /** Alt, Control, Meta or Shift. */
        public BrowserClick modifiers(String... v) { modifiers = Arrays.asList(v); return this; }
    }

    public static final class BrowserDrag {
        private String sandbox;
        private Target target, to;
        private Double toX, toY;

        public BrowserDrag sandbox(String v) { sandbox = v; return this; }
        public BrowserDrag target(Target v) { target = need(v, "target"); return this; }
        public BrowserDrag to(Target v) { to = v; return this; }
        public BrowserDrag to(double x, double y) { toX = x; toY = y; return this; }
    }

    /** {@link BrowserSandboxes#hover} and {@link BrowserSandboxes#focus}. */
    public static final class BrowserOn {
        private String sandbox;
        private Target target;

        public BrowserOn sandbox(String v) { sandbox = v; return this; }
        public BrowserOn target(Target v) { target = need(v, "target"); return this; }
    }

    /** {@link BrowserSandboxes#type} and {@link BrowserSandboxes#select} (which ignores {@code submit}). */
    public static final class BrowserType {
        private String sandbox, value;
        private Target target;
        private Boolean submit;

        public BrowserType sandbox(String v) { sandbox = v; return this; }
        public BrowserType target(Target v) { target = need(v, "target"); return this; }
        public BrowserType value(String v) { value = v; return this; }
        /** Press Enter after typing. */
        public BrowserType submit(boolean v) { submit = v; return this; }
    }

    public static final class BrowserUpload {
        private String sandbox, path, name, contentB64;
        private Target target;

        public BrowserUpload sandbox(String v) { sandbox = v; return this; }
        public BrowserUpload target(Target v) { target = need(v, "target"); return this; }
        public BrowserUpload path(String v) { path = v; return this; }
        public BrowserUpload name(String v) { name = v; return this; }
        public BrowserUpload contentB64(String v) { contentB64 = v; return this; }
    }

    public static final class BrowserScroll {
        private String sandbox, direction;
        private Target target;
        private Double amount;

        public BrowserScroll sandbox(String v) { sandbox = v; return this; }
        public BrowserScroll target(Target v) { target = v; return this; }
        /** up, down, left or right. */
        public BrowserScroll direction(String v) { direction = v; return this; }
        public BrowserScroll amount(double v) { amount = v; return this; }
    }

    public static final class BrowserReadText {
        private String sandbox, file;
        private Target target;
        private Long maxChars;

        public BrowserReadText sandbox(String v) { sandbox = v; return this; }
        public BrowserReadText target(Target v) { target = v; return this; }
        public BrowserReadText maxChars(long v) { maxChars = v; return this; }
        public BrowserReadText file(String v) { file = v; return this; }
    }

    public static final class BrowserWaitFor {
        private String sandbox, text, selector, url, ref, tab;
        private Boolean idle, gone;
        private Long timeoutMs;

        public BrowserWaitFor sandbox(String v) { sandbox = v; return this; }
        public BrowserWaitFor text(String v) { text = v; return this; }
        public BrowserWaitFor selector(String v) { selector = v; return this; }
        public BrowserWaitFor url(String v) { url = v; return this; }
        public BrowserWaitFor ref(String v) { ref = v; return this; }
        public BrowserWaitFor idle(boolean v) { idle = v; return this; }
        public BrowserWaitFor gone(boolean v) { gone = v; return this; }
        public BrowserWaitFor timeoutMs(long v) { timeoutMs = v; return this; }
        public BrowserWaitFor tab(String v) { tab = v; return this; }
    }

    public static final class BrowserDialog {
        private String sandbox, promptText, tab;
        private Boolean accept;

        public BrowserDialog sandbox(String v) { sandbox = v; return this; }
        public BrowserDialog accept(boolean v) { accept = v; return this; }
        public BrowserDialog promptText(String v) { promptText = v; return this; }
        public BrowserDialog tab(String v) { tab = v; return this; }
    }

    public static final class BrowserMedia {
        private String sandbox, op;
        private Target target;
        private Double time;

        public BrowserMedia sandbox(String v) { sandbox = v; return this; }
        public BrowserMedia target(Target v) { target = v; return this; }
        /** play, pause, seek, mute or unmute. */
        public BrowserMedia op(String v) { op = v; return this; }
        public BrowserMedia time(double v) { time = v; return this; }
    }

    public static final class BrowserAskHuman {
        private String sandbox, reason;
        private Long waitSecs;

        public BrowserAskHuman sandbox(String v) { sandbox = v; return this; }
        public BrowserAskHuman reason(String v) { reason = v; return this; }
        public BrowserAskHuman waitSecs(long v) { waitSecs = v; return this; }
    }

    /** Above the longest action timeout (30 min). */
    static final Duration TOOLBOX_ACT = Duration.ofMillis(1_830_000);
    /** The most one {@code read} answers; {@link ToolBoxes#download} reads in chunks of it. */
    public static final int TOOLBOX_READ_MAX = 1024 * 1024;

    /**
     * Tool boxes, over {@code /v1/tool-boxes}: one engine of a KIND (phase 1: {@code forma}, 3D
     * modeling) in a VM of its own, with state that outlives stop and start. A box is named
     * {@code "name"}, {@code "team/name"} or by its id. Actions go through the box's door:
     * {@code POST /door}, then {@code POST {url}/act/{action}}. A writing action needs a
     * {@code control} door, which only the box's one agent gets (403 {@code NOT_CONTROLLER} for
     * anyone else); an {@link ApiException} carries the {@code code} and {@code hint}.
     */
    public class ToolBoxes {
        /** The catalog: each kind's id, classes and whole manifest (actions with input schemas). */
        public String kinds() throws IOException, InterruptedException {
            return api("GET", "/v1/tool-kinds", null);
        }

        /** 201 with the box; it starts running unless {@code running(false)}. {@code fromBox} (with {@code fromSnapshot}, else its newest) clones. */
        public String create(CreateToolBox p) throws IOException, InterruptedException {
            String[] on = owned(need(p.box, "box"));
            return api("POST", "/v1/tool-boxes", new Json()
                .str("name", on[1]).str("kind", need(p.kind, "kind")).str("team", on[0])
                .str("class", p.boxClass).num("sizeGb", p.sizeGb).bool("running", p.running)
                .num("idleStopMinutes", p.idleStopMinutes).raw("from", fromOf(p.fromBox, p.fromSnapshot))
                .toString());
        }

        /** Either filter may be null. */
        public String list(String team, String kind) throws IOException, InterruptedException {
            return api("GET", "/v1/tool-boxes" + query("team", team, "kind", kind), null);
        }

        public String get(String box) throws IOException, InterruptedException {
            return api("GET", path(box, ""), null);
        }

        /** 202; its disk and snapshots go with it. The owner or a team admin only. */
        public String delete(String box) throws IOException, InterruptedException {
            return api("DELETE", path(box, ""), null);
        }

        /** 409 RUNNING_LIMIT past 2 running per owner. */
        public String start(String box) throws IOException, InterruptedException {
            return api("POST", path(box, "/start"), null);
        }

        public String stop(String box) throws IOException, InterruptedException {
            return api("POST", path(box, "/stop"), null);
        }

        /** A class or size applies at the next start; a size only grows. */
        public String patch(PatchToolBox p) throws IOException, InterruptedException {
            return api("PATCH", path(p.box, ""), new Json().num("idleStopMinutes", p.idleStopMinutes)
                .str("class", p.boxClass).num("sizeGb", p.sizeGb).toString());
        }

        /** Give control to {@code agent} ({@code token:<id16>} or {@code netgroup:<name>}); null frees it for the next agent that opens a control door. */
        public String handoff(String box, String agent) throws IOException, InterruptedException {
            return api("POST", path(box, "/handoff"), "{\"agent\":" + (agent == null ? "null" : quote(agent)) + "}");
        }

        /** "take": a person takes control of the box; "release" hands it back. */
        public String control(String box, String action) throws IOException, InterruptedException {
            return api("POST", path(box, "/control"), obj("action", need(action, "action")));
        }

        /** Move a stopped box to its kind's newest version (empties the journal). */
        public String upgrade(String box) throws IOException, InterruptedException {
            return api("POST", path(box, "/upgrade"), null);
        }

        /** {@code {url, token, expires_at, mode, embed_url?}}; {@code mode} is "view" or "control". */
        public String door(String box, String mode) throws IOException, InterruptedException {
            return api("POST", path(box, "/door"), obj("mode", need(mode, "mode")));
        }

        /** A view door's iframe-able live viewer at the gateway. */
        public String embedUrl(String box) throws IOException, InterruptedException {
            return embedUrl(new EmbedToolBox().box(box));
        }

        /**
         * An iframe-able live viewer of the box at the gateway (the token is in the URL fragment); mode
         * defaults to "view". It posts {@code {type: "kode:toolbox:ready"}} once it shows the box, then
         * {@code {type: "kode:toolbox:event", seq, action, ok, summary}} per action, to the parent page.
         */
        public String embedUrl(EmbedToolBox p) throws IOException, InterruptedException {
            String d = api("POST", path(p.box, "/door"), new Json().str("mode", or(p.mode, "view"))
                .bool("embed", true).num("ttlSecs", p.ttlSecs).toString());
            String url = text(JsonReader.parsed(d).get("embed_url"));
            if (url == null) throw new ApiException(502, "the door answer carried no embed_url");
            return url;
        }

        /** Run one action of the box's kind (or a built-in) through a control door; {@code inputJson} is a JSON object checked against its schema, or null. */
        public String act(String box, String action, String inputJson) throws IOException, InterruptedException {
            return through(box, "control", "POST", "/act/" + seg(need(action, "action")), inputJson == null ? "{}" : inputJson);
        }

        /** Forma: run Forma code against the scene; {@code out} paths are built, rendered and exported in the same call. Answers {@code {text, images: [{path, bytes, png?}]}}. */
        public String eval(EvalForma p) throws IOException, InterruptedException {
            return act(p.box, "eval", new Json().str("code", need(p.code, "code")).bool("strict", p.strict)
                .raw("out", p.out == null ? null : strings(p.out)).str("part", p.part).bool("scene", p.scene)
                .num("size", p.size).str("view", p.view).toString());
        }

        /** Forma: read the scene (invariants), one {@code part}, {@code lint}, or a language {@code topic}; writes nothing. */
        public String inspect(InspectForma p) throws IOException, InterruptedException {
            return act(p.box, "inspect", new Json().str("topic", p.topic).str("part", p.part).bool("lint", p.lint).toString());
        }

        /** Forma: scene checkpoints: checkpoint/rollback a {@code tag}, undo, or reset (also empties the journal). */
        public String tx(ToolBoxTx p) throws IOException, InterruptedException {
            return act(p.box, "tx", new Json().str("action", need(p.action, "action")).str("tag", p.tag).toString());
        }

        /** Forma: write the scene (or one {@code part}) to {@code path} or {@code paths} (.glb .step .stl .3mf .obj .svg .png); answers the paths written beside the action's answer. */
        public ExportResult export(ExportForma p) throws IOException, InterruptedException {
            String r = act(p.box, "export", new Json().str("path", p.path)
                .raw("paths", p.paths == null ? null : strings(p.paths)).str("part", p.part).bool("scene", p.scene)
                .num("size", p.size).str("view", p.view).toString());
            return new ExportResult(r, p.paths != null ? p.paths : p.path != null ? List.of(p.path) : List.of());
        }

        /** The entries of a directory under {@code files/} (the root when null): {@code {files: [{name, dir, size}]}}. */
        public String files(String box, String path) throws IOException, InterruptedException {
            return through(box, "view", "POST", "/act/files", obj("path", path));
        }

        /** At most {@code length} (up to 1 MiB) bytes of a file from {@code offset}: {@code {text}} when UTF-8, else {@code {base64}}. */
        public String read(ToolBoxFile p) throws IOException, InterruptedException {
            return through(p.box, "view", "POST", "/act/read", readBody(p.path, p.offset, p.length));
        }

        /** Write text (at most 1 MiB) to a file under {@code files/}: {@code {written}}. */
        public String write(ToolBoxFile p) throws IOException, InterruptedException {
            return through(p.box, "control", "POST", "/act/write",
                obj("path", need(p.path, "path"), "content", need(p.content, "content")));
        }

        /** The kind's manifest, the engine's own descriptions and the built-ins. */
        public String describe(String box) throws IOException, InterruptedException {
            return through(box, "view", "GET", "/describe", null);
        }

        /** A whole file's bytes, read through {@code read} 1 MiB at a time over one view door. */
        public byte[] download(String box, String path) throws IOException, InterruptedException {
            Ide ide = ide(door(box, "view"));
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            while (true) {
                Map<String, Object> r = JsonReader.parsed(
                    ide.send("POST", "/act/read", readBody(need(path, "path"), (long) out.size(), (long) TOOLBOX_READ_MAX)));
                Object b64 = r.get("base64");
                byte[] b = b64 != null
                    ? java.util.Base64.getDecoder().decode(b64.toString())
                    : text(r.get("text")) == null ? new byte[0] : text(r.get("text")).getBytes(StandardCharsets.UTF_8);
                out.write(b, 0, b.length);
                if (b.length < TOOLBOX_READ_MAX) return out.toByteArray();
            }
        }

        /** The box's recent actions (the last 200), read through the api. */
        public String history(String box) throws IOException, InterruptedException {
            return api("GET", path(box, "/history"), null);
        }

        /** Newest first. */
        public String snapshots(String box) throws IOException, InterruptedException {
            return api("GET", path(box, "/snapshots"), null);
        }

        /** 202 {@code {snapshot, version}}; a running box is 409: stop it first. {@code message} may be null. */
        public String takeSnapshot(String box, String message) throws IOException, InterruptedException {
            return api("POST", path(box, "/snapshots"), obj("message", message));
        }

        /** A stopped box's disk goes back to {@code snapshot} (a version or an id) before its next start. */
        public String restore(String box, String snapshot) throws IOException, InterruptedException {
            return api("POST", path(box, "/restore"), fromBody(snapshot));
        }

        private String through(String box, String mode, String method, String path, String body)
                throws IOException, InterruptedException {
            return ide(door(box, mode)).send(method, path, body);
        }

        private Ide ide(String door) throws ApiException {
            Map<String, Object> d = JsonReader.parsed(door);
            Ide ide = new Ide(new IdeOptions().url(text(d.get("url"))).token(text(d.get("token"))));
            ide.timeout = TOOLBOX_ACT;
            return ide;
        }

        private String readBody(String path, Long offset, Long length) {
            return new Json().str("path", need(path, "path")).num("offset", offset).num("length", length).toString();
        }

        private String path(String box, String tail) {
            return at("/v1/tool-boxes/", need(box, "box"), tail);
        }
    }

    /** {@link ToolBoxes#export}'s answer: the action's raw JSON and the files it wrote, relative to the box's {@code files/} (as download and read take them). */
    public static final class ExportResult {
        public final String json;
        public final List<String> paths;

        ExportResult(String json, List<String> paths) {
            this.json = json;
            this.paths = paths;
        }
    }

    public static final class CreateToolBox {
        private String box, kind, boxClass, fromBox, fromSnapshot;
        private Long sizeGb, idleStopMinutes;
        private Boolean running;

        public CreateToolBox box(String v) { box = v; return this; }
        public CreateToolBox kind(String v) { kind = v; return this; }
        /** The kind's machine class (the wire field {@code class}). */
        public CreateToolBox boxClass(String v) { boxClass = v; return this; }
        public CreateToolBox sizeGb(long v) { sizeGb = v; return this; }
        public CreateToolBox running(boolean v) { running = v; return this; }
        public CreateToolBox idleStopMinutes(long v) { idleStopMinutes = v; return this; }
        public CreateToolBox fromBox(String v) { fromBox = v; return this; }
        public CreateToolBox fromSnapshot(String v) { fromSnapshot = v; return this; }
    }

    public static final class PatchToolBox {
        private String box, boxClass;
        private Long sizeGb, idleStopMinutes;

        public PatchToolBox box(String v) { box = v; return this; }
        public PatchToolBox boxClass(String v) { boxClass = v; return this; }
        public PatchToolBox sizeGb(long v) { sizeGb = v; return this; }
        public PatchToolBox idleStopMinutes(long v) { idleStopMinutes = v; return this; }
    }

    public static final class EmbedToolBox {
        private String box, mode;
        private Long ttlSecs;

        public EmbedToolBox box(String v) { box = v; return this; }
        /** "view" (the default) or "control". */
        public EmbedToolBox mode(String v) { mode = v; return this; }
        public EmbedToolBox ttlSecs(long v) { ttlSecs = v; return this; }
    }

    /** {@link ToolBoxes#eval}: {@code view} is quad, front, back, right, left, top or iso. */
    public static final class EvalForma {
        private String box, code, part, view;
        private Boolean strict, scene;
        private List<String> out;
        private Long size;

        public EvalForma box(String v) { box = v; return this; }
        public EvalForma code(String v) { code = v; return this; }
        public EvalForma strict(boolean v) { strict = v; return this; }
        public EvalForma out(String... v) { out = Arrays.asList(v); return this; }
        public EvalForma part(String v) { part = v; return this; }
        public EvalForma scene(boolean v) { scene = v; return this; }
        public EvalForma size(long v) { size = v; return this; }
        public EvalForma view(String v) { view = v; return this; }
    }

    public static final class InspectForma {
        private String box, topic, part;
        private Boolean lint;

        public InspectForma box(String v) { box = v; return this; }
        public InspectForma topic(String v) { topic = v; return this; }
        public InspectForma part(String v) { part = v; return this; }
        public InspectForma lint(boolean v) { lint = v; return this; }
    }

    /** {@link ToolBoxes#tx}: {@code action} is checkpoint, rollback, undo or reset. */
    public static final class ToolBoxTx {
        private String box, action, tag;

        public ToolBoxTx box(String v) { box = v; return this; }
        public ToolBoxTx action(String v) { action = v; return this; }
        public ToolBoxTx tag(String v) { tag = v; return this; }
    }

    public static final class ExportForma {
        private String box, path, part, view;
        private List<String> paths;
        private Boolean scene;
        private Long size;

        public ExportForma box(String v) { box = v; return this; }
        public ExportForma path(String v) { path = v; return this; }
        public ExportForma paths(String... v) { paths = Arrays.asList(v); return this; }
        public ExportForma part(String v) { part = v; return this; }
        public ExportForma scene(boolean v) { scene = v; return this; }
        public ExportForma size(long v) { size = v; return this; }
        public ExportForma view(String v) { view = v; return this; }
    }

    /** {@link ToolBoxes#read} (box, path, offset, length) and {@link ToolBoxes#write} (box, path, content). */
    public static final class ToolBoxFile {
        private String box, path, content;
        private Long offset, length;

        public ToolBoxFile box(String v) { box = v; return this; }
        public ToolBoxFile path(String v) { path = v; return this; }
        public ToolBoxFile offset(long v) { offset = v; return this; }
        public ToolBoxFile length(long v) { length = v; return this; }
        public ToolBoxFile content(String v) { content = v; return this; }
    }

    /**
     * An owner's named secrets, over {@code /v1/secrets}. A value goes in and never comes back:
     * {@code list} answers names with who and when. Reference one from a workspace env as
     * {@code "${{ secrets.NAME }}"}. {@code scope} is "mine" (the default: your own secret in the
     * team {@code owner}, or your personal one for your own handle) or "team" (the team's shared
     * secret; needs an admin).
     */
    public class Secrets {
        public void set(String owner, String name, String value) throws IOException, InterruptedException {
            set(owner, name, value, "mine");
        }

        public void set(String owner, String name, String value, String scope) throws IOException, InterruptedException {
            api("PUT", secretPath(owner, scope, need(name, "name")), "{\"value\":" + quote(need(value, "value")) + "}");
        }

        public String list(String owner) throws IOException, InterruptedException {
            return list(owner, "mine");
        }

        public String list(String owner, String scope) throws IOException, InterruptedException {
            return api("GET", secretPath(owner, scope, null), null);
        }

        /** A 409 while a workspace or environment still references it; the body names them. */
        public void delete(String owner, String name) throws IOException, InterruptedException {
            delete(owner, name, "mine");
        }

        public void delete(String owner, String name, String scope) throws IOException, InterruptedException {
            api("DELETE", secretPath(owner, scope, need(name, "name")), null);
        }

        private String secretPath(String owner, String scope, String name) {
            if (!"mine".equals(scope) && !"team".equals(scope)) {
                throw new IllegalArgumentException("scope is \"mine\" or \"team\", got " + scope);
            }
            return "/v1/secrets/" + seg(need(owner, "owner")) + ("mine".equals(scope) ? "/mine" : "")
                + (name == null ? "" : "/" + seg(name));
        }
    }

    /** The provider accounts linked to an owner, over {@code /v1/connectors}. */
    public class Connectors {
        /** Connectors by name; a non-null {@code owner} (a handle or team slug) replaces your own. */
        public String list(String owner) throws IOException, InterruptedException {
            return api("GET", "/v1/connectors" + query("owner", owner), null);
        }

        /** Remove a connector (204); a team's needs an admin. */
        public void delete(String name) throws IOException, InterruptedException {
            api("DELETE", "/v1/connectors/" + seg(need(name, "name")), null);
        }
    }

    /**
     * The btrfs volumes behind workspaces and environments: their snapshots, restore targets,
     * and the deletes — over {@code /v1/volumes}.
     */
    public class Volumes {
        /**
         * Any filter may be unset: kind is "workspace" or "environment", owner a handle or team
         * slug, label keeps the volumes that carry it.
         */
        public String list(ListVolumes p) throws IOException, InterruptedException {
            return api("GET", "/v1/volumes" + query("kind", p.kind, "owner", p.owner, "label", p.label), null);
        }

        /** A volume by its id, named or not: its disks and its snapshots, newest first. */
        public String getById(String volume) throws IOException, InterruptedException {
            return api("GET", "/v1/volumes/" + seg(volume), null);
        }

        /**
         * Refused (409) for a sync point or a running worktree's base; deleting a detached
         * volume's last snapshot deletes the volume.
         */
        public String deleteSnapshot(DeleteSnapshot p) throws IOException, InterruptedException {
            String volume = need(p.volume, "volume"), snapshot = need(p.snapshot, "snapshot");
            return api("DELETE", "/v1/volumes/" + seg(volume) + "/snapshots/" + seg(snapshot), null);
        }

        /** Takes a DETACHED volume (by id) with all its snapshots; refused while a working copy remains. */
        public String deleteById(String volume) throws IOException, InterruptedException {
            return api("DELETE", "/v1/volumes/" + seg(need(volume, "volume")), null);
        }

        /**
         * One named volume; {@code owner} is your handle or a team slug. It carries
         * {@code description}, {@code labels} and {@code tags} (each tag with the number of the
         * snapshot it is on).
         */
        public String get(String owner, String name) throws IOException, InterruptedException {
            return api("GET", named(owner, name, ""), null);
        }

        /**
         * Set or clear the description and the labels; an unset field is left as it is, ""
         * removes the description and no labels removes the labels. Answers the volume.
         */
        public String describe(DescribeVolume p) throws IOException, InterruptedException {
            return api("PATCH", named(p.owner, p.name, ""), new Json()
                .str("description", p.description)
                .raw("labels", p.labels == null ? null : strings(p.labels)).toString());
        }

        /**
         * Put {@code tag} on a snapshot, or move it there: give {@code version} (the snapshot
         * number) or {@code snapshot} (a snapshot id), not both.
         * Answers the volume.
         */
        public String setTag(SetTag p) throws IOException, InterruptedException {
            return api("PUT", named(p.owner, p.name, "/tags/" + seg(need(p.tag, "tag"))), new Json()
                .num("version", p.version).str("snapshot", p.snapshot).toString());
        }

        /** Remove a tag (204); its snapshot stays. */
        public String deleteTag(String owner, String name, String tag) throws IOException, InterruptedException {
            return api("DELETE", named(owner, name, "/tags/" + seg(need(tag, "tag"))), null);
        }

        /** The storage commits of a named volume, newest first; each row carries the {@code tags} on it. */
        public String versions(String owner, String name) throws IOException, InterruptedException {
            return api("GET", named(owner, name, "/versions"), null);
        }

        /** Delete a named volume and every snapshot on it (204); the name is free again. */
        public String delete(String owner, String name) throws IOException, InterruptedException {
            return api("DELETE", named(owner, name, ""), null);
        }

        /**
         * Delete storage commit {@code n} (204); deleting the last one deletes the volume. A
         * tagged snapshot is refused (409).
         */
        public String deleteVersion(String owner, String name, int n) throws IOException, InterruptedException {
            return api("DELETE", named(owner, name, "/versions/" + n), null);
        }

        private String named(String owner, String name, String tail) {
            return "/v1/volumes/" + seg(need(owner, "owner")) + "/" + seg(need(name, "name")) + tail;
        }
    }

    // ── volume params ──────────────────────────────────────────────────────

    public static final class ListVolumes {
        private String kind, owner, label;

        public ListVolumes kind(String v) { kind = v; return this; }
        public ListVolumes owner(String v) { owner = v; return this; }
        public ListVolumes label(String v) { label = v; return this; }
    }

    /** {@link Volumes#describe}: {@code owner} and {@code name} are required. */
    public static final class DescribeVolume {
        private String owner, name, description;
        private List<String> labels;

        public DescribeVolume owner(String v) { owner = v; return this; }
        public DescribeVolume name(String v) { name = v; return this; }
        public DescribeVolume description(String v) { description = v; return this; }
        public DescribeVolume labels(String... v) { labels = Arrays.asList(v); return this; }
    }

    /** {@link Volumes#setTag}: {@code owner}, {@code name}, {@code tag} and one of {@code version} or {@code snapshot}. */
    public static final class SetTag {
        private String owner, name, tag, snapshot;
        private Long version;

        public SetTag owner(String v) { owner = v; return this; }
        public SetTag name(String v) { name = v; return this; }
        public SetTag tag(String v) { tag = v; return this; }
        public SetTag version(long v) { version = v; return this; }
        public SetTag snapshot(String v) { snapshot = v; return this; }
    }

    public static final class DeleteSnapshot {
        private String volume, snapshot;

        public DeleteSnapshot volume(String v) { volume = v; return this; }
        public DeleteSnapshot snapshot(String v) { snapshot = v; return this; }
    }

    /**
     * Throwaway capsules, over {@code /v1/capsules}: one isolated machine that runs ONE command
     * ({@code cmd}) and ends when it exits or after its own timeout. A capsule is named by its id.
     * Unlike most modules these calls hand back a {@link CapsuleHandle}, because a capsule is
     * waited on, not read once; it still exposes its raw JSON.
     *
     * <pre>
     *   Kloudlite.CapsuleHandle sb = kl.capsules().create(new Kloudlite.CreateCapsule()
     *       .cmd(List.of("python3", "-c", "print(6 * 7)")).packages("python3"));
     *   Integer code = sb.waitFor(null);
     *   System.out.print(sb.logs());
     * </pre>
     */
    public class Capsules {
        /** Returns at once (202), the capsule usually still {@code pending}. */
        public CapsuleHandle create(CreateCapsule p) throws IOException, InterruptedException {
            return new CapsuleHandle(api("POST", "/v1/capsules", p.body()));
        }

        /** One capsule by id (a name does not resolve). */
        public CapsuleHandle get(String capsule) throws IOException, InterruptedException {
            return new CapsuleHandle(api("GET", "/v1/capsules/" + seg(need(capsule, "capsule")), null));
        }

        /** ONE page of the caller's capsules, newest first; a non-null team scopes to that team. {@link #listPage} picks the page. */
        public List<CapsuleHandle> list(String team) throws IOException, InterruptedException {
            return listPage(new ListCapsules().team(team)).capsules;
        }

        /** A page ({@code limit} 1..=200, default 50) and the cursor of the next one. */
        public CapsulePage listPage(ListCapsules p) throws IOException, InterruptedException {
            HttpResponse<String> resp = exchange("GET", "/v1/capsules"
                + query("team", p.team, "limit", p.limit == null ? null : p.limit.toString(), "cursor", p.cursor),
                null, "application/json", Duration.ofSeconds(30));
            List<CapsuleHandle> out = new ArrayList<>();
            List<String> docs;
            try {
                docs = JsonReader.elements(resp.body());
            } catch (IllegalArgumentException e) {
                throw new ApiException(502, "the capsule listing was not a JSON array");
            }
            for (String doc : docs) out.add(new CapsuleHandle(doc));
            return new CapsulePage(out, resp.headers().firstValue("X-Next-Cursor").orElse(null));
        }

        /**
         * One command in a fresh capsule: create, wait for it to exit, read the output, and
         * terminate — ALWAYS, also when anything before it failed (a failed terminate surfaces
         * beside, never instead of, the failure that came first). The capsule keeps one stream,
         * so {@code stdout} holds the output and error output together and {@code stderr} is "".
         */
        public RunResult run(RunCapsule p) throws IOException, InterruptedException {
            // A command allowed longer than the capsule's default lifetime must not be cut by it:
            // the capsule outlives the wait by a minute, within the server's 10 s..24 h.
            if (p.timeout != null && !p.timeout.isZero()) {
                long secs = Math.min(86_400, Math.max(10, (p.timeout.toMillis() + 999) / 1000 + 60));
                p.create.timeout(Duration.ofSeconds(secs));
            }
            CapsuleHandle sb = create(p.create);
            Throwable failed = null;
            try {
                Integer code = sb.waitFor(p.timeout);
                return new RunResult(code, sb.logs(), "", sb.id());
            } catch (Throwable t) {
                failed = t;
                throw t;
            } finally {
                try {
                    sb.terminate();
                } catch (IOException | InterruptedException | RuntimeException e) {
                    if (failed == null) throw e;
                    failed.addSuppressed(e);
                }
            }
        }
    }

    /** What {@link Capsules#listPage} answers: the page and the {@code X-Next-Cursor} for the next (null on the last). */
    public static final class CapsulePage {
        public final List<CapsuleHandle> capsules;
        public final String nextCursor;

        CapsulePage(List<CapsuleHandle> capsules, String nextCursor) {
            this.capsules = capsules;
            this.nextCursor = nextCursor;
        }
    }

    /**
     * One capsule: the doc as last read ({@link #json}, with {@link #id}, {@link #phase} —
     * {@code pending|starting|running|terminated} — and, once terminated, {@link #reason} and
     * {@link #exitCode}). Nothing re-reads it behind the caller's back except the waits;
     * {@link #refresh} does.
     */
    public final class CapsuleHandle {
        private volatile String json;
        private volatile Map<String, Object> doc;

        CapsuleHandle(String json) throws ApiException {
            set(json);
        }

        private void set(String raw) throws ApiException {
            Map<String, Object> d = JsonReader.parsed(raw);
            if (text(d.get("id")) == null) throw new ApiException(502, "the answer named no capsule id");
            doc = d;
            json = raw;
        }

        public String id() { return text(doc.get("id")); }
        public String phase() { return text(doc.get("phase")); }
        /** Terminated, Timeout, Idle, Exited, Failed, Unplaceable, SourceGone, Lost or EnvironmentGone; null until terminated. */
        public String reason() { return text(doc.get("reason")); }
        public String message() { return text(doc.get("message")); }
        /** The command's exit code; null until it has exited (and when the capsule ended some other way). */
        public Integer exitCode() {
            Long c = longOf(doc.get("exit_code"));
            return c == null ? null : (Integer) c.intValue();
        }
        /** The doc's raw JSON, as the server last answered it. */
        public String json() { return json; }

        /** Re-read the doc; returns this handle. */
        public CapsuleHandle refresh() throws IOException, InterruptedException {
            set(api("GET", path(""), null));
            return this;
        }

        /** {@link #waitRunning(Duration)} with the default limit of two minutes. */
        public CapsuleHandle waitRunning() throws IOException, InterruptedException {
            return waitRunning(Duration.ofSeconds(120));
        }

        /**
         * Poll until {@code running} (0.5 s, backing off to 2 s). A capsule that ends instead is an
         * {@link ApiException} (409) naming its reason; the limit passing is an
         * {@link HttpTimeoutException}. A null or zero limit waits as long as it takes.
         */
        public CapsuleHandle waitRunning(Duration timeout) throws IOException, InterruptedException {
            long deadline = deadline(timeout);
            for (long pause = 500; ; pause = nap(deadline, pause)) {
                refresh();
                if ("running".equals(phase())) return this;
                if ("terminated".equals(phase())) throw ended();
                if (expired(deadline)) {
                    throw new HttpTimeoutException("capsule " + id() + " was not running within " + timeout);
                }
            }
        }

        /** The main process's output (stdout and stderr together): live while it runs, the last 256 KiB after. 409 while there is none yet. */
        public String logs() throws IOException, InterruptedException {
            return logs(false);
        }

        /** {@code follow} true holds until the process ends. */
        public String logs(boolean follow) throws IOException, InterruptedException {
            return exchange("GET", path("/logs") + (follow ? "?follow=true" : ""), null, "text/plain",
                follow ? null : Duration.ofSeconds(30)).body();
        }

        /** Not in this SDK: {@code GET /v1/capsules/{id}/attach} is a WebSocket and this client uses only the JDK. */
        public void attach() {
            throw new UnsupportedOperationException("capsule attach is a WebSocket and is not in the Java SDK");
        }

        /** Stop it for good (202, or 200 if already ended); the record stays until {@link #delete}. Returns this handle. */
        public CapsuleHandle terminate() throws IOException, InterruptedException {
            String raw = api("POST", path("/terminate"), null);
            if (raw != null && !raw.isBlank()) set(raw);
            return this;
        }

        /** {@link #waitFor(Duration)} with no limit. */
        public Integer waitFor() throws IOException, InterruptedException {
            return waitFor(null);
        }

        /**
         * Block until it has ended and answer its exit code (null when it ended some other way
         * than the command exiting; {@link #reason} says how). Waits in steps of at most 20 s, the
         * most the api holds one open; a null or zero limit waits as long as it takes and the
         * limit passing is an {@link HttpTimeoutException}.
         */
        public Integer waitFor(Duration timeout) throws IOException, InterruptedException {
            long deadline = deadline(timeout);
            while (true) {
                long left = Math.min(20_000, remainingMs(deadline));
                if (left <= 0) {
                    throw new HttpTimeoutException("capsule " + id() + " still " + phase() + " after " + timeout);
                }
                Map<String, Object> out = JsonReader.parsed(api("POST", path("/wait"),
                    new Json().num("timeout_ms", left).toString()));
                Map<String, Object> merged = new LinkedHashMap<>(doc);
                for (String k : new String[] {"phase", "reason", "exit_code", "message"}) {
                    if (out.containsKey(k)) merged.put(k, out.get(k));
                }
                doc = merged;
                json = JsonReader.write(merged);
                if ("terminated".equals(phase())) return exitCode();
            }
        }

        /** Delete the record (204); a capsule still running dies with it. */
        public void delete() throws IOException, InterruptedException {
            api("DELETE", path(""), null);
        }

        String path(String tail) {
            return "/v1/capsules/" + seg(id()) + tail;
        }

        private ApiException ended() {
            String msg = message();
            return new ApiException(409, "capsule " + id() + " is terminated (" + or(reason(), "no reason given") + ")"
                + (msg == null || msg.isEmpty() ? "" : ": " + msg));
        }
    }

    // ── capsule params ─────────────────────────────────────────────────────

    /**
     * {@link Capsules#create}: {@code cmd} is required, every other field optional, an unset one
     * being the server's default (a 300 s timeout, 1 core, 2 GB of memory, 10 GB of disk, the
     * internet reachable). {@code fromWorkspace} is an id, a name or "team/name";
     * {@code fromSnapshot} a volume name, {@code name@N} or snapshot id (exclusive with it).
     */
    public static final class CreateCapsule {
        private String image, fromWorkspace, fromSnapshot, team, network;
        private List<String> cmd, packages;
        private Boolean tty, stdin;
        private Duration timeout;
        private Map<String, String> env;
        private Long cpu, memoryGb, diskGb;

        /** The program, then its arguments: a non-empty list. */
        public CreateCapsule cmd(List<String> argv) { cmd = argv; return this; }
        public CreateCapsule image(String v) { image = v; return this; }
        /** nixpkgs attributes, optionally pinned ({@code attr@version}). */
        public CreateCapsule packages(String... v) { packages = Arrays.asList(v); return this; }
        public CreateCapsule fromWorkspace(String v) { fromWorkspace = v; return this; }
        public CreateCapsule fromSnapshot(String v) { fromSnapshot = v; return this; }
        public CreateCapsule team(String v) { team = v; return this; }
        /** Run the command on a pty. */
        public CreateCapsule tty(boolean v) { tty = v; return this; }
        /** Keep input open for {@code attach}. */
        public CreateCapsule stdin(boolean v) { stdin = v; return this; }
        /** The capsule's whole lifetime (10 s..24 h), sent in whole seconds (rounded up). */
        public CreateCapsule timeout(Duration v) { timeout = v; return this; }
        /** "internet" or "none". */
        public CreateCapsule network(String v) { network = v; return this; }
        public CreateCapsule env(Map<String, String> v) { env = v; return this; }
        public CreateCapsule cpu(int cores) { cpu = (long) cores; return this; }
        public CreateCapsule memoryGb(int v) { memoryGb = (long) v; return this; }
        public CreateCapsule diskGb(int v) { diskGb = (long) v; return this; }

        String body() {
            if (cmd == null || cmd.isEmpty()) {
                throw new IllegalArgumentException(
                    "cmd is required: the program and its arguments as a non-empty list of strings");
            }
            return new Json()
                .raw("cmd", strings(cmd))
                .str("image", image)
                .raw("packages", packages == null ? null : strings(packages))
                .str("from_workspace", fromWorkspace)
                .str("from_snapshot", fromSnapshot)
                .str("team", team)
                .bool("tty", tty)
                .bool("stdin", stdin)
                .num("timeout_secs", seconds(timeout))
                .str("network", network)
                .raw("env", env == null ? null : stringMap(env))
                .num("cpu", cpu)
                .num("memory_gb", memoryGb)
                .num("disk_gb", diskGb)
                .toString();
        }
    }

    /** {@link Capsules#listPage}: every field optional; {@code limit} is 1..=200. */
    public static final class ListCapsules {
        private String team, cursor;
        private Integer limit;

        public ListCapsules team(String v) { team = v; return this; }
        public ListCapsules limit(int v) { limit = v; return this; }
        public ListCapsules cursor(String v) { cursor = v; return this; }
    }

    /**
     * {@link Capsules#run}: the command ({@code cmd} required), how long to wait for it
     * ({@code timeout}; unset waits until it exits, and a set one also sizes the capsule's own
     * lifetime to cover it plus a minute), and every other {@link CreateCapsule} field.
     */
    public static final class RunCapsule {
        private final CreateCapsule create = new CreateCapsule();
        private Duration timeout;

        public RunCapsule cmd(List<String> argv) { create.cmd(argv); return this; }
        public RunCapsule timeout(Duration v) { timeout = v; return this; }
        public RunCapsule image(String v) { create.image(v); return this; }
        public RunCapsule packages(String... v) { create.packages(v); return this; }
        public RunCapsule fromWorkspace(String v) { create.fromWorkspace(v); return this; }
        public RunCapsule fromSnapshot(String v) { create.fromSnapshot(v); return this; }
        public RunCapsule team(String v) { create.team(v); return this; }
        public RunCapsule tty(boolean v) { create.tty(v); return this; }
        public RunCapsule stdin(boolean v) { create.stdin(v); return this; }
        public RunCapsule network(String v) { create.network(v); return this; }
        public RunCapsule env(Map<String, String> v) { create.env(v); return this; }
        public RunCapsule cpu(int cores) { create.cpu(cores); return this; }
        public RunCapsule memoryGb(int v) { create.memoryGb(v); return this; }
        public RunCapsule diskGb(int v) { create.diskGb(v); return this; }
    }

    /** What {@link Capsules#run} answers; {@link #toString} is its JSON. */
    public static final class RunResult {
        /** Null when the capsule ended some other way than the command exiting. */
        public final Integer exitCode;
        /** The output and the error output together. */
        public final String stdout;
        /** Always "": the capsule keeps one stream. */
        public final String stderr;
        /** The capsule's id — already terminated. */
        public final String capsule;

        RunResult(Integer exitCode, String stdout, String stderr, String capsule) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
            this.capsule = capsule;
        }

        @Override
        public String toString() {
            return new Json().raw("exit_code", exitCode == null ? "null" : exitCode.toString())
                .str("stdout", stdout).str("stderr", stderr).str("capsule", capsule).toString();
        }
    }

    /**
     * Pipelines, over {@code /v1/pipelines}: a JSON definition stored as numbered versions; a run
     * executes one version, each job in its own capsule. Definitions and documents travel as raw
     * JSON strings. {@link #run}, {@link #runs} and {@link #getRun} hand back {@link Run} handles.
     *
     * <pre>
     *   Kloudlite.Run run = kl.pipelines().run(new Kloudlite.RunPipeline()
     *       .owner("acme").pipeline("test").input("target", "staging"));
     *   try (Stream&lt;String&gt; log = run.follow("test")) { log.forEach(System.out::print); }
     *   String state = run.waitFor(); // "success"
     * </pre>
     */
    public class Pipelines {
        private String base(String owner, String name) {
            return "/v1/pipelines/" + seg(need(owner, "owner")) + (name == null ? "" : "/" + seg(name));
        }

        /**
         * Save {@code definition} (JSON; its {@code name} is the pipeline's) as version 1. A webhook
         * trigger's URL is in the answer's {@code webhookUrl}, this once. 409 if the name exists.
         */
        public String create(String owner, String definition) throws IOException, InterruptedException {
            return api("POST", base(owner, null), need(definition, "definition"));
        }

        /**
         * Replace the definition: a changed one is the next version, an equal one saves nothing.
         * To roll back, send an old definition. A concurrent save is an {@link ApiException} 409
         * ("changed; retry").
         */
        public String update(String owner, String name, String definition) throws IOException, InterruptedException {
            return api("PUT", base(owner, need(name, "name")), need(definition, "definition"));
        }

        /** {@code owner}'s pipelines by name: {@code [{name, latestVersion, updatedAtMs, triggers}]}. */
        public String list(String owner) throws IOException, InterruptedException {
            return api("GET", base(owner, null), null);
        }

        /** {@link #get(String, String, int)} of the latest version. */
        public String get(String owner, String name) throws IOException, InterruptedException {
            return api("GET", base(owner, need(name, "name")), null);
        }

        /** The pipeline document of {@code version}, {@code definition} included. */
        public String get(String owner, String name, int version) throws IOException, InterruptedException {
            return api("GET", base(owner, need(name, "name")) + query("version", Integer.toString(version)), null);
        }

        /** The versions, oldest first: {@code [{version, createdBy, createdAtMs, definitionSha256}]}. */
        public String versions(String owner, String name) throws IOException, InterruptedException {
            return api("GET", base(owner, need(name, "name")) + "/versions", null);
        }

        /** Delete the pipeline and its versions; finished runs stay. 409 while a run is queued or running. */
        public void delete(String owner, String name) throws IOException, InterruptedException {
            api("DELETE", base(owner, need(name, "name")), null);
        }

        /** Delete one version; 409 for the latest or one a queued or running run uses. */
        public void deleteVersion(String owner, String name, int version) throws IOException, InterruptedException {
            api("DELETE", base(owner, need(name, "name")) + "/versions/" + version, null);
        }

        /** A new webhook secret; the old URL stops at once. {@code {webhookUrl}}, shown only here. */
        public String rotateWebhook(String owner, String name) throws IOException, InterruptedException {
            return api("POST", base(owner, need(name, "name")) + "/webhook/rotate", null);
        }

        /**
         * Start a run by hand and answer it at once (202), {@code queued}. A version that cannot
         * run is an {@link ApiException} 422 whose message lists every reason, and nothing is
         * recorded.
         */
        public Run run(RunPipeline p) throws IOException, InterruptedException {
            String body = p.body();
            return new Run(api("POST", base(p.owner, need(p.pipeline, "pipeline")) + "/runs", body));
        }

        /** The pipeline's runs, newest first. */
        public List<Run> runs(ListRuns p) throws IOException, InterruptedException {
            String limit = p.limit == null ? null : p.limit.toString();
            String raw = api("GET", base(p.owner, need(p.pipeline, "pipeline")) + "/runs" + query("limit", limit), null);
            List<String> docs;
            try {
                docs = JsonReader.elements(raw);
            } catch (IllegalArgumentException e) {
                throw new ApiException(502, "the run listing was not a JSON array");
            }
            List<Run> out = new ArrayList<>();
            for (String doc : docs) out.add(new Run(doc));
            return out;
        }

        /** One run by its id ("1760400000000-0a1b2c"). */
        public Run getRun(GetRun p) throws IOException, InterruptedException {
            String run = need(p.run, "run");
            return new Run(api("GET", base(p.owner, need(p.pipeline, "pipeline")) + "/runs/" + seg(run), null));
        }
    }

    /**
     * One pipeline run: the doc as last read ({@link #json}, with named readers for its fields;
     * {@link #state} is {@code queued|running|success|failure|cancelled}). Each of {@link #jobs}
     * is a map with key, job, matrix, needs, state ({@code pending|running|success|failure|
     * skipped|cancelled}), capsule, startedAtMs, finishedAtMs, exitCode, failedStep and detail;
     * {@link #logs} and {@link #follow} name one by its index or its key. Nothing re-reads the doc
     * behind the caller's back except {@link #waitFor}; {@link #refresh} does.
     */
    public final class Run {
        private volatile String json;
        private volatile Map<String, Object> doc;

        Run(String json) throws ApiException {
            set(json);
        }

        private void set(String raw) throws ApiException {
            Map<String, Object> d = JsonReader.parsed(raw);
            if (text(d.get("id")) == null || text(d.get("owner")) == null || text(d.get("pipeline")) == null) {
                throw new ApiException(502, "the answer named no run id, owner and pipeline");
            }
            doc = d;
            json = raw;
        }

        public String id() { return text(doc.get("id")); }
        /** Per owner and pipeline, from 1: the name people say out loud. */
        public Long number() { return longOf(doc.get("number")); }
        public String pipeline() { return text(doc.get("pipeline")); }
        public String owner() { return text(doc.get("owner")); }
        /** The version the run was planned from; it cannot change. */
        public Long pipelineVersion() { return longOf(doc.get("pipelineVersion")); }
        public String definitionSha256() { return text(doc.get("definitionSha256")); }
        /** manual, schedule, webhook or pipeline. */
        public String event() { return text(doc.get("event")); }
        @SuppressWarnings("unchecked")
        public Map<String, Object> inputs() {
            Object v = doc.get("inputs");
            return v instanceof Map ? (Map<String, Object>) v : Map.of();
        }
        /** As requested: a String, a Map {@code {clone: name}}, or null for the pipeline's own. */
        public Object environment() { return doc.get("environment"); }
        public String requestedBy() { return text(doc.get("requestedBy")); }
        public Long requestedAtMs() { return longOf(doc.get("requestedAtMs")); }
        public String state() { return text(doc.get("state")); }
        public boolean cancelRequested() { return Boolean.TRUE.equals(doc.get("cancelRequested")); }
        public Long startedAtMs() { return longOf(doc.get("startedAtMs")); }
        public Long finishedAtMs() { return longOf(doc.get("finishedAtMs")); }
        public String detail() { return text(doc.get("detail")); }
        @SuppressWarnings("unchecked")
        public List<Map<String, Object>> jobs() {
            Object v = doc.get("jobs");
            List<Map<String, Object>> out = new ArrayList<>();
            if (v instanceof List) for (Object j : (List<Object>) v) if (j instanceof Map) out.add((Map<String, Object>) j);
            return out;
        }
        /** The doc's raw JSON, as the server last answered it. */
        public String json() { return json; }

        /** Whether the run has ended (success, failure or cancelled) as of the last read. */
        public boolean done() {
            String st = state();
            return "success".equals(st) || "failure".equals(st) || "cancelled".equals(st);
        }

        /** Re-read the doc; returns this handle. */
        public Run refresh() throws IOException, InterruptedException {
            set(api("GET", path(""), null));
            return this;
        }

        /**
         * Ask it to stop: a queued run is cancelled at once, a running one once its worker has
         * ended its capsules — {@link #waitFor} sees it reach {@code cancelled}. Returns this handle.
         */
        public Run cancel() throws IOException, InterruptedException {
            set(api("POST", path("/cancel"), null));
            return this;
        }

        /** {@link #waitFor(WaitRun)} with no limit, polling every 5 s. */
        public String waitFor() throws IOException, InterruptedException {
            return waitFor(new WaitRun());
        }

        /**
         * Poll until the run has ended and answer its final state. An unset or zero timeout waits
         * as long as it takes; the limit passing is an {@link HttpTimeoutException}.
         */
        public String waitFor(WaitRun p) throws IOException, InterruptedException {
            long deadline = deadline(p.timeout);
            long poll = millisOr(p.poll, 5000);
            while (!done()) {
                refresh();
                if (done()) break;
                if (expired(deadline)) {
                    throw new HttpTimeoutException("run " + id() + " still " + state() + " after " + p.timeout);
                }
                Thread.sleep(Math.max(0, Math.min(poll, remainingMs(deadline))));
            }
            return state();
        }

        /** The job's whole log so far (combined stdout and stderr), every page of it; by index. */
        public String logs(int job) throws IOException, InterruptedException {
            return allLogs(index(job));
        }

        /** {@link #logs(int)} for the job whose key is {@code job} ("test (postgres16)"). */
        public String logs(String job) throws IOException, InterruptedException {
            return allLogs(index(job));
        }

        /** {@link #follow(FollowLogs)} for job {@code job} by index, polling every 5 s. */
        public Stream<String> follow(int job) {
            return follow(new FollowLogs().job(job));
        }

        /** {@link #follow(FollowLogs)} for the job whose key is {@code job}, polling every 5 s. */
        public Stream<String> follow(String job) {
            return follow(new FollowLogs().job(job));
        }

        /**
         * The job's log in chunks as it is written — from the first byte, polling while nothing new
         * has landed — ending once the job has ended and every byte was delivered. Lazy: each
         * page is read as the stream is consumed. A failure mid-stream is an
         * {@link UncheckedIOException}.
         */
        public Stream<String> follow(FollowLogs p) {
            int index = p.job instanceof Integer ? index((int) (Integer) p.job) : index((String) need(p.job, "job"));
            long poll = millisOr(p.poll, 5000);
            Iterator<String> it = new Iterator<>() {
                private long offset;
                private boolean end;
                private String ready;

                @Override
                public boolean hasNext() {
                    while (ready == null && !end) {
                        try {
                            Map<String, Object> page = page(index, offset);
                            String data = text(page.get("data"));
                            Long next = longOf(page.get("next"));
                            long to = next == null ? offset : next;
                            if (data != null && !data.isEmpty()) ready = data;
                            if (Boolean.TRUE.equals(page.get("complete"))) end = true;
                            else if (to <= offset) Thread.sleep(poll);
                            offset = Math.max(offset, to);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new UncheckedIOException(new InterruptedIOException("interrupted following run " + id()));
                        }
                    }
                    return ready != null;
                }

                @Override
                public String next() {
                    if (!hasNext()) throw new NoSuchElementException();
                    String chunk = ready;
                    ready = null;
                    return chunk;
                }
            };
            return StreamSupport.stream(Spliterators.spliteratorUnknownSize(it,
                Spliterator.ORDERED | Spliterator.NONNULL), false);
        }

        private String allLogs(int index) throws IOException, InterruptedException {
            StringBuilder out = new StringBuilder();
            for (long offset = 0; ; ) {
                Map<String, Object> page = page(index, offset);
                out.append(or(text(page.get("data")), ""));
                Long next = longOf(page.get("next"));
                long to = next == null ? offset : next;
                if (Boolean.TRUE.equals(page.get("complete")) || to <= offset) return out.toString();
                offset = to;
            }
        }

        /** {@code {data, next, complete, state}}: at most a page of the log from byte {@code offset}. */
        private Map<String, Object> page(int index, long offset) throws IOException, InterruptedException {
            return JsonReader.parsed(api("GET", path("/jobs/" + index + "/logs?offset=" + offset), null));
        }

        private int index(int job) {
            int n = jobs().size();
            if (job < 0 || job >= n) throw new IllegalArgumentException("run " + id() + " has " + n + " jobs, no job " + job);
            return job;
        }

        private int index(String key) {
            List<String> keys = new ArrayList<>();
            for (Map<String, Object> j : jobs()) keys.add(text(j.get("key")));
            int i = keys.indexOf(key);
            if (i < 0) throw new IllegalArgumentException("run " + id() + " has no job \"" + key + "\"; its jobs are " + keys);
            return i;
        }

        private String path(String tail) {
            return "/v1/pipelines/" + seg(owner()) + "/" + seg(pipeline()) + "/runs/" + seg(id()) + tail;
        }

        @Override
        public String toString() {
            return "Run " + owner() + "/" + pipeline() + "#" + number() + " " + state();
        }
    }

    // ── pipeline params ────────────────────────────────────────────────────

    /**
     * {@link Pipelines#run}: {@code owner} and {@code pipeline} required; {@code version} defaults to
     * the newest. {@code input} adds one input the pipeline declares. {@code environment} runs
     * every job that names none in that environment; {@code clone} instead in a per-run copy of
     * it, deleted when the run ends — one or the other.
     */
    public static final class RunPipeline {
        private String owner, pipeline, environment, clone;
        private Integer version;
        private Map<String, String> inputs;

        public RunPipeline owner(String v) { owner = v; return this; }
        public RunPipeline pipeline(String v) { pipeline = v; return this; }
        public RunPipeline version(int v) { version = v; return this; }
        /** Every input at once, replacing any set before. */
        public RunPipeline inputs(Map<String, String> v) { inputs = v == null ? null : new LinkedHashMap<>(v); return this; }
        public RunPipeline input(String key, String value) {
            if (inputs == null) inputs = new LinkedHashMap<>();
            inputs.put(need(key, "input key"), need(value, "input value"));
            return this;
        }
        public RunPipeline environment(String v) { environment = v; return this; }
        /** Run in a per-run copy of this environment, deleted when the run ends. */
        public RunPipeline clone(String v) { clone = v; return this; }

        String body() {
            need(owner, "owner");
            need(pipeline, "pipeline");
            if (environment != null && clone != null) {
                throw new IllegalArgumentException("pass environment or clone, not both");
            }
            return new Json()
                .raw("version", version == null ? null : version.toString())
                .raw("inputs", inputs == null ? null : stringMap(inputs))
                .raw("environment", clone != null ? obj("clone", clone) : environment == null ? null : quote(environment))
                .toString();
        }
    }

    /** {@link Pipelines#runs}: {@code owner} and {@code pipeline} required; {@code limit} is optional. */
    public static final class ListRuns {
        private String owner, pipeline;
        private Integer limit;

        public ListRuns owner(String v) { owner = v; return this; }
        public ListRuns pipeline(String v) { pipeline = v; return this; }
        public ListRuns limit(int v) { limit = v; return this; }
    }

    /** {@link Pipelines#getRun}: all three required. */
    public static final class GetRun {
        private String owner, pipeline, run;

        public GetRun owner(String v) { owner = v; return this; }
        public GetRun pipeline(String v) { pipeline = v; return this; }
        public GetRun run(String v) { run = v; return this; }
    }

    /** {@link Run#waitFor}: an unset {@code timeout} waits as long as it takes; {@code poll} defaults to 5 s. */
    public static final class WaitRun {
        private Duration timeout, poll;

        public WaitRun timeout(Duration v) { timeout = v; return this; }
        public WaitRun poll(Duration v) { poll = v; return this; }
    }

    /** {@link Run#follow}: {@code job} (its index or its key) required; {@code poll} defaults to 5 s. */
    public static final class FollowLogs {
        private Object job;
        private Duration poll;

        public FollowLogs job(int index) { job = index; return this; }
        public FollowLogs job(String key) { job = key; return this; }
        public FollowLogs poll(Duration v) { poll = v; return this; }
    }

    static Long longOf(Object v) {
        return v instanceof Number ? ((Number) v).longValue() : null;
    }

    static long millisOr(Duration d, long fallback) {
        return d == null || d.isZero() || d.isNegative() ? fallback : d.toMillis();
    }

    /** Whole seconds, rounded up so a sub-second limit is never sent as none. */
    static Long seconds(Duration d) {
        if (d == null) return null;
        long ms = d.toMillis();
        return (ms + 999) / 1000;
    }

    /** A {@link System#nanoTime} deadline; Long.MAX_VALUE stands for "no limit" (null or zero). */
    static long deadline(Duration d) {
        return d == null || d.isZero() || d.isNegative() ? Long.MAX_VALUE : System.nanoTime() + d.toNanos();
    }

    static long remainingMs(long deadline) {
        return deadline == Long.MAX_VALUE ? Long.MAX_VALUE : (deadline - System.nanoTime()) / 1_000_000;
    }

    static boolean expired(long deadline) {
        return deadline != Long.MAX_VALUE && deadline - System.nanoTime() <= 0;
    }

    /** Sleep {@code pause} (never past the deadline) and answer the next, doubled up to 2 s. */
    static long nap(long deadline, long pause) throws InterruptedException {
        long left = remainingMs(deadline);
        if (left > 0) Thread.sleep(Math.min(pause, left));
        return Math.min(pause * 2, 2000);
    }

    /** A scalar field as text: a string as is, a number in its plain spelling, null for absent or null. */
    static String text(Object v) {
        return v == null ? null : v.toString();
    }

    /**
     * Just enough of a JSON reader for the capsule handles, which must see a doc's phase and a
     * stream frame's data with every escape undone: objects become LinkedHashMaps, arrays Lists,
     * integers Longs, other numbers Doubles. Malformed input is an IllegalArgumentException.
     */
    static final class JsonReader {
        private final String s;
        private int i;

        private JsonReader(String s) {
            this.s = s;
        }

        /** A JSON object, or a 502 — the server answered something that is not one. */
        static Map<String, Object> parsed(String json) throws ApiException {
            try {
                JsonReader r = new JsonReader(json == null ? "" : json);
                Object v = r.value();
                r.ws();
                if (r.i != r.s.length() || !(v instanceof Map)) throw r.bad();
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) v;
                return m;
            } catch (IllegalArgumentException e) {
                throw new ApiException(502, "expected a JSON object, got " + json);
            }
        }

        /** The JSON text of a value parsed by this reader (maps, lists, strings, numbers, booleans, null). */
        static String write(Object v) {
            if (v == null) return "null";
            if (v instanceof String) return quote((String) v);
            if (v instanceof Map) {
                List<String> parts = new ArrayList<>();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) parts.add(quote((String) e.getKey()) + ":" + write(e.getValue()));
                return "{" + String.join(",", parts) + "}";
            }
            if (v instanceof List) {
                List<String> parts = new ArrayList<>();
                for (Object x : (List<?>) v) parts.add(write(x));
                return "[" + String.join(",", parts) + "]";
            }
            return v.toString();
        }

        /** Each element of a top-level array, as its own raw JSON text. */
        static List<String> elements(String json) {
            JsonReader r = new JsonReader(json);
            List<String> out = new ArrayList<>();
            r.ws();
            r.expect('[');
            r.ws();
            if (r.peek() == ']') {
                r.i++;
                return out;
            }
            while (true) {
                r.ws();
                int start = r.i;
                r.value();
                out.add(json.substring(start, r.i));
                r.ws();
                char c = r.take();
                if (c == ']') return out;
                if (c != ',') throw r.bad();
            }
        }

        private Object value() {
            ws();
            char c = peek();
            if (c == '{') {
                i++;
                Map<String, Object> m = new LinkedHashMap<>();
                ws();
                if (peek() == '}') {
                    i++;
                    return m;
                }
                while (true) {
                    ws();
                    expect('"');
                    String k = string();
                    ws();
                    expect(':');
                    m.put(k, value());
                    ws();
                    char d = take();
                    if (d == '}') return m;
                    if (d != ',') throw bad();
                }
            }
            if (c == '[') {
                i++;
                List<Object> a = new ArrayList<>();
                ws();
                if (peek() == ']') {
                    i++;
                    return a;
                }
                while (true) {
                    a.add(value());
                    ws();
                    char d = take();
                    if (d == ']') return a;
                    if (d != ',') throw bad();
                }
            }
            if (c == '"') {
                i++;
                return string();
            }
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String num = s.substring(start, i);
            if (num.isEmpty()) throw bad();
            try {
                return num.matches("-?\\d+") ? (Object) Long.parseLong(num) : (Object) Double.parseDouble(num);
            } catch (NumberFormatException e) {
                return Double.parseDouble(num);
            }
        }

        /** The rest of a string whose opening quote is consumed. */
        private String string() {
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = take();
                if (c == '"') return b.toString();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                char e = take();
                if (e == 'n') b.append('\n');
                else if (e == 't') b.append('\t');
                else if (e == 'r') b.append('\r');
                else if (e == 'b') b.append('\b');
                else if (e == 'f') b.append('\f');
                else if (e == 'u') {
                    if (i + 4 > s.length()) throw bad();
                    b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                    i += 4;
                } else b.append(e); // \" \\ \/
            }
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private char peek() {
            if (i >= s.length()) throw bad();
            return s.charAt(i);
        }

        private char take() {
            char c = peek();
            i++;
            return c;
        }

        private void expect(char c) {
            if (take() != c) throw bad();
        }

        private IllegalArgumentException bad() {
            return new IllegalArgumentException("malformed JSON at offset " + i);
        }
    }

    // ── small helpers, so a one-file SDK needs no JSON dependency ──────────

    /** The one required-field check: refused before any request is built, let alone sent. */
    static <T> T need(T v, String field) {
        if (v == null) throw new IllegalArgumentException(field + " is required");
        return v;
    }

    static String or(String v, String fallback) {
        return v == null ? fallback : v;
    }

    /** "name" → {null, name}; "team/name" → {team, name}. */
    static String[] owned(String s) {
        int i = s.lastIndexOf('/');
        if (i < 0) return new String[] {null, s};
        String owner = s.substring(0, i), name = s.substring(i + 1);
        if (owner.isEmpty() || name.isEmpty() || owner.contains("/")) {
            throw new IllegalArgumentException("expected name or team/name, got " + s);
        }
        return new String[] {owner, name};
    }

    /**
     * A workspace, environment or netgroup path: "team/name" travels as segment {@code name} plus
     * {@code ?owner=team}, which the server's {@code Named} extractor folds back together.
     */
    static String at(String prefix, String ident, String tail) {
        String[] on = owned(ident);
        return prefix + seg(on[1]) + tail + (on[0] == null ? "" : "?owner=" + seg(on[0]));
    }

    /** "?k=v&…" from key/value pairs, a null value dropping its pair; "" when none remain. */
    static String query(String... kv) {
        StringBuilder q = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i + 1] == null) continue;
            q.append(q.length() == 0 ? '?' : '&').append(seg(kv[i])).append('=').append(seg(kv[i + 1]));
        }
        return q.toString();
    }

    static String seg(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** The body of a workspace or environment push; unset fields are left out. */
    static String snapshotBody(String message, String volume, String description, List<String> labels,
                               String tag, Long ttlSecs, Boolean never) {
        return new Json().str("message", message).str("volume", volume).str("description", description)
            .raw("labels", labels == null ? null : strings(labels)).str("tag", tag)
            .num("ttl_secs", ttlSecs).bool("never", never).toString();
    }

    /** A flat JSON object from key/value pairs; a null value drops its pair. */
    static String obj(String... kv) {
        StringBuilder b = new StringBuilder("{");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i + 1] == null) continue;
            if (b.length() > 1) b.append(',');
            b.append(quote(kv[i])).append(':').append(quote(kv[i + 1]));
        }
        return b.append('}').toString();
    }

    /** {@link #obj} for mixed values: same bytes, a null still drops its pair. */
    static final class Json {
        private final StringBuilder b = new StringBuilder("{");

        Json raw(String key, String json) {
            if (json == null) return this;
            if (b.length() > 1) b.append(',');
            b.append(quote(key)).append(':').append(json);
            return this;
        }

        Json str(String key, String v) {
            return raw(key, v == null ? null : quote(v));
        }

        Json num(String key, Long v) {
            return raw(key, v == null ? null : v.toString());
        }

        /** A JSON number from a double; a whole value prints without ".0". */
        Json dbl(String key, Double v) {
            return raw(key, v == null ? null : v == Math.rint(v) && !v.isInfinite() ? Long.toString(v.longValue()) : v.toString());
        }

        Json bool(String key, Boolean v) {
            return raw(key, v == null ? null : v.toString());
        }

        @Override
        public String toString() {
            return b + "}";
        }
    }

    /** A JSON array of strings. */
    static String strings(List<String> xs) {
        List<String> q = new ArrayList<>();
        for (String x : xs) q.add(quote(x));
        return "[" + String.join(",", q) + "]";
    }

    /** A JSON object of string values, in the map's own order. */
    static String stringMap(Map<String, String> m) {
        List<String> q = new ArrayList<>();
        for (Map.Entry<String, String> e : m.entrySet()) q.add(quote(e.getKey()) + ":" + quote(e.getValue()));
        return "{" + String.join(",", q) + "}";
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"') b.append("\\\"");
            else if (c == '\\') b.append("\\\\");
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else if (c == '\t') b.append("\\t");
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    /** One string field of a flat JSON object — enough parsing for an address and a token. */
    static String field(String json, String name) {
        String key = "\"" + name + "\"";
        int k = json == null ? -1 : json.indexOf(key);
        if (k < 0) return null;
        int q1 = json.indexOf('"', json.indexOf(':', k + key.length()) + 1);
        int q2 = q1 < 0 ? -1 : json.indexOf('"', q1 + 1);
        return q2 > q1 ? json.substring(q1 + 1, q2) : null;
    }

    /** The error of a non-2xx answer: {@code {code, message|error, hint?}}, {@code {error}}, or plain text. */
    static ApiException apiError(int status, String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.startsWith("{")) {
            try {
                Map<String, Object> p = JsonReader.parsed(text);
                if (p.containsKey("error") || p.containsKey("code") || p.containsKey("message")) {
                    Object c = p.get("code");
                    String code = c instanceof String ? (String) c : null;
                    Object h = p.get("hint");
                    String hint = h instanceof String ? (String) h : code == null ? null : ERROR_HINTS.get(code);
                    String msg = text(p.get("message"));
                    if (msg == null) msg = text(p.get("error"));
                    return new ApiException(status, msg != null ? msg : code != null ? code : "request failed", code, hint);
                }
            } catch (ApiException e) {
                // not JSON: plain text
            }
        }
        return new ApiException(status, text.isEmpty() ? "request failed" : text);
    }
}
