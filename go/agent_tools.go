package kloudlite

// The agent tools: boxes, MCP servers and browser sandboxes. Each is named
// "name" (your own), "team/name" (a team's) or by its id, like a netgroup.

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/url"
	"strconv"
	"time"
)

// AgentSnapshot is what a snapshot of a tool box takes; empty fields are left out.
type AgentSnapshot struct {
	Message string
	Tag     string
}

func (s AgentSnapshot) body() map[string]any {
	body := map[string]any{}
	if s.Message != "" {
		body["message"] = s.Message
	}
	if s.Tag != "" {
		body["tag"] = s.Tag
	}
	return body
}

// Boxes is a folder of files on a volume of its own size cap, with no VM, over
// /v1/boxes. With its "code" capability on it also runs JavaScript cells over
// the files, and the names a cell saves outlive it.
type Boxes struct{ c *Client }

// MCPAttachment attaches an MCP server (by id) to a box under As
// (default the server's name); Vars override its variables, Tools picks some.
type MCPAttachment struct {
	Server string            `json:"server"`
	As     string            `json:"as,omitempty"`
	Vars   map[string]string `json:"vars,omitempty"`
	Tools  []string          `json:"tools,omitempty"`
}

// BoxCode is the settings of the "code" capability; zero fields are the
// server's defaults (or the kept ones). AttachKode nil attaches Kode's own
// tools as "kode".
type BoxCode struct {
	MemoryMb      int64
	CellTimeoutMs int64
	MCP           []MCPAttachment
	AttachKode    *bool
	// Settings is another capability's own body (mail: name, allow; publish:
	// path; browser: locale, viewport, ...), merged over the fields above.
	Settings map[string]any
}

// body is the settings as the wire has them, empty fields left out.
func (r BoxCode) body() map[string]any {
	body := map[string]any{}
	if l := limitsOf("memoryMb", r.MemoryMb, "cellTimeoutMs", r.CellTimeoutMs); len(l) > 0 {
		body["limits"] = l
	}
	if len(r.MCP) > 0 {
		body["mcp"] = r.MCP
	}
	if r.AttachKode != nil {
		body["attachKode"] = *r.AttachKode
	}
	for k, v := range r.Settings {
		body[k] = v
	}
	return body
}

// CreateBox makes a box of SizeGb. Capabilities (["code"]) turns on what it
// does beyond holding files; Code is the settings of Enable.
type CreateBox struct {
	Box          string
	SizeGb       int64
	Capabilities []string
	Code         *BoxCode
}

// RunCell runs Code in Box; a zero TimeoutMs is the box's limit. A retry with
// the same RequestID (a fresh one when empty) answers the first run's answer.
type RunCell struct {
	Box       string
	Code      string
	TimeoutMs int64
	RequestID string
}

// UpdateMCP changes one attachment; each non-nil field replaces.
type UpdateMCP struct {
	Box   string
	Alias string
	Vars  map[string]string
	Tools []string
}

// limitsOf is the limits object of two named sizes, the zero ones left out.
func limitsOf(a string, av int64, b string, bv int64) map[string]any {
	out := map[string]any{}
	if av != 0 {
		out[a] = av
	}
	if bv != 0 {
		out[b] = bv
	}
	return out
}

func fromOf(box, snapshot string) map[string]any {
	from := map[string]any{"box": box}
	if snapshot != "" {
		from["snapshot"] = snapshot
	}
	return from
}

// Create answers 201 with the box.
func (s *Boxes) Create(req CreateBox) (map[string]any, error) {
	team, name, err := owned(req.Box)
	if err != nil {
		return nil, err
	}
	body := map[string]any{"name": name, "size_gb": req.SizeGb}
	if team != "" {
		body["team"] = team
	}
	if len(req.Capabilities) > 0 {
		body["capabilities"] = req.Capabilities
	}
	if req.Code != nil {
		body["code"] = req.Code.body()
	}
	var out map[string]any
	err = s.c.call("POST", "/v1/boxes", nil, body, &out)
	return out, err
}

