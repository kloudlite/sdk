package kloudlite

// Tool boxes, over /v1/tool-boxes: one engine of a KIND (phase 1: forma, 3D
// modeling) in a VM of its own, with state that outlives stop and start. A box
// is "name", "team/name" or its id (tb-…). Actions go through the box's door:
// POST /door, then POST {url}/act/{action}. A writing action needs a control
// door, which only the box's one agent gets (403 NOT_CONTROLLER for anyone else).

import (
	"encoding/base64"
	"net/url"
	"time"
)

// ToolBoxReadMax is the most one Read answers; Download reads in chunks of it.
const ToolBoxReadMax = 1024 * 1024

// toolBoxActTimeout is above the longest action timeout (30 min).
const toolBoxActTimeout = 1830 * time.Second

type ToolBoxes struct{ c *Client }

// ToolBoxDoor is the box's service at URL, Token its bearer until ExpiresAt
// (unix seconds). Mode is control or view.
type ToolBoxDoor struct {
	URL       string `json:"url"`
	Token     string `json:"token"`
	ExpiresAt int64  `json:"expires_at"`
	Mode      string `json:"mode"`
	EmbedURL  string `json:"embed_url"`
}

// CreateToolBox makes a box of Kind; it starts running unless Running is
// false. FromBox (with FromSnapshot, else its newest) clones.
type CreateToolBox struct {
	Box             string
	Kind            string
	Class           string
	SizeGb          int64
	Running         *bool
	IdleStopMinutes *int64
	FromBox         string
	FromSnapshot    string
}

// PatchToolBox: a Class or SizeGb applies at the next start; a size only grows.
type PatchToolBox struct {
	Box             string
	IdleStopMinutes *int64
	Class           string
	SizeGb          int64
}

// HandoffToolBox gives control to Agent ("token:<id16>" or "netgroup:<name>");
// nil frees it for the next agent that opens a control door.
type HandoffToolBox struct {
	Box   string
	Agent *string
}

// DoorToolBox opens a door: Mode is "control" or "view".
type DoorToolBox struct {
	Box  string
	Mode string
}

// EmbedToolBox asks for an iframe-able live viewer; Mode defaults to "view".
// The viewer posts {type: "kode:toolbox:ready"} and then one
// {type: "kode:toolbox:event", seq, action, ok, summary} per action to its parent page.
type EmbedToolBox struct {
	Box     string
	Mode    string
	TtlSecs int64
}

// ToolBoxAct runs one action of the box's kind (or a built-in) through a
// control door; Input is checked against its schema. The answer is {text,
// images: [{path, bytes, png?}]}, png base64 when at most 8 MiB.
type ToolBoxAct struct {
	Box    string
	Action string
	Input  map[string]any
}

// EvalForma runs Forma code against the scene; Out paths are built, rendered
// and exported in the same call. View is quad, front, back, right, left, top or iso.
type EvalForma struct {
	Box    string
	Code   string
	Strict *bool
	Out    []string
	Part   string
	Scene  *bool
	Size   int64
	View   string
}

// InspectForma reads the scene (invariants), one Part, Lint, or a language
// Topic; it writes nothing.
type InspectForma struct {
	Box   string
	Topic string
	Part  string
	Lint  bool
}

// TxForma is a scene checkpoint: Action is checkpoint or rollback (with Tag),
// undo, or reset (also empties the journal).
type TxForma struct {
	Box    string
	Action string
	Tag    string
}

// ExportForma writes the scene (or one Part) to Path or Paths (.glb .step .stl
// .3mf .obj .svg .png). The answer is Act's plus paths, as Download and Read take them.
type ExportForma struct {
	Box   string
	Path  string
	Paths []string
	Part  string
	Scene *bool
	Size  int64
	View  string
}

// ToolBoxFile names a file under the box's files/ (Path empty is the root for Files).
type ToolBoxFile struct {
	Box  string
	Path string
}

// ReadToolBox reads at most Length (up to 1 MiB) bytes of a file from Offset:
// the answer has text when UTF-8, else base64.
type ReadToolBox struct {
	Box    string
	Path   string
	Offset int64
	Length int64
}

// WriteToolBox writes text (at most 1 MiB) to a file under files/.
type WriteToolBox struct {
	Box     string
	Path    string
	Content string
}

// Kinds is the catalog: each kind's id, classes and whole manifest.
func (s *ToolBoxes) Kinds() ([]map[string]any, error) {
	var out []map[string]any
	err := s.c.call("GET", "/v1/tool-kinds", nil, nil, &out)
	return out, err
}

