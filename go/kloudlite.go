// Package kloudlite is the Kloudlite SDK for Go — stdlib only. It needs Go 1.24
// or later (go.mod says so; the code uses min/max and generics).
//
// Auth is a Bearer token (a CLI token). Every module hangs off the one client:
//
//	kl := kloudlite.New(kloudlite.Options{}) // the login of `kode`; see below
//	workspaces, err := kl.Workspaces.List("")
//
// Discovery: the API origin and the token each come from the first source that
// has one: 1. Options.BaseURL / Options.Token; 2. the environment KODE_URL /
// KODE_TOKEN (KLOUDLITE_URL / KLOUDLITE_TOKEN still work); 3. "api" / "token" in
// the `kode` login, config.json in KODE_CONFIG_DIR (KLOUDLITE_CONFIG_DIR still
// works), else $XDG_CONFIG_HOME/kode, else ~/.config/kode. "/v1" is added to the
// origin. New returns a single value, so a missing or expired login is not
// returned there: the first call on the client answers an error carrying "no
// Kode login: pass token=, set KODE_TOKEN, or run kode login" (see Client.Err).
//
// No call takes two inputs by position. A method whose only input is the
// resource itself takes that one string (Get(workspace)); everything else takes ONE
// request struct named for the call, so every argument is spelled by name.
//
// The structs are the caller's vocabulary, not the wire's: the SDK builds the
// bodies, paths and queries the server reads (Snapshot travels as snapshot_id).
package kloudlite

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const Version = "0.9.0"

// NoLogin is the error of a client with no token.
const NoLogin = "no Kode login: pass token=, set KODE_TOKEN, or run kode login"

// Expired is the error of a client whose saved login has run out.
const Expired = "the Kode login has expired: run kode login"

// ErrNotImplemented is what the parts of the API this SDK does not carry answer.
var ErrNotImplemented = errors.New("not implemented")

// ApiError is a non-2xx answer: Status is the HTTP code, Message the server's
// text. Code and Hint are set when the server answered {code, message, hint?}
// (a tool box or browser sandbox); Hint falls back to ErrorHints[Code].
type ApiError struct {
	Status  int
	Message string
	Code    string
	Hint    string
}

func (e *ApiError) Error() string {
	if e.Code != "" {
		return fmt.Sprintf("%d: %s [%s]", e.Status, e.Message, e.Code)
	}
	return fmt.Sprintf("%d: %s", e.Status, e.Message)
}

// Ptr answers a pointer to v — for the few fields whose zero value is a real
// choice (SetTTL's ttlSecs), where nil means
// "not set".
func Ptr[T any](v T) *T { return &v }

type Client struct {
	Workspaces   *Workspaces
	Environments *Environments
	Netgroups    *Netgroups
	Volumes      *Volumes
	Secrets      *Secrets
	Connectors   *Connectors
	Capsules     *Capsules
	Pipelines    *Pipelines

	Boxes            *Boxes
	MCPServers       *MCPServers
	BrowserSandboxes *BrowserSandboxes
	ToolBoxes        *ToolBoxes

	baseURL string
	token   string
	http    *http.Client
	err     error
}

// Options configures New; every field is optional (see Discovery). A zero
// Timeout means 30 s.
type Options struct {
	BaseURL string
	Token   string
	Timeout time.Duration
}

// firstEnv is the first of the named variables that is set and not empty.
func firstEnv(names ...string) string {
	for _, n := range names {
		if v := os.Getenv(n); v != "" {
			return v
		}
	}
	return ""
}

// login reads config.json of the `kode` login, from the CLI's folder
// (bins/kode/src/config.rs): KODE_CONFIG_DIR, else $XDG_CONFIG_HOME/kode, else
// ~/.config/kode. Empty when absent or unreadable.
func login() map[string]any {
	dir := firstEnv("KODE_CONFIG_DIR", "KLOUDLITE_CONFIG_DIR")
	if dir == "" {
		if x := os.Getenv("XDG_CONFIG_HOME"); x != "" {
			dir = filepath.Join(x, "kode")
		} else {
			home, _ := os.UserHomeDir()
			dir = filepath.Join(home, ".config", "kode")
		}
	}
	var doc map[string]any
	if raw, err := os.ReadFile(filepath.Join(dir, "config.json")); err == nil {
		_ = json.Unmarshal(raw, &doc)
	}
	return doc
}

// movedAPI is where the CLI moved a retired api host; a saved login against the old one reads as the new.
var movedAPI = map[string]string{"https://dev.kloudlite.io": "https://dev.kodespace.io"}

// New makes a client, discovering what Options leaves empty.
func New(opts Options) *Client {
	timeout := opts.Timeout
	if timeout == 0 {
		timeout = 30 * time.Second
	}
	base, token := opts.BaseURL, opts.Token
	if base == "" {
		base = firstEnv("KODE_URL", "KLOUDLITE_URL")
	}
	if token == "" {
		token = firstEnv("KODE_TOKEN", "KLOUDLITE_TOKEN")
	}
	expired := false
	if base == "" || token == "" {
		cfg := login()
		if s, _ := cfg["api"].(string); base == "" {
			base = s
			if to, ok := movedAPI[strings.TrimRight(s, "/")]; ok {
				base = to
			}
		}
		if s, _ := cfg["token"].(string); token == "" && s != "" {
			token = s
			if exp, _ := cfg["expires_at"].(string); exp != "" {
				if t, err := time.Parse(time.RFC3339, exp); err == nil && !t.After(time.Now()) {
					expired = true
				}
			}
		}
	}
	base = strings.TrimSuffix(strings.TrimRight(base, "/"), "/v1") // paths carry /v1
	c := &Client{baseURL: base, token: token, http: &http.Client{Timeout: timeout}}
	switch {
	case token == "":
		c.err = errors.New(NoLogin)
	case expired:
		c.err = errors.New(Expired)
	case base == "":
		c.err = errors.New("no Kode API URL: pass BaseURL, set KODE_URL, or run kode login")
	}
	c.Workspaces = &Workspaces{c}
	c.Environments = &Environments{c}
	c.Netgroups = &Netgroups{c}
	c.Volumes = &Volumes{c}
	c.Secrets = &Secrets{c}
	c.Connectors = &Connectors{c}
	c.Capsules = &Capsules{c}
	c.Pipelines = &Pipelines{c}
	c.Boxes = &Boxes{c}
	c.MCPServers = &MCPServers{c}
	c.BrowserSandboxes = &BrowserSandboxes{c}
	c.ToolBoxes = &ToolBoxes{c}
	return c
}

// Err is the discovery error New could not return (no login, no API URL); every
// call answers it too, before sending anything.
func (c *Client) Err() error { return c.err }