// List answers your boxes (or team's); shared adds those shared with you.
func (s *Boxes) List(team string, shared bool) ([]map[string]any, error) {
	q := url.Values{}
	if team != "" {
		q.Set("team", team)
	}
	if shared {
		q.Set("shared", "1")
	}
	var out []map[string]any
	err := s.c.call("GET", "/v1/boxes", q, nil, &out)
	return out, err
}

func (s *Boxes) Get(box string) (map[string]any, error) { return s.obj("GET", box, "", nil) }

// Delete deletes it with its files and saved state (202).
func (s *Boxes) Delete(box string) error { return s.at("DELETE", box, "", nil, nil, nil) }

// Resize grows it while the quota has room; a shrink below the bytes it holds is a 409.
func (s *Boxes) Resize(box string, sizeGb int64) (map[string]any, error) {
	return s.obj("PUT", box, "/size", map[string]int64{"size_gb": sizeGb})
}

// Share shares it with team, mode "read" (empty) or "write"; again changes the mode.
func (s *Boxes) Share(box, team, mode string) (map[string]any, error) {
	if mode == "" {
		mode = "read"
	}
	return s.obj("PUT", box, "/shares", map[string]string{"team": team, "mode": mode})
}

func (s *Boxes) Unshare(box, team string) error {
	return s.at("DELETE", box, "/shares", nil, map[string]string{"team": team}, nil)
}

// Enable turns capability (empty is "code") on; the settings given replace
// the kept ones.
func (s *Boxes) Enable(box, capability string, settings BoxCode) (map[string]any, error) {
	if capability == "" {
		capability = "code"
	}
	var body any
	if b := settings.body(); len(b) > 0 {
		body = b
	}
	return s.obj("PUT", box, "/capabilities/"+seg(capability), body)
}

// Disable turns any capability (empty is "code") off; its settings and files stay.
func (s *Boxes) Disable(box, capability string) (map[string]any, error) {
	if capability == "" {
		capability = "code"
	}
	return s.obj("DELETE", box, "/capabilities/"+seg(capability), nil)
}

// Run runs one cell: a door from POST /door, then POST {url}/cells.
func (s *Boxes) Run(req RunCell) (map[string]any, error) {
	var door struct{ URL, Token string }
	if err := s.at("POST", req.Box, "/door", nil, nil, &door); err != nil {
		return nil, err
	}
	id := req.RequestID
	if id == "" {
		b := make([]byte, 16)
		rand.Read(b)
		id = hex.EncodeToString(b)
	}
	body := map[string]any{"code": req.Code, "requestId": id}
	if req.TimeoutMs != 0 {
		body["timeoutMs"] = req.TimeoutMs
	}
	ans, err := NewIde(IdeOptions{URL: door.URL, Token: door.Token}).send("POST", "/cells", body)
	out, _ := ans.(map[string]any)
	return out, err
}

// SetMCP replaces the box's MCP attachments.
func (s *Boxes) SetMCP(box string, attachments []MCPAttachment) (map[string]any, error) {
	if attachments == nil {
		attachments = []MCPAttachment{}
	}
	return s.obj("PUT", box, "/mcp", attachments)
}

func (s *Boxes) UpdateMCP(req UpdateMCP) (map[string]any, error) {
	body := map[string]any{}
	if req.Vars != nil {
		body["vars"] = req.Vars
	}
	if req.Tools != nil {
		body["tools"] = req.Tools
	}
	return s.obj("PATCH", req.Box, "/mcp/"+seg(req.Alias), body)
}

func (s *Boxes) DetachMCP(box, alias string) error {
	return s.at("DELETE", box, "/mcp/"+seg(alias), nil, nil, nil)
}