func (s *ToolBoxes) Create(req CreateToolBox) (map[string]any, error) {
	team, name, err := owned(req.Box)
	if err != nil {
		return nil, err
	}
	body := map[string]any{"name": name, "kind": req.Kind}
	set(body, "team", team)
	set(body, "class", req.Class)
	set(body, "sizeGb", req.SizeGb)
	if req.Running != nil {
		body["running"] = *req.Running
	}
	if req.IdleStopMinutes != nil {
		body["idleStopMinutes"] = *req.IdleStopMinutes
	}
	if req.FromBox != "" {
		body["from"] = fromOf(req.FromBox, req.FromSnapshot)
	}
	var out map[string]any
	err = s.c.call("POST", "/v1/tool-boxes", nil, body, &out)
	return out, err
}

// List answers the boxes of team (empty is yours), optionally of one kind.
func (s *ToolBoxes) List(team, kind string) ([]map[string]any, error) {
	q := url.Values{}
	if team != "" {
		q.Set("team", team)
	}
	if kind != "" {
		q.Set("kind", kind)
	}
	var out []map[string]any
	err := s.c.call("GET", "/v1/tool-boxes", q, nil, &out)
	return out, err
}

func (s *ToolBoxes) Get(box string) (map[string]any, error) { return s.obj("GET", box, "", nil) }

// Delete deletes it with its disk and snapshots (202); the owner or a team admin only.
func (s *ToolBoxes) Delete(box string) error { return s.at("DELETE", box, "", nil, nil) }

// Start is a 409 RUNNING_LIMIT past 2 running per owner.
func (s *ToolBoxes) Start(box string) (map[string]any, error) {
	return s.obj("POST", box, "/start", nil)
}

func (s *ToolBoxes) Stop(box string) (map[string]any, error) { return s.obj("POST", box, "/stop", nil) }

func (s *ToolBoxes) Patch(req PatchToolBox) (map[string]any, error) {
	body := map[string]any{}
	if req.IdleStopMinutes != nil {
		body["idleStopMinutes"] = *req.IdleStopMinutes
	}
	set(body, "class", req.Class)
	set(body, "sizeGb", req.SizeGb)
	return s.obj("PATCH", req.Box, "", body)
}

func (s *ToolBoxes) Handoff(req HandoffToolBox) (map[string]any, error) {
	return s.obj("POST", req.Box, "/handoff", map[string]any{"agent": req.Agent})
}

// Upgrade moves a stopped box to its kind's newest version (empties the journal).
func (s *ToolBoxes) Upgrade(box string) (map[string]any, error) {
	return s.obj("POST", box, "/upgrade", nil)
}

func (s *ToolBoxes) Door(req DoorToolBox) (*ToolBoxDoor, error) {
	return s.door(req.Box, map[string]any{"mode": req.Mode})
}

func (s *ToolBoxes) door(box string, body map[string]any) (*ToolBoxDoor, error) {
	var d ToolBoxDoor
	err := s.at("POST", box, "/door", body, &d)
	return &d, err
}

// EmbedURL answers an iframe-able live viewer of the box at the gateway (the
// token is in the URL fragment).
func (s *ToolBoxes) EmbedURL(req EmbedToolBox) (string, error) {
	body := map[string]any{"mode": req.Mode, "embed": true}
	if req.Mode == "" {
		body["mode"] = "view"
	}
	set(body, "ttlSecs", req.TtlSecs)
	d, err := s.door(req.Box, body)
	if err != nil {
		return "", err
	}
	if d.EmbedURL == "" {
		return "", errNoEmbed
	}
	return d.EmbedURL, nil
}

var errNoEmbed = &ApiError{Status: 502, Message: "the door answer carried no embed_url"}

func (s *ToolBoxes) Act(req ToolBoxAct) (map[string]any, error) {
	return s.through(req.Box, "control", "POST", "/act/"+seg(req.Action), orEmpty(req.Input))
}

func (s *ToolBoxes) Eval(req EvalForma) (map[string]any, error) {
	in := map[string]any{"code": req.Code}
	if req.Strict != nil {
		in["strict"] = *req.Strict
	}
	if len(req.Out) > 0 {
		in["out"] = req.Out
	}
	formaView(in, req.Part, req.Scene, req.Size, req.View)
	return s.Act(ToolBoxAct{Box: req.Box, Action: "eval", Input: in})
}

func (s *ToolBoxes) Inspect(req InspectForma) (map[string]any, error) {
	in := map[string]any{}
	set(in, "topic", req.Topic)
	set(in, "part", req.Part)
	set(in, "lint", req.Lint)
	return s.Act(ToolBoxAct{Box: req.Box, Action: "inspect", Input: in})
}

func (s *ToolBoxes) Tx(req TxForma) (map[string]any, error) {
	in := map[string]any{"action": req.Action}
	set(in, "tag", req.Tag)
	return s.Act(ToolBoxAct{Box: req.Box, Action: "tx", Input: in})
}