// Quota answers the ceiling and what is against it; an empty owner means the caller's own.
func (c *Client) Quota(owner string) (map[string]any, error) {
	q := url.Values{}
	if owner != "" {
		q.Set("owner", owner)
	}
	var out map[string]any
	err := c.call("GET", "/v1/quota", q, nil, &out)
	return out, err
}

// RequestOptions are the named halves of a raw round trip. Body (sent as
// JSON) and Out (decoded from the answer) may each be nil.
type RequestOptions struct {
	Query url.Values
	Body  any
	Out   any
}

// Request makes one HTTP round trip — the escape hatch under every module.
// method and path stay positional: they are the one obvious HTTP pair. Any
// non-2xx status is an *ApiError.
func (c *Client) Request(method, path string, opts RequestOptions) error {
	return c.call(method, path, opts.Query, opts.Body, opts.Out)
}

func (c *Client) call(method, path string, query url.Values, body, out any) error {
	raw, _, err := c.do(c.http, method, path, query, body, "application/json")
	if err != nil || out == nil || len(raw) == 0 {
		return err
	}
	return json.Unmarshal(raw, out)
}

// do is the one round trip: the raw answer and its headers, an *ApiError for a non-2xx status.
func (c *Client) do(hc *http.Client, method, path string, query url.Values, body any, accept string) ([]byte, http.Header, error) {
	if c.err != nil {
		return nil, nil, c.err
	}
	u := c.baseURL + path
	if len(query) > 0 {
		u += "?" + query.Encode()
	}
	var rdr io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return nil, nil, err
		}
		rdr = bytes.NewReader(b)
	}
	req, err := http.NewRequest(method, u, rdr)
	if err != nil {
		return nil, nil, err
	}
	req.Header.Set("User-Agent", "kloudlite-sdk-go/"+Version)
	req.Header.Set("Accept", accept)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	req.Header.Set("Authorization", "Bearer "+c.token)
	resp, err := hc.Do(req)
	if err != nil {
		return nil, nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return nil, nil, apiError(resp.StatusCode, raw)
	}
	return raw, resp.Header, nil
}

func unmarshal(raw []byte, out any) error { return json.Unmarshal(raw, out) }

// remarshal copies a decoded JSON value into out.
func remarshal(in, out any) error {
	b, err := json.Marshal(in)
	if err != nil {
		return err
	}
	return json.Unmarshal(b, out)
}

func seg(s string) string { return url.PathEscape(s) }

// Workspaces is btrfs-backed dev workspaces, over /v1/workspaces. A workspace
// is named like an environment — "name" (personal), "team/name" (a team's) or
// its id — and travels as path segment name plus ?owner=team, which the
// server folds back. Pushes cut snapshots, kept on the workspace's VOLUME —
// see Volumes for history, restore targets and deletion.
type Workspaces struct{ c *Client }

// CreateWorkspace carries what a create takes. Workspace is "name" or
// "team/name"; Packages are nixpkgs attributes, optionally pinned
// ("attr@version"). An empty Image means the platform default.
type CreateWorkspace struct {
	Workspace string
	QuotaGb   int64
	Image     string
	Packages  []string
	// TtlSecs (600..=2592000) deletes the workspace after that many seconds
	// unused; 0 is never.
	TtlSecs int64
	// Env maps a variable to a literal value or a "${{ secrets.NAME }}" reference.
	Env map[string]string
}

// TakeWorkspaceSnapshot pushes a snapshot, which is a storage commit of the
// volume. Volume names the volume and is required on its first push; TtlSecs
// (3600..=31536000) or Never set its expiry. Description and Labels describe
// the volume (a given field replaces the stored one). Tag puts that tag
// on the new snapshot, moving it from wherever it was; without it the snapshot
// is untagged (a volume's first is tagged base). The answer carries tag. Zero
// fields are left out.
type TakeWorkspaceSnapshot struct {
	Workspace   string
	Message     string
	Volume      string
	Description string
	Labels      []string
	Tag         string
	TtlSecs     int64
	Never       bool
}

// PushWorkspace is the old name of TakeWorkspaceSnapshot.
type PushWorkspace = TakeWorkspaceSnapshot

// CloneWorkspace makes To from Workspace's state; Task is optional.
type CloneWorkspace struct {
	Workspace string
	To        string
	Task      string
}

// RestoreWorkspace grafts a new workspace To onto a PUSHED Snapshot — also one
// whose workspace is long gone. Absent overrides mean "whatever the snapshot
// froze".
type RestoreWorkspace struct {
	// Snapshot is a volume name (its snapshot tagged base, else its newest),
	// name@N, name@<tag> or a snapshot id. Team (or To as
	// "team/name") is required for a team's volume.
	Snapshot string
	To       string
	Team     string
	Image    string
	Packages []string
	QuotaGb  int64
}

type SetPackages struct {
	Workspace string
	Packages  []string
}

// workspaceBody is the create body of a workspace.
type workspaceBody struct {
	Name     string            `json:"name"`
	QuotaGb  int64             `json:"quota_gb"`
	Team     string            `json:"team,omitempty"`
	Image    string            `json:"image,omitempty"`
	Packages []string          `json:"packages,omitempty"`
	TtlSecs  int64             `json:"ttl_secs,omitempty"`
	Env      map[string]string `json:"env,omitempty"`
}

func (w *Workspaces) Create(req CreateWorkspace) (map[string]any, error) {
	team, name, err := owned(req.Workspace)
	if err != nil {
		return nil, err
	}
	body := workspaceBody{name, req.QuotaGb, team, req.Image, req.Packages, req.TtlSecs, req.Env}
	var out map[string]any
	err = w.c.call("POST", "/v1/workspaces", nil, body, &out)
	return out, err
}

// SetTTL sets the seconds the workspace may sit unused before it is deleted
// (600..=2592000); nil clears it. Not for a capsule or a bench.
func (w *Workspaces) SetTTL(workspace string, ttlSecs *int64) (map[string]any, error) {
	var out map[string]any
	err := w.at("PUT", workspace, "/ttl", map[string]*int64{"ttl_secs": ttlSecs}, &out)
	return out, err
}

// EnvOptions are SetEnv's optional halves. RestartOnEnvChange true restarts a
// running workspace for the change; unset, it is only marked restart_required.
type EnvOptions struct {
	RestartOnEnvChange *bool
}

// SetEnv replaces the whole env (literals or "${{ secrets.NAME }}" references); it
// takes effect on the next start.
func (w *Workspaces) SetEnv(workspace string, env map[string]string, opts ...EnvOptions) (map[string]any, error) {
	body := map[string]any{"env": env}
	for _, o := range opts {
		if o.RestartOnEnvChange != nil {
			body["restartOnEnvChange"] = *o.RestartOnEnvChange
		}
	}
	var out map[string]any
	err := w.at("PUT", workspace, "/env", body, &out)
	return out, err
}