// CheckMCP checks one attachment with its effective vars.
func (s *Boxes) CheckMCP(box, alias string) (map[string]any, error) {
	return s.obj("POST", box, "/mcp/"+seg(alias)+"/check", nil)
}

// State answers the saved names with kind and size; with a name, that one's value.
func (s *Boxes) State(box, name string) (any, error) {
	q := url.Values{}
	if name != "" {
		q.Set("name", name)
	}
	var out any
	err := s.at("GET", box, "/state", q, nil, &out)
	return out, err
}

// Ledger answers the ledger entries after cell since.
func (s *Boxes) Ledger(box string, since int64) ([]map[string]any, error) {
	q := url.Values{}
	if since != 0 {
		q.Set("since", strconv.FormatInt(since, 10))
	}
	var out []map[string]any
	err := s.at("GET", box, "/ledger", q, nil, &out)
	return out, err
}

func (s *Boxes) Checkpoint(box string) (map[string]any, error) {
	return s.obj("POST", box, "/checkpoint", nil)
}

func (s *Boxes) at(method, box, tail string, q url.Values, body, out any) error {
	return s.c.namedQuery(method, "/v1/boxes/", box, tail, q, body, out)
}

func (s *Boxes) obj(method, box, tail string, body any) (map[string]any, error) {
	var out map[string]any
	err := s.at(method, box, tail, nil, body, &out)
	return out, err
}

// MCPServers is MCP servers that boxes attach, over /v1/mcp-servers.
type MCPServers struct{ c *Client }

// MCPVar is a variable of an MCP server; ${NAME} in its URL or headers is filled from it.
type MCPVar struct {
	Name        string `json:"name"`
	Default     string `json:"default,omitempty"`
	Secret      bool   `json:"secret,omitempty"`
	Description string `json:"description,omitempty"`
}

// MCPServer is the fields of a create or an update; empty fields are left out.
type MCPServer struct {
	Server          string
	URL             string
	Description     string
	Headers         map[string]string
	Vars            []MCPVar
	Tools           []string
	ProtocolVersion string
}

func (r MCPServer) body() map[string]any {
	body := map[string]any{}
	if r.URL != "" {
		body["url"] = r.URL
	}
	if r.Description != "" {
		body["description"] = r.Description
	}
	if r.Headers != nil {
		body["headers"] = r.Headers
	}
	if r.Vars != nil {
		body["vars"] = r.Vars
	}
	if r.Tools != nil {
		body["tools"] = r.Tools
	}
	if r.ProtocolVersion != "" {
		body["protocolVersion"] = r.ProtocolVersion
	}
	return body
}

// Create answers 201 {id, status}; the first check runs before the answer.
func (s *MCPServers) Create(req MCPServer) (map[string]any, error) {
	team, name, err := owned(req.Server)
	if err != nil {
		return nil, err
	}
	body := req.body()
	body["name"] = name
	if team != "" {
		body["team"] = team
	}
	var out map[string]any
	err = s.c.call("POST", "/v1/mcp-servers", nil, body, &out)
	return out, err
}

// List answers your servers (or team's) and the built-in "kode".
func (s *MCPServers) List(team string) ([]map[string]any, error) {
	q := url.Values{}
	if team != "" {
		q.Set("team", team)
	}
	var out []map[string]any
	err := s.c.call("GET", "/v1/mcp-servers", q, nil, &out)
	return out, err
}

func (s *MCPServers) Get(server string) (map[string]any, error) { return s.obj("GET", server, "", nil) }

// Update changes the given fields, then re-checks.
func (s *MCPServers) Update(req MCPServer) (map[string]any, error) {
	return s.obj("PATCH", req.Server, "", req.body())
}

// Delete is a 409 IN_USE naming the boxes that attach it.
func (s *MCPServers) Delete(server string) error { return s.at("DELETE", server, "", nil, nil, nil) }

// Check checks it now with the defaults.
func (s *MCPServers) Check(server string) (map[string]any, error) {
	return s.obj("POST", server, "/check", nil)
}

