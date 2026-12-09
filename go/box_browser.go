package kloudlite

import (
	"encoding/json"
	"net/http"
	"net/url"
	"time"
)

// A box's browser: the typed page helpers over BrowserAction, each a call to
// /v1/boxes/{id}/browser/actions. Box is "name", "team/name" or the id.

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
	Box             string
	Tab             string
	Scope           string
	MaxChars        int64
	InteractiveOnly bool
	Offset          int64
}

func (s *Boxes) BrowserSnapshot(req BrowserSnapshot) (map[string]any, error) {
	a := map[string]any{}
	set(a, "tab", req.Tab)
	set(a, "scope", req.Scope)
	set(a, "max_chars", req.MaxChars)
	set(a, "interactive_only", req.InteractiveOnly)
	set(a, "offset", req.Offset)
	return s.browserActMap(req.Box, "snapshot", a)
}

// BrowserClick is a click or double click. Button is left, right or middle;
// Modifiers are Alt, Control, Meta, Shift. The answer says what it changed:
// url, navigated, opened_tab, dialog, message.
type BrowserClick struct {
	Box       string
	Target    Target
	Button    string
	Count     int64 // click only
	Modifiers []string
}

func (s *Boxes) BrowserClick(req BrowserClick) (map[string]any, error) {
	return s.browserClick("click", req)
}

func (s *Boxes) BrowserDblclick(req BrowserClick) (map[string]any, error) {
	req.Count = 0
	return s.browserClick("dblclick", req)
}

func (s *Boxes) browserClick(action string, req BrowserClick) (map[string]any, error) {
	a := req.Target.args()
	set(a, "button", req.Button)
	set(a, "count", req.Count)
	if len(req.Modifiers) > 0 {
		a["modifiers"] = req.Modifiers
	}
	return s.browserActMap(req.Box, action, a)
}

// BrowserDrag drags Target onto To, or onto the point ToX/ToY.
type BrowserDrag struct {
	Box      string
	Target   Target
	To       *Target
	ToX, ToY *float64
}

func (s *Boxes) BrowserDrag(req BrowserDrag) (map[string]any, error) {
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
	return s.browserActMap(req.Box, "drag", a)
}

// BrowserTarget is an action on one Target.
type BrowserTarget struct {
	Box    string
	Target Target
}

func (s *Boxes) BrowserHover(req BrowserTarget) (map[string]any, error) {
	return s.browserActMap(req.Box, "hover", req.Target.args())
}

func (s *Boxes) BrowserFocus(req BrowserTarget) (map[string]any, error) {
	return s.browserActMap(req.Box, "focus", req.Target.args())
}

// BrowserType types Value into Target; Submit presses Enter after. Select
// takes the same fields and picks the option Value.
type BrowserType struct {
	Box    string
	Target Target
	Value  string
	Submit bool
}

func (s *Boxes) BrowserType(req BrowserType) (map[string]any, error) {
	a := req.Target.args()
	a["value"] = req.Value
	set(a, "submit", req.Submit)
	return s.browserActMap(req.Box, "type", a)
}

func (s *Boxes) BrowserSelect(req BrowserType) (map[string]any, error) {
	a := req.Target.args()
	a["value"] = req.Value
	return s.browserActMap(req.Box, "select", a)
}

// BrowserUpload puts a file into a file input: Path in the box's files
// area, or Name with ContentB64.
type BrowserUpload struct {
	Box        string
	Target     Target
	Path       string
	Name       string
	ContentB64 string
}

func (s *Boxes) BrowserUpload(req BrowserUpload) (map[string]any, error) {
	a := req.Target.args()
	set(a, "path", req.Path)
	set(a, "name", req.Name)
	set(a, "content_b64", req.ContentB64)
	return s.browserActMap(req.Box, "upload", a)
}

// BrowserScroll: no Target scrolls the page; a Target alone brings it into
// view; Direction (up, down, left, right) with Amount (CSS px) wheels at the
// target or the viewport. Target is a pointer so "none" is possible.
type BrowserScroll struct {
	Box       string
	Target    *Target
	Direction string
	Amount    int64
}

func (s *Boxes) BrowserScroll(req BrowserScroll) (map[string]any, error) {
	a := map[string]any{}
	if req.Target != nil {
		a = req.Target.args()
	}
	set(a, "direction", req.Direction)
	set(a, "amount", req.Amount)
	return s.browserActMap(req.Box, "scroll", a)
}

// BrowserReadText reads innerText of Target, the page, or a downloaded File.
// The answer is {text, chars, truncated}.
type BrowserReadText struct {
	Box      string
	Target   *Target
	MaxChars int64
	File     string
}