// List answers the caller's workspaces; team scopes to their workspaces in
// that team.
func (w *Workspaces) List(team string) ([]map[string]any, error) {
	q := url.Values{}
	if team != "" {
		q.Set("team", team)
	}
	var out []map[string]any
	err := w.c.call("GET", "/v1/workspaces", q, nil, &out)
	return out, err
}

func (w *Workspaces) Get(workspace string) (map[string]any, error) {
	var out map[string]any
	err := w.at("GET", workspace, "", nil, &out)
	return out, err
}

// Delete runs the worktree finalizer: the volume survives while a pushed
// snapshot references it.
func (w *Workspaces) Delete(workspace string) error {
	return w.at("DELETE", workspace, "", nil, nil)
}

func (w *Workspaces) Start(workspace string) error {
	return w.at("POST", workspace, "/start", nil, nil)
}

// Stop cuts a sync point and tears the workspace down — seconds, never waiting on a
// replica.
func (w *Workspaces) Stop(workspace string) error {
	return w.at("POST", workspace, "/stop", nil, nil)
}

// Restart restarts a running workspace so it gets the current env (202); 409
// when it is not running.
func (w *Workspaces) Restart(workspace string) error {
	return w.at("POST", workspace, "/restart", nil, nil)
}

// TakeSnapshot cuts a SNAPSHOT of the working copy — the one durable,
// restorable state (202).
func (w *Workspaces) TakeSnapshot(req TakeWorkspaceSnapshot) (map[string]any, error) {
	var out map[string]any
	body := snapshotBody(snapshotFields{req.Message, req.Volume, req.Description, req.Tag, req.Labels, req.TtlSecs, req.Never})
	err := w.at("POST", req.Workspace, "/snapshots", body, &out)
	return out, err
}

// Push is the old name of TakeSnapshot.
func (w *Workspaces) Push(req PushWorkspace) (map[string]any, error) { return w.TakeSnapshot(req) }

// snapshotFields is what the workspace and environment pushes share.
type snapshotFields struct {
	message, volume, description, tag string
	labels                            []string
	ttlSecs                           int64
	never                             bool
}

// snapshotBody is the body of a snapshot push; unset fields are left out.
func snapshotBody(f snapshotFields) any {
	body := map[string]any{}
	for k, v := range map[string]string{"message": f.message, "volume": f.volume, "description": f.description, "tag": f.tag} {
		if v != "" {
			body[k] = v
		}
	}
	if f.labels != nil {
		body["labels"] = f.labels
	}
	if f.ttlSecs != 0 {
		body["ttl_secs"] = f.ttlSecs
	}
	if f.never {
		body["never"] = true
	}
	return body
}

// Clone makes a new workspace from this one's state, cut at the moment of the
// request; the answer's based_on names exactly what it grafted onto.
func (w *Workspaces) Clone(req CloneWorkspace) (map[string]any, error) {
	body := map[string]string{"name": req.To}
	if req.Task != "" {
		body["task"] = req.Task
	}
	var out map[string]any
	err := w.at("POST", req.Workspace, "/clone", body, &out)
	return out, err
}

func (w *Workspaces) Restore(req RestoreWorkspace) (map[string]any, error) {
	team, name, err := owned(req.To)
	if err != nil {
		return nil, err
	}
	if req.Team != "" {
		team = req.Team
	}
	body := struct {
		Name       string   `json:"name"`
		SnapshotID string   `json:"snapshot_id"`
		Team       string   `json:"team,omitempty"`
		Image      string   `json:"image,omitempty"`
		Packages   []string `json:"packages,omitempty"`
		QuotaGb    int64    `json:"quota_gb,omitempty"`
	}{name, req.Snapshot, team, req.Image, req.Packages, req.QuotaGb}
	var out map[string]any
	err = w.c.call("POST", "/v1/workspaces/restore", nil, body, &out)
	return out, err
}

// SetPackages replaces the package list; pinned entries are locked before
// anything is written.
func (w *Workspaces) SetPackages(req SetPackages) error {
	return w.at("PATCH", req.Workspace, "", map[string]any{"packages": req.Packages}, nil)
}

// UpdatePackages re-resolves every pinned package — the only call that moves
// existing locks.
func (w *Workspaces) UpdatePackages(workspace string) error {
	return w.at("POST", workspace, "/packages/update", nil, nil)
}

// Tools answers the workspace's tool-server address and token — to the owner
// alone.
func (w *Workspaces) Tools(workspace string) (map[string]any, error) {
	var out map[string]any
	err := w.at("GET", workspace, "/tools", nil, &out)
	return out, err
}

// Ide answers an *Ide bound to this workspace's tool server. The address is a
// private IP: reachable from inside Kloudlite (a bench); from a laptop, tunnel
// with `kl-connect ws ide` and use
// NewIde(IdeOptions{URL: "http://127.0.0.1:7788", Token: token}) instead.
func (w *Workspaces) Ide(workspace string) (*Ide, error) {
	doc, err := w.Tools(workspace)
	if err != nil {
		return nil, err
	}
	addr, _ := doc["address"].(string)
	if addr == "" {
		return nil, fmt.Errorf("the tools answer named no address")
	}
	token, _ := doc["token"].(string)
	return NewIde(IdeOptions{URL: "http://" + addr, Token: token}), nil
}

func (w *Workspaces) at(method, workspace, tail string, body, out any) error {
	return w.c.named(method, "/v1/workspaces/", workspace, tail, body, out)
}

// Ide is a workspace's tool server (`kl ide serve`): the full tool set over
// plain HTTP — List answers every tool with its JSON schema (the authority on
// arguments) and Call runs one with an args map; nil-valued and absent keys
// mean "the tool's own default". The typed helpers cover every tool; in their
// structs a zero field is left out, so it too means the tool's default.
type Ide struct {
	url   string
	token string
	http  *http.Client
}

// IdeOptions configures NewIde; a zero Timeout means 630 s.
type IdeOptions struct {
	URL     string
	Token   string
	Timeout time.Duration
}

func NewIde(opts IdeOptions) *Ide {
	timeout := opts.Timeout
	if timeout == 0 {
		// exec may legitimately run for ten minutes; the client outlasts it.
		timeout = 630 * time.Second
	}
	return &Ide{
		url:   strings.TrimRight(opts.URL, "/"),
		token: opts.Token,
		http:  &http.Client{Timeout: timeout},
	}
}

// ReadFiles pages text files: one Path, or several as Paths.
type ReadFiles struct {
	Path   string
	Paths  []string
	Offset int
	Limit  int
}

type WriteFile struct {
	Path    string
	Content string
}

// Edit is one exact replacement: Old must occur exactly once unless
// ReplaceAll is set.
type Edit struct {
	Old        string `json:"old"`
	New        string `json:"new"`
	ReplaceAll bool   `json:"replace_all,omitempty"`
}