// Tools answers its tools with input schemas, fetched live; via ("box/alias")
// uses that attachment's vars.
func (s *MCPServers) Tools(server, via string) (any, error) {
	q := url.Values{}
	if via != "" {
		q.Set("via", via)
	}
	var out any
	err := s.at("GET", server, "/tools", q, nil, &out)
	return out, err
}

func (s *MCPServers) at(method, server, tail string, q url.Values, body, out any) error {
	return s.c.namedQuery(method, "/v1/mcp-servers/", server, tail, q, body, out)
}

func (s *MCPServers) obj(method, server, tail string, body any) (map[string]any, error) {
	var out map[string]any
	err := s.at(method, server, tail, nil, body, &out)
	return out, err
}

// BrowserSandboxes is cloud Chromium browsers that keep cookies, storage, tabs
// and downloads, over /v1/browser-sandboxes.
type BrowserSandboxes struct{ c *Client }

// Viewport is a browser's window size in pixels.
type Viewport struct {
	Width  int64 `json:"width"`
	Height int64 `json:"height"`
}

// CreateBrowserSandbox makes a browser; zero fields are the server's
// defaults. Running nil starts it; IdleStopMinutes nil is 30, 0 never.
type CreateBrowserSandbox struct {
	Sandbox         string
	SizeGb          int64
	Locale          string
	Timezone        string
	Viewport        *Viewport
	Tabs            int64
	MemoryMb        int64
	Running         *bool
	IdleStopMinutes *int64
}

func (s *BrowserSandboxes) Create(req CreateBrowserSandbox) (map[string]any, error) {
	team, name, err := owned(req.Sandbox)
	if err != nil {
		return nil, err
	}
	body := map[string]any{"name": name, "sizeGb": req.SizeGb}
	if team != "" {
		body["team"] = team
	}
	if req.Locale != "" {
		body["locale"] = req.Locale
	}
	if req.Timezone != "" {
		body["timezone"] = req.Timezone
	}
	if req.Viewport != nil {
		body["viewport"] = req.Viewport
	}
	if l := limitsOf("tabs", req.Tabs, "memoryMb", req.MemoryMb); len(l) > 0 {
		body["limits"] = l
	}
	if req.Running != nil {
		body["running"] = *req.Running
	}
	if req.IdleStopMinutes != nil {
		body["idleStopMinutes"] = *req.IdleStopMinutes
	}
	var out map[string]any
	err = s.c.call("POST", "/v1/browser-sandboxes", nil, body, &out)
	return out, err
}

func (s *BrowserSandboxes) List(team string) ([]map[string]any, error) {
	q := url.Values{}
	if team != "" {
		q.Set("team", team)
	}
	var out []map[string]any
	err := s.c.call("GET", "/v1/browser-sandboxes", q, nil, &out)
	return out, err
}

func (s *BrowserSandboxes) Get(sandbox string) (map[string]any, error) {
	return s.obj("GET", sandbox, "", nil)
}

// Delete deletes it with its state, downloads and snapshots (202).
func (s *BrowserSandboxes) Delete(sandbox string) error {
	return s.c.named("DELETE", "/v1/browser-sandboxes/", sandbox, "", nil, nil)
}

func (s *BrowserSandboxes) Resize(sandbox string, sizeGb int64) (map[string]any, error) {
	return s.obj("PUT", sandbox, "/size", map[string]int64{"sizeGb": sizeGb})
}

// SetIdle sets the minutes unused before a running browser stops itself
// (0..=1440, 0 never); it applies from the next start.
func (s *BrowserSandboxes) SetIdle(sandbox string, minutes int64) (map[string]any, error) {
	return s.obj("PATCH", sandbox, "", map[string]int64{"idleStopMinutes": minutes})
}