func (s *Boxes) BrowserReadText(req BrowserReadText) (map[string]any, error) {
	a := map[string]any{}
	if req.Target != nil {
		a = req.Target.args()
	}
	set(a, "max_chars", req.MaxChars)
	set(a, "file", req.File)
	return s.browserActMap(req.Box, "read_text", a)
}

// BrowserWaitFor waits for one of Text, Selector, URL (contains), Ref or Idle;
// Gone waits for it to go away.
type BrowserWaitFor struct {
	Box       string
	Text      string
	Selector  string
	URL       string
	Ref       string
	Idle      bool
	Gone      bool
	TimeoutMs int64
	Tab       string
}

func (s *Boxes) BrowserWaitFor(req BrowserWaitFor) (map[string]any, error) {
	a := map[string]any{}
	set(a, "text", req.Text)
	set(a, "selector", req.Selector)
	set(a, "url", req.URL)
	set(a, "ref", req.Ref)
	set(a, "idle", req.Idle)
	set(a, "gone", req.Gone)
	set(a, "timeout_ms", req.TimeoutMs)
	set(a, "tab", req.Tab)
	return s.browserActMap(req.Box, "wait_for", a)
}

// BrowserDialog answers the tab's open JS dialog.
type BrowserDialog struct {
	Box        string
	Accept     bool
	PromptText string
	Tab        string
}

func (s *Boxes) BrowserDialog(req BrowserDialog) (map[string]any, error) {
	a := map[string]any{"accept": req.Accept}
	set(a, "prompt_text", req.PromptText)
	set(a, "tab", req.Tab)
	return s.browserActMap(req.Box, "dialog", a)
}

func (s *Boxes) BrowserSwitchTab(box, tab string) (map[string]any, error) {
	return s.browserActMap(box, "switch_tab", map[string]any{"tab": tab})
}

// BrowserMedia plays, pauses, seeks (to Time seconds), mutes or unmutes a
// <video> or <audio>; Op is play, pause, seek, mute or unmute.
type BrowserMedia struct {
	Box    string
	Target Target
	Op     string
	Time   float64
}

func (s *Boxes) BrowserMedia(req BrowserMedia) (map[string]any, error) {
	a := req.Target.args()
	a["op"] = req.Op
	set(a, "time", req.Time)
	return s.browserActMap(req.Box, "media", a)
}

// Downloads answers {files, in_progress}: finished downloads and those still running.
func (s *Boxes) BrowserDownloads(box string) (map[string]any, error) {
	return s.browserActMap(box, "downloads", nil)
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
	Box      string
	Reason   string
	WaitSecs int64
}

const askHumanCall = 70 * time.Second // the service holds each call up to 50 s

// AskHuman calls again (the same ask) while the state is waiting.
func (s *Boxes) BrowserAskHuman(req AskHuman) (*AskHumanResult, error) {
	team, name, err := owned(req.Box)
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
		raw, _, err := s.c.do(hc, "POST", "/v1/boxes/"+seg(name)+"/browser/actions", q, body, "application/json")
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

func (s *Boxes) browserActMap(box, action string, args map[string]any) (map[string]any, error) {
	out, err := s.BrowserAction(box, action, args)
	m, _ := out.(map[string]any)
	return m, err
}

// BrowserNavigate opens url in the active tab (or tab).
func (s *Boxes) BrowserNavigate(box, url, tab string) (map[string]any, error) {
	a := map[string]any{"url": url}
	set(a, "tab", tab)
	return s.browserActMap(box, "navigate", a)
}

// BrowserScreenshot answers {bytes, image: {mime, data_b64}}; full is the whole
// page, format png or jpeg ("" is png).
func (s *Boxes) BrowserScreenshot(box, tab string, full bool, format string) (map[string]any, error) {
	a := map[string]any{}
	set(a, "tab", tab)
	set(a, "full", full)
	set(a, "format", format)
	return s.browserActMap(box, "screenshot", a)
}

// BrowserTabs answers the open tabs.
func (s *Boxes) BrowserTabs(box string) (map[string]any, error) {
	return s.browserActMap(box, "tabs", nil)
}

// BrowserDoor answers {url, token, expires_at}; the token lasts 10 minutes.
// mode is "control" (can send input) or "view" (only watches).
func (s *Boxes) BrowserDoor(box, mode string) (map[string]any, error) {
	var out map[string]any
	err := s.at("POST", box, "/browser/door", nil, map[string]string{"mode": mode}, &out)
	return out, err
}

// BrowserControl is "take" (a person takes control from the agent) or "release".
func (s *Boxes) BrowserControl(box, action string) (map[string]any, error) {
	var out map[string]any
	err := s.at("POST", box, "/browser/control", nil, map[string]string{"action": action}, &out)
	return out, err
}