type FileEdits struct {
	Path  string `json:"path"`
	Edits []Edit `json:"edits"`
}

// EditFiles is Path+Edits for one file, Files for several — atomic across the
// whole call.
type EditFiles struct {
	Path  string
	Edits []Edit
	Files []FileEdits
}

type ApplyPatch struct {
	Diff string
	Cwd  string
}

type GlobFiles struct {
	Pattern string
	Cwd     string
}

type GrepFiles struct {
	Pattern    string
	Cwd        string
	Glob       string
	Mode       string
	Context    int
	IgnoreCase bool
	Max        int
}

// Exec runs Cmd — a shell string or an argv []string. With Background the answer
// is {id}, the Process for ProcessOutput/ProcessKill. Detach is the old name of
// Background and is sent as it.
type Exec struct {
	Cmd        any
	Cwd        string
	Env        map[string]string
	TimeoutMs  int64
	Head       int
	Tail       int
	Quiet      bool
	Background bool
	// Deprecated: use Background.
	Detach bool
}

// ReadProcess pages a process's output from byte offsets (0 = the start);
// Since addresses stdout, SinceErr stderr.
type ReadProcess struct {
	Process  string
	Since    int64
	SinceErr int64
}

type WriteProcess struct {
	Process string
	Data    string
}

type KillProcess struct {
	Process string
	Signal  string
}

// StartWatch watches Paths (file changes) or Cmd (its output lines), filtered
// by the Pattern regex; Once ends it at the first event.
type StartWatch struct {
	Paths   []string
	Cmd     any
	Pattern string
	Once    bool
}

type PollWatch struct {
	Watch string
	Since int64
}

// BuildContainer builds on the owner's builder and pushes each of Tags
// ("name[:tag]").
type BuildContainer struct {
	Tags      []string
	Context   string
	File      string
	BuildArgs []string
	Platform  string
	NoCache   bool
	TimeoutMs int64
	Head      int
	Tail      int
}

// PushContainer copies an image the registry already holds, Src, to Dst.
type PushContainer struct {
	Src string
	Dst []string
}

// toolArgs builds a tool's argument map, leaving out zero values so they mean
// "the tool's own default".
type toolArgs map[string]any

func (a toolArgs) str(k, v string) toolArgs {
	if v != "" {
		a[k] = v
	}
	return a
}

func (a toolArgs) num(k string, v int64) toolArgs {
	if v != 0 {
		a[k] = v
	}
	return a
}

func (a toolArgs) flag(k string, v bool) toolArgs {
	if v {
		a[k] = v
	}
	return a
}

func (a toolArgs) val(k string, v any, present bool) toolArgs {
	if present {
		a[k] = v
	}
	return a
}

// List answers every tool, with its JSON schema.
func (i *Ide) List() (any, error) {
	return i.send("GET", "/tools", nil)
}

// Call runs one tool by name with the arguments its schema names.
func (i *Ide) Call(tool string, args map[string]any) (any, error) {
	if args == nil {
		args = map[string]any{}
	}
	return i.send("POST", "/tools/"+seg(tool), args)
}

func (i *Ide) Read(req ReadFiles) (any, error) {
	a := toolArgs{}.str("path", req.Path).val("paths", req.Paths, req.Paths != nil).
		num("offset", int64(req.Offset)).num("limit", int64(req.Limit))
	return i.Call("read", a)
}

// Write creates or overwrites a file atomically.
func (i *Ide) Write(req WriteFile) (any, error) {
	return i.Call("write", map[string]any{"path": req.Path, "content": req.Content})
}

func (i *Ide) Edit(req EditFiles) (any, error) {
	a := toolArgs{}.str("path", req.Path).val("edits", req.Edits, req.Edits != nil).
		val("files", req.Files, req.Files != nil)
	return i.Call("edit", a)
}

// Patch applies a unified diff; it never applies in part.
func (i *Ide) Patch(req ApplyPatch) (any, error) {
	return i.Call("patch", toolArgs{"diff": req.Diff}.str("cwd", req.Cwd))
}

// Glob lists the files matching a pattern, newest first, gitignore respected.
func (i *Ide) Glob(req GlobFiles) (any, error) {
	return i.Call("glob", toolArgs{"pattern": req.Pattern}.str("cwd", req.Cwd))
}

// Grep searches with a regex.
func (i *Ide) Grep(req GrepFiles) (any, error) {
	a := toolArgs{"pattern": req.Pattern}.str("cwd", req.Cwd).str("glob", req.Glob).
		str("mode", req.Mode).num("context", int64(req.Context)).
		flag("ignore_case", req.IgnoreCase).num("max", int64(req.Max))
	return i.Call("grep", a)
}

func (i *Ide) Exec(req Exec) (any, error) {
	a := toolArgs{"cmd": req.Cmd}.str("cwd", req.Cwd).val("env", req.Env, req.Env != nil).
		num("timeout_ms", req.TimeoutMs).num("head", int64(req.Head)).num("tail", int64(req.Tail)).
		flag("quiet", req.Quiet).flag("background", req.Background || req.Detach)
	return i.Call("exec", a)
}

func (i *Ide) ProcessList() (any, error) { return i.Call("process_list", nil) }

// ProcessOutput always sends both offsets — 0 is the start, and also the
// tool's default.
func (i *Ide) ProcessOutput(req ReadProcess) (any, error) {
	return i.Call("process_output", map[string]any{"id": req.Process, "since": req.Since, "since_err": req.SinceErr})
}

func (i *Ide) ProcessWrite(req WriteProcess) (any, error) {
	return i.Call("process_write", map[string]any{"id": req.Process, "data": req.Data})
}

func (i *Ide) ProcessKill(req KillProcess) (any, error) {
	return i.Call("process_kill", toolArgs{"id": req.Process}.str("signal", req.Signal))
}

// Watch answers {id}, the watch for WatchPoll/WatchStop.
func (i *Ide) Watch(req StartWatch) (any, error) {
	a := toolArgs{}.val("paths", req.Paths, req.Paths != nil).val("cmd", req.Cmd, req.Cmd != nil).
		str("pattern", req.Pattern).flag("once", req.Once)
	return i.Call("watch", a)
}

func (i *Ide) WatchPoll(req PollWatch) (any, error) {
	return i.Call("watch_poll", map[string]any{"id": req.Watch, "since": req.Since})
}

func (i *Ide) WatchStop(watch string) (any, error) {
	return i.Call("watch_stop", map[string]any{"id": watch})
}