// Start is a 409 RUNNING_LIMIT past 3 running; 503 NO_CAPACITY means try again.
func (s *BrowserSandboxes) Start(sandbox string) (map[string]any, error) {
	return s.obj("POST", sandbox, "/start", nil)
}

// Stop saves the state and closes the browser.
func (s *BrowserSandboxes) Stop(sandbox string) (map[string]any, error) {
	return s.obj("POST", sandbox, "/stop", nil)
}

// Act runs one action of the browser tool; args are its own arguments
// ({"url": …} for "navigate").
func (s *BrowserSandboxes) Act(sandbox, action string, args map[string]any) (any, error) {
	body := map[string]any{}
	for k, v := range args {
		body[k] = v
	}
	body["action"] = action
	var out any
	err := s.c.named("POST", "/v1/browser-sandboxes/", sandbox, "/actions", body, &out)
	return out, err
}

// Control is "take" (a person takes control from the agent) or "release".
func (s *BrowserSandboxes) Control(sandbox, action string) (map[string]any, error) {
	return s.obj("POST", sandbox, "/control", map[string]string{"action": action})
}

func (s *BrowserSandboxes) obj(method, sandbox, tail string, body any) (map[string]any, error) {
	var out map[string]any
	err := s.c.named(method, "/v1/browser-sandboxes/", sandbox, tail, body, &out)
	return out, err
}

// Target is where a browser action acts: Ref (from the latest snapshot), Text
// (visible text; Nth 0-based, Exact whole-name) or Point (a viewport point).
// Tab picks a tab other than the active one. It is flattened into the action's args.
type Target struct {
	Ref   string
	Text  string
	Nth   *int64
	Exact bool
	Point *Point
	Tab   string
}

// Point is a viewport position in CSS pixels.
type Point struct{ X, Y float64 }

func (t Target) args() map[string]any {
	a := map[string]any{}
	set(a, "ref", t.Ref)
	set(a, "text", t.Text)
	set(a, "tab", t.Tab)
	if t.Nth != nil {
		a["nth"] = *t.Nth
	}
	if t.Exact {
		a["exact"] = true
	}
	if t.Point != nil {
		a["x"], a["y"] = t.Point.X, t.Point.Y
	}
	return a
}

// set puts a non-zero v under k.
func set[T comparable](a map[string]any, k string, v T) {
	var zero T
	if v != zero {
		a[k] = v
	}
}

// BrowserSnapshot reads the page as an accessibility tree with refs. Scope (a
// ref or text) narrows it; Offset (lines) pages on from the answer's
// next_offset. The answer carries tab, url, title, tree, refs, truncated,
// next_offset and, on a captcha-like page, challenge (see AskHuman).
type BrowserSnapshot struct {
	Sandbox         string
	Tab             string
	Scope           string
	MaxChars        int64
	InteractiveOnly bool
	Offset          int64
}

func (s *BrowserSandboxes) Snapshot(req BrowserSnapshot) (map[string]any, error) {
	a := map[string]any{}
	set(a, "tab", req.Tab)
	set(a, "scope", req.Scope)
	set(a, "max_chars", req.MaxChars)
	set(a, "interactive_only", req.InteractiveOnly)
	set(a, "offset", req.Offset)
	return s.actMap(req.Sandbox, "snapshot", a)
}

// BrowserClick is a click or double click. Button is left, right or middle;
// Modifiers are Alt, Control, Meta, Shift. The answer says what it changed:
// url, navigated, opened_tab, dialog, message.
type BrowserClick struct {
	Sandbox   string
	Target    Target
	Button    string
	Count     int64 // click only
	Modifiers []string
}

func (s *BrowserSandboxes) Click(req BrowserClick) (map[string]any, error) {
	return s.click("click", req)
}

func (s *BrowserSandboxes) Dblclick(req BrowserClick) (map[string]any, error) {
	req.Count = 0
	return s.click("dblclick", req)
}