// Export answers the Act result plus "paths": the files written.
func (s *ToolBoxes) Export(req ExportForma) (map[string]any, error) {
	in := map[string]any{}
	set(in, "path", req.Path)
	if len(req.Paths) > 0 {
		in["paths"] = req.Paths
	}
	formaView(in, req.Part, req.Scene, req.Size, req.View)
	out, err := s.Act(ToolBoxAct{Box: req.Box, Action: "export", Input: in})
	if err != nil {
		return nil, err
	}
	paths := req.Paths
	if len(paths) == 0 && req.Path != "" {
		paths = []string{req.Path}
	}
	if paths == nil {
		paths = []string{}
	}
	if out == nil {
		out = map[string]any{}
	}
	out["paths"] = paths
	return out, nil
}

func formaView(in map[string]any, part string, scene *bool, size int64, view string) {
	set(in, "part", part)
	if scene != nil {
		in["scene"] = *scene
	}
	set(in, "size", size)
	set(in, "view", view)
}

// Files answers {files: [{name, dir, size}]}: the entries of a directory under files/.
func (s *ToolBoxes) Files(req ToolBoxFile) (map[string]any, error) {
	in := map[string]any{}
	set(in, "path", req.Path)
	return s.through(req.Box, "view", "POST", "/act/files", in)
}

func (s *ToolBoxes) Read(req ReadToolBox) (map[string]any, error) {
	in := map[string]any{"path": req.Path}
	set(in, "offset", req.Offset)
	set(in, "length", req.Length)
	return s.through(req.Box, "view", "POST", "/act/read", in)
}

func (s *ToolBoxes) Write(req WriteToolBox) (map[string]any, error) {
	return s.through(req.Box, "control", "POST", "/act/write", map[string]any{"path": req.Path, "content": req.Content})
}

// Describe answers the kind's manifest, the engine's own descriptions and the built-ins.
func (s *ToolBoxes) Describe(box string) (map[string]any, error) {
	return s.through(box, "view", "GET", "/describe", nil)
}

// Download answers a whole file's bytes, read through Read 1 MiB at a time over one view door.
func (s *ToolBoxes) Download(req ToolBoxFile) ([]byte, error) {
	d, err := s.door(req.Box, map[string]any{"mode": "view"})
	if err != nil {
		return nil, err
	}
	ide := NewIde(IdeOptions{URL: d.URL, Token: d.Token, Timeout: toolBoxActTimeout})
	var out []byte
	for {
		ans, err := ide.send("POST", "/act/read", map[string]any{"path": req.Path, "offset": len(out), "length": ToolBoxReadMax})
		if err != nil {
			return nil, err
		}
		r, _ := ans.(map[string]any)
		var chunk []byte
		if b64, ok := r["base64"].(string); ok {
			if chunk, err = base64.StdEncoding.DecodeString(b64); err != nil {
				return nil, err
			}
		} else {
			t, _ := r["text"].(string)
			chunk = []byte(t)
		}
		out = append(out, chunk...)
		if len(chunk) < ToolBoxReadMax {
			return out, nil
		}
	}
}

// Control is "take" (a person takes control of the box) or "release".
func (s *ToolBoxes) Control(box, action string) (map[string]any, error) {
	return s.obj("POST", box, "/control", map[string]string{"action": action})
}

// History answers the box's last 200 actions.
func (s *ToolBoxes) History(box string) ([]map[string]any, error) {
	var out []map[string]any
	err := s.at("GET", box, "/history", nil, &out)
	return out, err
}

// Snapshots answers them newest first.
func (s *ToolBoxes) Snapshots(box string) ([]map[string]any, error) {
	var out []map[string]any
	err := s.at("GET", box, "/snapshots", nil, &out)
	return out, err
}

// TakeSnapshot answers 202 {snapshot, version}; a running box is 409: stop it first.
func (s *ToolBoxes) TakeSnapshot(box, message string) (map[string]any, error) {
	return s.obj("POST", box, "/snapshots", AgentSnapshot{Message: message}.body())
}

// Restore puts a stopped box's disk back to snapshot (a version or an id) before its next start.
func (s *ToolBoxes) Restore(box, snapshot string) (map[string]any, error) {
	return s.obj("POST", box, "/restore", map[string]string{"from": snapshot})
}

func orEmpty(m map[string]any) map[string]any {
	if m == nil {
		return map[string]any{}
	}
	return m
}

// through opens a door of mode and sends one request to the box's service.
func (s *ToolBoxes) through(box, mode, method, path string, body map[string]any) (map[string]any, error) {
	d, err := s.door(box, map[string]any{"mode": mode})
	if err != nil {
		return nil, err
	}
	ans, err := NewIde(IdeOptions{URL: d.URL, Token: d.Token, Timeout: toolBoxActTimeout}).send(method, path, body)
	out, _ := ans.(map[string]any)
	return out, err
}

func (s *ToolBoxes) at(method, box, tail string, body, out any) error {
	return s.c.named(method, "/v1/tool-boxes/", box, tail, body, out)
}

func (s *ToolBoxes) obj(method, box, tail string, body any) (map[string]any, error) {
	var out map[string]any
	err := s.at(method, box, tail, body, &out)
	return out, err
}