// ContainerBuild waits for the build (TimeoutMs, at most ten minutes).
func (i *Ide) ContainerBuild(req BuildContainer) (any, error) {
	a := toolArgs{"tags": req.Tags}.str("context", req.Context).str("file", req.File).
		val("build_args", req.BuildArgs, req.BuildArgs != nil).str("platform", req.Platform).
		flag("no_cache", req.NoCache).num("timeout_ms", req.TimeoutMs).
		num("head", int64(req.Head)).num("tail", int64(req.Tail))
	return i.Call("container_build", a)
}

// ContainerPush is a registry-side copy — nothing is rebuilt.
func (i *Ide) ContainerPush(req PushContainer) (any, error) {
	return i.Call("container_push", map[string]any{"src": req.Src, "dst": req.Dst})
}

func (i *Ide) send(method, path string, body map[string]any) (any, error) {
	var rdr io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return nil, err
		}
		rdr = bytes.NewReader(b)
	}
	req, err := http.NewRequest(method, i.url+path, rdr)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "kloudlite-sdk-go/"+Version)
	req.Header.Set("Accept", "application/json")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if i.token != "" {
		req.Header.Set("Authorization", "Bearer "+i.token)
	}
	resp, err := i.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return nil, apiError(resp.StatusCode, raw)
	}
	if len(raw) == 0 {
		return nil, nil
	}
	var out any
	err = json.Unmarshal(raw, &out)
	return out, err
}

// Service is one container of an environment. Mounts are folders of the
// environment's own disk.
type Service struct {
	Name    string            `json:"name"`
	Image   string            `json:"image"`
	Ports   []int             `json:"ports"`
	Env     map[string]string `json:"env"`
	Command []string          `json:"command"`
	Mounts  []Mount           `json:"mounts"`
	// Resources overrides the environment's default pod size for this service.
	Resources *PodResources `json:"resources,omitempty"`
}

// PodResources are Kubernetes quantity strings ("500m", "1Gi").
type PodResources struct {
	CpuRequest    string `json:"cpuRequest"`
	CpuLimit      string `json:"cpuLimit"`
	MemoryRequest string `json:"memoryRequest"`
	MemoryLimit   string `json:"memoryLimit"`
}

type Mount struct {
	Folder string `json:"folder"`
	Path   string `json:"path"`
}

// Environments are multi-service environments over /v1/environments: a set of
// containers sharing one disk. An environment is named by ONE string — "name"
// for the caller's own, "team/name" for a team's — or by its id (env-…).
type Environments struct{ c *Client }

// CreateEnvironment's optional halves: Snapshot grows the environment from a
// pushed snapshot, whose services then are the default; zero fields mean
// "not set".
type CreateEnvironment struct {
	Environment string
	Services    []Service
	QuotaGb     int64
	Snapshot    string
	// TtlSecs (600..=2592000) deletes the environment after that many seconds
	// unused; 0 is never.
	TtlSecs int64
}

// SetServices replaces the service list. RestartOnEnvChange true restarts a
// running service for a changed env; unset, it is only marked restartRequired.
type SetServices struct {
	Environment        string
	Services           []Service
	RestartOnEnvChange *bool
}

// TakeEnvironmentSnapshot pushes a snapshot (a storage commit); Volume names
// the volume and is required on its first push. Description, Labels and Tag
// are as in TakeWorkspaceSnapshot. Zero fields are left out.
type TakeEnvironmentSnapshot struct {
	Environment string
	Message     string
	Volume      string
	Description string
	Labels      []string
	Tag         string
	TtlSecs     int64
	Never       bool
}

// PushEnvironment is the old name of TakeEnvironmentSnapshot.
type PushEnvironment = TakeEnvironmentSnapshot

// CloneEnvironment makes To ("name" or "team/name"): a copy of the live disk,
// or with Snapshot of one of Environment's snapshots.
type CloneEnvironment struct {
	Environment string
	To          string
	Snapshot    string
	Services    []Service
	QuotaGb     int64
	TtlSecs     int64
}

// RestoreEnvironment puts Environment back to one of its own snapshots. A
// persistent service the snapshot lacks is a 409 naming it; list it in
// Discard to accept losing its data.
type RestoreEnvironment struct {
	Environment string
	Snapshot    string
	Discard     []string
}

func (e *Environments) Create(req CreateEnvironment) (map[string]any, error) {
	body, err := envBody(req.Environment, req.Services, req.QuotaGb, req.Snapshot)
	if err != nil {
		return nil, err
	}
	if req.TtlSecs != 0 {
		body["ttl_secs"] = req.TtlSecs
	}
	var out map[string]any
	err = e.c.call("POST", "/v1/environments", nil, body, &out)
	return out, err
}

// List answers the caller's environments and their teams'; a non-empty owner
// narrows to one handle or team.
func (e *Environments) List(owner string) ([]map[string]any, error) {
	q := url.Values{}
	if owner != "" {
		q.Set("owner", owner)
	}
	var out []map[string]any
	err := e.c.call("GET", "/v1/environments", q, nil, &out)
	return out, err
}

func (e *Environments) Get(environment string) (map[string]any, error) {
	var out map[string]any
	err := e.at("GET", environment, "", nil, &out)
	return out, err
}

// SetServices replaces the WHOLE service list. A removed service keeps its
// folders, so adding it back finds its data.
func (e *Environments) SetServices(req SetServices) error {
	body := map[string]any{"services": fillServices(req.Services)}
	if req.RestartOnEnvChange != nil {
		body["restartOnEnvChange"] = *req.RestartOnEnvChange
	}
	return e.at("PATCH", req.Environment, "", body, nil)
}

// Restart restarts one service so it gets the current env (202); 409 when the
// environment is not running.
func (e *Environments) Restart(environment, service string) error {
	return e.at("POST", environment, "/services/"+seg(service)+"/restart", nil, nil)
}

func (e *Environments) Start(environment string) error {
	return e.at("POST", environment, "/start", nil, nil)
}

func (e *Environments) Stop(environment string) error {
	return e.at("POST", environment, "/stop", nil, nil)
}

// SetTTL sets the seconds the environment may sit unused before it is
// deleted (600..=2592000); nil clears it.
func (e *Environments) SetTTL(environment string, ttlSecs *int64) (map[string]any, error) {
	var out map[string]any
	err := e.at("PUT", environment, "/ttl", map[string]*int64{"ttl_secs": ttlSecs}, &out)
	return out, err
}

// Delete keeps the volume while a pushed snapshot references it.
func (e *Environments) Delete(environment string) error {
	return e.at("DELETE", environment, "", nil, nil)
}

// TakeSnapshot cuts a SNAPSHOT of every service's data — the one durable,
// restorable state (202).
func (e *Environments) TakeSnapshot(req TakeEnvironmentSnapshot) (map[string]any, error) {
	var out map[string]any
	body := snapshotBody(snapshotFields{req.Message, req.Volume, req.Description, req.Tag, req.Labels, req.TtlSecs, req.Never})
	err := e.at("POST", req.Environment, "/snapshots", body, &out)
	return out, err
}