func (s *BrowserSandboxes) click(action string, req BrowserClick) (map[string]any, error) {
	a := req.Target.args()
	set(a, "button", req.Button)
	set(a, "count", req.Count)
	if len(req.Modifiers) > 0 {
		a["modifiers"] = req.Modifiers
	}
	return s.actMap(req.Sandbox, action, a)
}

// BrowserDrag drags Target onto To, or onto the point ToX/ToY.
type BrowserDrag struct {
	Sandbox  string
	Target   Target
	To       *Target
	ToX, ToY *float64
}

func (s *BrowserSandboxes) Drag(req BrowserDrag) (map[string]any, error) {
	a := req.Target.args()
	if req.To != nil {
		a["to"] = req.To.args()
	}
	if req.ToX != nil {
		a["to_x"] = *req.ToX
	}
	if req.ToY != nil {
		a["to_y"] = *req.ToY
	}
	return s.actMap(req.Sandbox, "drag", a)
}

// BrowserTarget is an action on one Target.
type BrowserTarget struct {
	Sandbox string
	Target  Target
}

func (s *BrowserSandboxes) Hover(req BrowserTarget) (map[string]any, error) {
	return s.actMap(req.Sandbox, "hover", req.Target.args())
}

func (s *BrowserSandboxes) Focus(req BrowserTarget) (map[string]any, error) {
	return s.actMap(req.Sandbox, "focus", req.Target.args())
}

// BrowserType types Value into Target; Submit presses Enter after. Select
// takes the same fields and picks the option Value.
type BrowserType struct {
	Sandbox string
	Target  Target
	Value   string
	Submit  bool
}

func (s *BrowserSandboxes) Type(req BrowserType) (map[string]any, error) {
	a := req.Target.args()
	a["value"] = req.Value
	set(a, "submit", req.Submit)
	return s.actMap(req.Sandbox, "type", a)
}

func (s *BrowserSandboxes) Select(req BrowserType) (map[string]any, error) {
	a := req.Target.args()
	a["value"] = req.Value
	return s.actMap(req.Sandbox, "select", a)
}

// BrowserUpload puts a file into a file input: Path in the sandbox's files
// area, or Name with ContentB64.
type BrowserUpload struct {
	Sandbox    string
	Target     Target
	Path       string
	Name       string
	ContentB64 string
}

func (s *BrowserSandboxes) Upload(req BrowserUpload) (map[string]any, error) {
	a := req.Target.args()
	set(a, "path", req.Path)
	set(a, "name", req.Name)
	set(a, "content_b64", req.ContentB64)
	return s.actMap(req.Sandbox, "upload", a)
}

// BrowserScroll: no Target scrolls the page; a Target alone brings it into
// view; Direction (up, down, left, right) with Amount (CSS px) wheels at the
// target or the viewport. Target is a pointer so "none" is possible.
type BrowserScroll struct {
	Sandbox   string
	Target    *Target
	Direction string
	Amount    int64
}

func (s *BrowserSandboxes) Scroll(req BrowserScroll) (map[string]any, error) {
	a := map[string]any{}
	if req.Target != nil {
		a = req.Target.args()
	}
	set(a, "direction", req.Direction)
	set(a, "amount", req.Amount)
	return s.actMap(req.Sandbox, "scroll", a)
}

// BrowserReadText reads innerText of Target, the page, or a downloaded File.
// The answer is {text, chars, truncated}.
type BrowserReadText struct {
	Sandbox  string
	Target   *Target
	MaxChars int64
	File     string
}

func (s *BrowserSandboxes) ReadText(req BrowserReadText) (map[string]any, error) {
	a := map[string]any{}
	if req.Target != nil {
		a = req.Target.args()
	}
	set(a, "max_chars", req.MaxChars)
	set(a, "file", req.File)
	return s.actMap(req.Sandbox, "read_text", a)
}

