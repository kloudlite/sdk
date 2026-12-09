package kloudlite

// The agent tools: boxes (with their browser) and MCP servers. Each is named
// "name" (your own), "team/name" (a team's) or by its id, like a netgroup.

import (
	"crypto/rand"
	"encoding/hex"
	"net/url"
	"strconv"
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