// Push is the old name of TakeSnapshot.
func (e *Environments) Push(req PushEnvironment) (map[string]any, error) { return e.TakeSnapshot(req) }

func (e *Environments) Clone(req CloneEnvironment) (map[string]any, error) {
	body, err := envBody(req.To, req.Services, req.QuotaGb, req.Snapshot)
	if err != nil {
		return nil, err
	}
	if req.TtlSecs != 0 {
		body["ttl_secs"] = req.TtlSecs
	}
	var out map[string]any
	err = e.at("POST", req.Environment, "/clone", body, &out)
	return out, err
}

// Restore restores services and data (202).
func (e *Environments) Restore(req RestoreEnvironment) error {
	body := map[string]any{"snapshot_id": req.Snapshot}
	if req.Discard != nil {
		body["discard"] = req.Discard
	}
	return e.at("POST", req.Environment, "/restore", body, nil)
}

func (e *Environments) at(method, environment, tail string, body, out any) error {
	return e.c.named(method, "/v1/environments/", environment, tail, body, out)
}

// named is the one shape every "name" / "team/name" resource travels in: the
// name as a path segment, the team as ?owner=, folded back by the server.
func (c *Client) named(method, prefix, s, tail string, body, out any) error {
	return c.namedQuery(method, prefix, s, tail, nil, body, out)
}

// namedQuery is named with more query parameters next to the owner.
func (c *Client) namedQuery(method, prefix, s, tail string, q url.Values, body, out any) error {
	owner, name, err := owned(s)
	if err != nil {
		return err
	}
	if q == nil {
		q = url.Values{}
	}
	if owner != "" {
		q.Set("owner", owner)
	}
	return c.call(method, prefix+seg(name)+tail, q, body, out)
}

// owned splits "name" into ("", name) and "team/name" into (team, name).
func owned(s string) (string, string, error) {
	i := strings.LastIndex(s, "/")
	if i < 0 {
		return "", s, nil
	}
	owner, name := s[:i], s[i+1:]
	if owner == "" || name == "" || strings.Contains(owner, "/") {
		return "", "", fmt.Errorf("expected name or team/name, got %q", s)
	}
	return owner, name, nil
}

func envBody(env string, services []Service, quotaGb int64, snapshot string) (map[string]any, error) {
	owner, name, err := owned(env)
	if err != nil {
		return nil, err
	}
	body := map[string]any{"name": name}
	if owner != "" {
		body["owner"] = owner
	}
	if len(services) > 0 {
		body["services"] = fillServices(services)
	}
	if quotaGb > 0 {
		body["quota_gb"] = quotaGb
	}
	if snapshot != "" {
		body["snapshot_id"] = snapshot
	}
	return body, nil
}

// fillServices replaces nil fields with empty ones: the server requires every
// field, and a nil slice or map would encode as null.
func fillServices(in []Service) []Service {
	out := make([]Service, len(in))
	for i, sv := range in {
		if sv.Ports == nil {
			sv.Ports = []int{}
		}
		if sv.Env == nil {
			sv.Env = map[string]string{}
		}
		if sv.Command == nil {
			sv.Command = []string{}
		}
		if sv.Mounts == nil {
			sv.Mounts = []Mount{}
		}
		out[i] = sv
	}
	return out
}

// Netgroups are netgroups over /v1/netgroups: some of YOUR workspaces in one
// team, joined to one environment, with one idle clock. Many people's
// netgroups connect to the same environment and collaborate through it; an
// intercept a netgroup takes is environment-wide, and the netgroup owns it —
// only it can release it, and a member leaving or the netgroup ending
// releases it.
//
// A netgroup is named like an environment — "name" (personal) or
// "team/name" — or by its id; a workspace by its id, name or "team/name",
// sent verbatim.
type Netgroups struct{ c *Client }

// CreateNetgroup makes a new netgroup. Environment, when given, must be the
// netgroup's team's: an id, a name or "team/name"; empty makes one with
// none, to connect later.
type CreateNetgroup struct {
	Netgroup    string
	Environment string
	// TtlSecs (600..=2592000) deletes the netgroup after that many seconds
	// unused; 0 is never.
	TtlSecs int64
	// IdleSecs (60..=1800) is how long the netgroup may sit unused before its
	// members idle-stop, in place of the region's window; 0 follows the
	// region's.
	IdleSecs int64
}

// CreateMember creates a workspace in Netgroup, in its team; Workspace is a
// bare name. It is deleted with the netgroup. Cpu (1..=8) and MemoryGb
// (1..=32) size it; 0 is the default.
type CreateMember struct {
	Netgroup  string
	Workspace string
	Image     string
	Packages  []string
	TtlSecs   int64
	Env       map[string]string
	Cpu       int64
	MemoryGb  int64
}

// LeaveNetgroup takes Workspace out of Netgroup; Delete deletes it instead
// (a capsule, or a workspace made in the netgroup).
type LeaveNetgroup struct {
	Netgroup  string
	Workspace string
	Delete    bool
}

// CreateNetgroupCapsule creates a capsule in Netgroup, in its team and
// reaching its environment; CreateCapsule.Team must be the netgroup's.
type CreateNetgroupCapsule struct {
	Netgroup string
	CreateCapsule
}

// InterceptService sends everything that calls Service in the environment to
// Workspace (a member); Ports maps each service port to the workspace port
// that answers it ({8080: 3000}).
type InterceptService struct {
	Netgroup  string
	Service   string
	Workspace string
	Ports     map[int]int
}

type ReleaseService struct {
	Netgroup string
	Service  string
}

func (s *Netgroups) Create(req CreateNetgroup) (map[string]any, error) {
	team, name, err := owned(req.Netgroup)
	if err != nil {
		return nil, err
	}
	body := map[string]any{"name": name}
	if req.Environment != "" {
		body["environment"] = req.Environment
	}
	if req.TtlSecs != 0 {
		body["ttl_secs"] = req.TtlSecs
	}
	if req.IdleSecs != 0 {
		body["idle_secs"] = req.IdleSecs
	}
	if team != "" {
		body["team"] = team
	}
	var out map[string]any
	err = s.c.call("POST", "/v1/netgroups", nil, body, &out)
	return out, err
}

// SetTTL sets the seconds the netgroup may sit unused before it is deleted
// (600..=2592000); nil clears it.
func (s *Netgroups) SetTTL(netgroup string, ttlSecs *int64) (map[string]any, error) {
	var out map[string]any
	err := s.at("PUT", netgroup, "/ttl", map[string]*int64{"ttl_secs": ttlSecs}, &out)
	return out, err
}

// SetIdle sets the seconds the netgroup may sit unused before its members
// idle-stop (60..=1800); nil follows the region's window again.
func (s *Netgroups) SetIdle(netgroup string, idleSecs *int64) (map[string]any, error) {
	var out map[string]any
	err := s.at("PUT", netgroup, "/idle", map[string]*int64{"idle_secs": idleSecs}, &out)
	return out, err
}