// BrowserWaitFor waits for one of Text, Selector, URL (contains), Ref or Idle;
// Gone waits for it to go away.
type BrowserWaitFor struct {
	Sandbox   string
	Text      string
	Selector  string
	URL       string
	Ref       string
	Idle      bool
	Gone      bool
	TimeoutMs int64
	Tab       string
}

func (s *BrowserSandboxes) WaitFor(req BrowserWaitFor) (map[string]any, error) {
	a := map[string]any{}
	set(a, "text", req.Text)
	set(a, "selector", req.Selector)
	set(a, "url", req.URL)
	set(a, "ref", req.Ref)
	set(a, "idle", req.Idle)
	set(a, "gone", req.Gone)
	set(a, "timeout_ms", req.TimeoutMs)
	set(a, "tab", req.Tab)
	return s.actMap(req.Sandbox, "wait_for", a)
}

// BrowserDialog answers the tab's open JS dialog.
type BrowserDialog struct {
	Sandbox    string
	Accept     bool
	PromptText string
	Tab        string
}

func (s *BrowserSandboxes) Dialog(req BrowserDialog) (map[string]any, error) {
	a := map[string]any{"accept": req.Accept}
	set(a, "prompt_text", req.PromptText)
	set(a, "tab", req.Tab)
	return s.actMap(req.Sandbox, "dialog", a)
}

func (s *BrowserSandboxes) SwitchTab(sandbox, tab string) (map[string]any, error) {
	return s.actMap(sandbox, "switch_tab", map[string]any{"tab": tab})
}

// BrowserMedia plays, pauses, seeks (to Time seconds), mutes or unmutes a
// <video> or <audio>; Op is play, pause, seek, mute or unmute.
type BrowserMedia struct {
	Sandbox string
	Target  Target
	Op      string
	Time    float64
}

func (s *BrowserSandboxes) Media(req BrowserMedia) (map[string]any, error) {
	a := req.Target.args()
	a["op"] = req.Op
	set(a, "time", req.Time)
	return s.actMap(req.Sandbox, "media", a)
}

// Downloads answers {files, in_progress}: finished downloads and those still running.
func (s *BrowserSandboxes) Downloads(sandbox string) (map[string]any, error) {
	return s.actMap(sandbox, "downloads", nil)
}

// AskHumanResult is what AskHuman answers: State is handed_back, waiting or
// timed_out.
type AskHumanResult struct {
	State         string `json:"state"`
	HandedBack    bool   `json:"handedBack"`
	Controller    any    `json:"controller"`
	RemainingSecs int64  `json:"remaining_secs"`
	Hint          string `json:"hint"`
}

// AskHuman asks a person to take over (a captcha, a login) and waits until
// they hand back or WaitSecs runs out.
type AskHuman struct {
	Sandbox  string
	Reason   string
	WaitSecs int64
}

const askHumanCall = 70 * time.Second // the service holds each call up to 50 s

// AskHuman calls again (the same ask) while the state is waiting.
func (s *BrowserSandboxes) AskHuman(req AskHuman) (*AskHumanResult, error) {
	team, name, err := owned(req.Sandbox)
	if err != nil {
		return nil, err
	}
	q := url.Values{}
	if team != "" {
		q.Set("owner", team)
	}
	body := map[string]any{"action": "ask_human", "reason": req.Reason}
	set(body, "wait_secs", req.WaitSecs)
	hc := &http.Client{Timeout: askHumanCall}
	for {
		raw, _, err := s.c.do(hc, "POST", "/v1/browser-sandboxes/"+seg(name)+"/actions", q, body, "application/json")
		if err != nil {
			return nil, err
		}
		var r AskHumanResult
		if err := json.Unmarshal(raw, &r); err != nil {
			return nil, err
		}
		if r.State != "waiting" {
			return &r, nil
		}
	}
}

func (s *BrowserSandboxes) actMap(sandbox, action string, args map[string]any) (map[string]any, error) {
	out, err := s.Act(sandbox, action, args)
	m, _ := out.(map[string]any)
	return m, err
}