func (s *Netgroups) List(team string) ([]map[string]any, error) {
	q := url.Values{}
	if team != "" {
		q.Set("team", team)
	}
	var out []map[string]any
	err := s.c.call("GET", "/v1/netgroups", q, nil, &out)
	return out, err
}

// Get answers the netgroup with its workspaces and the intercepts it holds.
func (s *Netgroups) Get(netgroup string) (map[string]any, error) {
	var out map[string]any
	err := s.at("GET", netgroup, "", nil, &out)
	return out, err
}

// Delete releases its intercepts, deletes the workspaces made in it and lets
// the joined ones go.
func (s *Netgroups) Delete(netgroup string) error { return s.at("DELETE", netgroup, "", nil, nil) }

// Connect sets, switches (environment non-nil: an id, a name or "team/name")
// or clears (nil) the netgroup's environment. Its intercepts in the old
// environment are released first.
func (s *Netgroups) Connect(netgroup string, environment *string) (map[string]any, error) {
	var out map[string]any
	err := s.at("PUT", netgroup, "/environment", map[string]*string{"environment": environment}, &out)
	return out, err
}

// Stop stops every workspace in the netgroup (202, {"stopped": [ids]}).
func (s *Netgroups) Stop(netgroup string) (map[string]any, error) {
	var out map[string]any
	err := s.at("POST", netgroup, "/stop", nil, &out)
	return out, err
}

// Start starts the netgroup's environment and every workspace in it.
func (s *Netgroups) Start(netgroup string) (map[string]any, error) {
	var out map[string]any
	err := s.at("POST", netgroup, "/start", nil, &out)
	return out, err
}

// CreateWorkspace creates a workspace in the netgroup (201).
func (s *Netgroups) CreateWorkspace(req CreateMember) (map[string]any, error) {
	body := map[string]any{"name": req.Workspace}
	if req.Image != "" {
		body["image"] = req.Image
	}
	if len(req.Packages) > 0 {
		body["packages"] = req.Packages
	}
	if req.TtlSecs != 0 {
		body["ttl_secs"] = req.TtlSecs
	}
	if len(req.Env) > 0 {
		body["env"] = req.Env
	}
	if req.Cpu != 0 {
		body["cpu"] = req.Cpu
	}
	if req.MemoryGb != 0 {
		body["memory_gb"] = req.MemoryGb
	}
	var out map[string]any
	err := s.at("POST", req.Netgroup, "/workspaces", body, &out)
	return out, err
}

// Join puts a standalone workspace of yours (a device one too) in the
// netgroup: it follows its idle clock and reaches its environment.
func (s *Netgroups) Join(netgroup, workspace string) (map[string]any, error) {
	var out map[string]any
	err := s.at("POST", netgroup, "/workspaces", map[string]string{"workspace": workspace}, &out)
	return out, err
}

// Leave takes a workspace out of the netgroup; it is standalone again and its
// intercepts there are released.
func (s *Netgroups) Leave(req LeaveNetgroup) error {
	owner, name, err := owned(req.Netgroup)
	if err != nil {
		return err
	}
	q := url.Values{}
	if owner != "" {
		q.Set("owner", owner)
	}
	if req.Delete {
		q.Set("delete", "true")
	}
	return s.c.call("DELETE", "/v1/netgroups/"+seg(name)+"/workspaces/"+seg(req.Workspace), q, nil, nil)
}

// CreateCapsule creates a capsule in the netgroup (202).
func (s *Netgroups) CreateCapsule(req CreateNetgroupCapsule) (*Capsule, error) {
	body, err := req.CreateCapsule.body()
	if err != nil {
		return nil, err
	}
	sb := &Capsule{c: s.c}
	if err := s.at("POST", req.Netgroup, "/capsules", body, &sb.CapsuleDoc); err != nil {
		return nil, err
	}
	return sb, nil
}

func (s *Netgroups) Intercept(req InterceptService) (map[string]any, error) {
	pm := make([]map[string]int, 0, len(req.Ports))
	for sp, wp := range req.Ports {
		pm = append(pm, map[string]int{"service": sp, "workspace": wp})
	}
	var out map[string]any
	err := s.at("POST", req.Netgroup, "/intercepts", map[string]any{"service": req.Service, "workspace": req.Workspace, "ports": pm}, &out)
	return out, err
}

func (s *Netgroups) Release(req ReleaseService) error {
	return s.at("DELETE", req.Netgroup, "/intercepts/"+seg(req.Service), nil, nil)
}

func (s *Netgroups) at(method, netgroup, tail string, body, out any) error {
	return s.c.named(method, "/v1/netgroups/", netgroup, tail, body, out)
}

// Volumes is the btrfs volumes behind workspaces and environments: snapshot
// snapshots, restore targets, and the two deletes — over /v1/volumes.
type Volumes struct{ c *Client }

// ListVolumes filters by Kind ("workspace" or "environment"), Owner (a
// handle or a team slug) and Label (volumes carrying that label); empty fields
// mean no filter.
type ListVolumes struct {
	Kind  string
	Owner string
	Label string
}

// DescribeVolume sets a named volume's description and labels. Nil leaves a
// field as it is; Ptr("") removes the description and an empty non-nil Labels
// removes the labels.
type DescribeVolume struct {
	Owner       string
	Name        string
	Description *string
	Labels      []string
}

// SetTag puts Tag on a snapshot of the volume, or moves it there: give Version
// (the snapshot number) or Snapshot (a snapshot id), not both.
type SetTag struct {
	Owner    string
	Name     string
	Tag      string
	Version  int
	Snapshot string
}

// DeleteTag removes Tag from the volume; its snapshot stays.
type DeleteTag struct {
	Owner string
	Name  string
	Tag   string
}

// DeleteSnapshot is refused (409) for a sync point or a running worktree's
// base; deleting a detached volume's last snapshot deletes the volume.
type DeleteSnapshot struct {
	Volume   string
	Snapshot string
}

func (v *Volumes) List(req ListVolumes) ([]map[string]any, error) {
	q := url.Values{}
	if req.Kind != "" {
		q.Set("kind", req.Kind)
	}
	if req.Owner != "" {
		q.Set("owner", req.Owner)
	}
	if req.Label != "" {
		q.Set("label", req.Label)
	}
	var out []map[string]any
	err := v.c.call("GET", "/v1/volumes", q, nil, &out)
	return out, err
}

// GetByID answers a volume by its id, named or not: its disks and its
// snapshots, newest first.
func (v *Volumes) GetByID(volume string) (map[string]any, error) {
	var out map[string]any
	err := v.c.call("GET", "/v1/volumes/"+seg(volume), nil, nil, &out)
	return out, err
}

func (v *Volumes) DeleteSnapshot(req DeleteSnapshot) error {
	return v.c.call("DELETE", "/v1/volumes/"+seg(req.Volume)+"/snapshots/"+seg(req.Snapshot), nil, nil, nil)
}

// DeleteByID takes a DETACHED volume (by id) with all its snapshots; refused
// while a working copy remains.
func (v *Volumes) DeleteByID(volume string) error {
	return v.c.call("DELETE", "/v1/volumes/"+seg(volume), nil, nil, nil)
}

func named(owner, name, tail string) string {
	return "/v1/volumes/" + seg(owner) + "/" + seg(name) + tail
}

// Get answers one named volume; owner is your handle or a team slug. It
// carries description, labels and tags (each tag with the number of the
// snapshot it is on).
func (v *Volumes) Get(owner, name string) (map[string]any, error) {
	var out map[string]any
	err := v.c.call("GET", named(owner, name, ""), nil, nil, &out)
	return out, err
}

// Describe sets or clears the description and the labels; it answers the
// volume. A request with neither field is refused by the server (422).
func (v *Volumes) Describe(req DescribeVolume) (map[string]any, error) {
	body := map[string]any{}
	if req.Description != nil {
		body["description"] = *req.Description
	}
	if req.Labels != nil {
		body["labels"] = req.Labels
	}
	var out map[string]any
	err := v.c.call("PATCH", named(req.Owner, req.Name, ""), nil, body, &out)
	return out, err
}

// SetTag puts or moves a tag; it answers the volume.
func (v *Volumes) SetTag(req SetTag) (map[string]any, error) {
	body := map[string]any{}
	if req.Version != 0 {
		body["version"] = req.Version
	}
	if req.Snapshot != "" {
		body["snapshot"] = req.Snapshot
	}
	var out map[string]any
	err := v.c.call("PUT", named(req.Owner, req.Name, "/tags/"+seg(req.Tag)), nil, body, &out)
	return out, err
}

// DeleteTag removes a tag (204).
func (v *Volumes) DeleteTag(req DeleteTag) error {
	return v.c.call("DELETE", named(req.Owner, req.Name, "/tags/"+seg(req.Tag)), nil, nil, nil)
}

// Versions answers the storage commits of a named volume, newest first; each
// row carries tags, the tags on it.
func (v *Volumes) Versions(owner, name string) ([]map[string]any, error) {
	var out []map[string]any
	err := v.c.call("GET", named(owner, name, "/versions"), nil, nil, &out)
	return out, err
}

// Delete deletes a named volume and every snapshot on it (204); the name is
// free again.
func (v *Volumes) Delete(owner, name string) error {
	return v.c.call("DELETE", named(owner, name, ""), nil, nil, nil)
}

// DeleteVersion deletes storage commit n (204); deleting the last one deletes
// the volume. A tagged snapshot is refused (409).
func (v *Volumes) DeleteVersion(owner, name string, n int) error {
	return v.c.call("DELETE", named(owner, name, fmt.Sprintf("/versions/%d", n)), nil, nil, nil)
}

// Connectors are the provider accounts linked to an owner, over /v1/connectors.
type Connectors struct{ c *Client }

// List answers the connectors by name; owner is a handle or team slug, empty
// is your own.
func (c *Connectors) List(owner string) ([]map[string]any, error) {
	q := url.Values{}
	if owner != "" {
		q.Set("owner", owner)
	}
	var out []map[string]any
	err := c.c.call("GET", "/v1/connectors", q, nil, &out)
	return out, err
}

// Delete removes a connector (204); a team's needs an admin.
func (c *Connectors) Delete(name string) error {
	return c.c.call("DELETE", "/v1/connectors/"+seg(name), nil, nil, nil)
}

// ErrorHints says what to do about each code a tool box or browser sandbox
// answers, when the server sends no hint of its own.
var ErrorHints = map[string]string{
	"STOPPED":          "start the box, then repeat the action; nothing starts one implicitly",
	"RUNNING_LIMIT":    "stop another running box first, or create this one with running: false",
	"NO_CAPACITY":      "no capacity right now; retry in a little while",
	"QUEUE_FULL":       "the box has 16 actions waiting; wait for some to finish, then retry",
	"HUMAN_IN_CONTROL": "a person holds control; wait until they hand back, then retry (read-only actions still run)",
	"NOT_CONTROLLER":   "another agent controls this box; ask its owner to hand it off (Handoff), or open a view door",
	"VIEW_ONLY":        "a view door cannot write; open a control door",
	"BAD_INPUT":        "check the input against the action's schema (Describe, or Kinds)",
	"NO_SUCH_ACTION":   "list the kind's actions with Describe or Kinds",
	"ACTION_TIMEOUT":   "the action ran past its timeout; split the work into smaller actions",
	"ENGINE_RESTARTED": "the engine died and was restarted with the scene replayed; retry the action",
	"TOO_LARGE":        "ask for less: read with offset and length, or write a smaller file",
	"BAD_PATH":         "use a relative path under files/ with one of the kind's extensions, no .. and no symlink out",
	"ENGINE_ERROR":     "the engine refused the input; fix it from the message (nothing was journaled)",
	"JOURNAL_FULL":     "the engine journal is full: tx reset, then rebuild the scene from a script in files/",
	"ENGINE_MISMATCH":  "the box's engine would not start or lacks a tool; upgrade the box",
	"KIND_MISMATCH":    "the box's disk was made for another kind version; upgrade the box",
	"AMBIGUOUS":        "add Nth (0-based) or Exact: true, or use a ref from a snapshot",
	"DIALOG_OPEN":      "answer it with Dialog (Accept true or false, PromptText for a prompt), then retry",
	"HUMAN_NEEDED":     "call AskHuman with a reason and wait until the person hands back; never try to solve or get around it",
}

// apiError builds the error of a non-2xx answer: {code, message|error, hint?},
// {error}, or plain text.
func apiError(status int, raw []byte) *ApiError {
	var e struct {
		Code    string `json:"code"`
		Message string `json:"message"`
		Error   string `json:"error"`
		Hint    string `json:"hint"`
	}
	if json.Unmarshal(raw, &e) == nil && (e.Code != "" || e.Message != "" || e.Error != "") {
		msg := e.Message
		if msg == "" {
			msg = e.Error
		}
		if msg == "" {
			msg = e.Code
		}
		if e.Hint == "" {
			e.Hint = ErrorHints[e.Code]
		}
		return &ApiError{Status: status, Message: msg, Code: e.Code, Hint: e.Hint}
	}
	if t := strings.TrimSpace(string(raw)); t != "" {
		return &ApiError{Status: status, Message: t}
	}
	return &ApiError{Status: status, Message: "request failed"}
}
