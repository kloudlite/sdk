package kloudlite

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync"
	"testing"
)

type seen struct {
	Method, Path, Auth string
	Body               map[string]any
}

// fake serves handler on 127.0.0.1 and records each request.
func fake(t *testing.T, handler func(s seen) (int, any)) (*Client, *httptest.Server, func() []seen) {
	t.Helper()
	var mu sync.Mutex
	var log []seen
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		s := seen{r.Method, r.URL.RequestURI(), r.Header.Get("Authorization"), nil}
		if len(raw) > 0 {
			json.Unmarshal(raw, &s.Body)
		}
		mu.Lock()
		log = append(log, s)
		mu.Unlock()
		status, out := handler(s)
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		if out != nil {
			json.NewEncoder(w).Encode(out)
		}
	}))
	t.Cleanup(srv.Close)
	get := func() []seen { mu.Lock(); defer mu.Unlock(); return append([]seen(nil), log...) }
	return New(Options{BaseURL: srv.URL, Token: "t0"}), srv, get
}

func eq(t *testing.T, got, want any) {
	t.Helper()
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %#v, want %#v", got, want)
	}
}

func TestActOpensControlDoorThenPostsInput(t *testing.T) {
	var base string
	kl, srv, log := fake(t, func(s seen) (int, any) {
		switch s.Path {
		case "/v1/tool-boxes/cad/door?owner=acme":
			return 200, map[string]any{"url": base + "/toolbox/tb-1", "token": "door", "mode": s.Body["mode"]}
		case "/toolbox/tb-1/act/eval":
			return 200, map[string]any{"text": "ok", "images": []any{map[string]any{"path": "a.png", "bytes": 3, "png": "AAAA"}}}
		}
		return 404, map[string]any{"error": "no"}
	})
	base = srv.URL
	r, err := kl.ToolBoxes.Eval(EvalForma{Box: "acme/cad", Code: "cube(1)", Out: []string{"a.png"}})
	if err != nil {
		t.Fatal(err)
	}
	eq(t, r["images"].([]any)[0].(map[string]any)["png"], "AAAA")
	l := log()
	eq(t, l[0].Body, map[string]any{"mode": "control"})
	eq(t, l[1].Auth, "Bearer door")
	eq(t, l[1].Body, map[string]any{"code": "cube(1)", "out": []any{"a.png"}})
}

func TestExportPathsAndDownloadInChunks(t *testing.T) {
	var base string
	big := strings.Repeat("x", ToolBoxReadMax)
	kl, srv, log := fake(t, func(s seen) (int, any) {
		switch {
		case strings.HasSuffix(s.Path, "/door"):
			return 200, map[string]any{"url": base + "/tb", "token": "d", "mode": s.Body["mode"]}
		case s.Path == "/tb/act/export":
			return 200, map[string]any{"text": "wrote 1", "images": []any{}}
		case s.Path == "/tb/act/read":
			if s.Body["offset"] == float64(0) {
				return 200, map[string]any{"text": big}
			}
			return 200, map[string]any{"base64": base64.StdEncoding.EncodeToString([]byte{0xff, 1})}
		}
		return 404, map[string]any{}
	})
	base = srv.URL
	e, err := kl.ToolBoxes.Export(ExportForma{Box: "cad", Path: "out/plate.step"})
	if err != nil {
		t.Fatal(err)
	}
	eq(t, e["paths"], []string{"out/plate.step"})
	b, err := kl.ToolBoxes.Download(ToolBoxFile{Box: "cad", Path: "out/plate.step"})
	if err != nil {
		t.Fatal(err)
	}
	eq(t, len(b), ToolBoxReadMax+2)
	eq(t, b[ToolBoxReadMax], byte(0xff))
	var reads [][2]float64
	var lastDoor any
	for _, s := range log() {
		if s.Path == "/tb/act/read" {
			reads = append(reads, [2]float64{s.Body["offset"].(float64), s.Body["length"].(float64)})
		}
		if strings.HasSuffix(s.Path, "/door") {
			lastDoor = s.Body["mode"]
		}
	}
	eq(t, reads, [][2]float64{{0, 1048576}, {1048576, 1048576}})
	eq(t, lastDoor, "view")
}

func TestEmbedURL(t *testing.T) {
	kl, _, log := fake(t, func(seen) (int, any) {
		return 200, map[string]any{"url": "u", "token": "t", "mode": "view", "embed_url": "https://gw/toolbox/tb-1/embed#t"}
	})
	u, err := kl.ToolBoxes.EmbedURL(EmbedToolBox{Box: "cad", TtlSecs: 600})
	if err != nil {
		t.Fatal(err)
	}
	eq(t, u, "https://gw/toolbox/tb-1/embed#t")
	eq(t, log()[0].Body, map[string]any{"mode": "view", "embed": true, "ttlSecs": float64(600)})
}

func TestLifecycleAndCodedRefusal(t *testing.T) {
	kl, _, log := fake(t, func(s seen) (int, any) {
		if strings.HasPrefix(s.Path, "/v1/tool-boxes/cad/start") {
			return 409, map[string]any{"code": "RUNNING_LIMIT", "message": "too many"}
		}
		return 201, map[string]any{}
	})
	if _, err := kl.ToolBoxes.Create(CreateToolBox{Box: "cad", Kind: "forma", Running: Ptr(false)}); err != nil {
		t.Fatal(err)
	}
	eq(t, log()[0].Body, map[string]any{"name": "cad", "kind": "forma", "running": false})
	if _, err := kl.ToolBoxes.Handoff(HandoffToolBox{Box: "cad"}); err != nil {
		t.Fatal(err)
	}
	eq(t, log()[1].Path, "/v1/tool-boxes/cad/handoff")
	eq(t, log()[1].Body, map[string]any{"agent": nil})
	_, err := kl.ToolBoxes.Start("cad")
	var ae *ApiError
	if !errors.As(err, &ae) {
		t.Fatalf("want ApiError, got %v", err)
	}
	eq(t, ae.Status, 409)
	eq(t, ae.Code, "RUNNING_LIMIT")
	if !strings.Contains(ae.Hint, "stop another") {
		t.Fatal(ae.Hint)
	}
}

func TestBrowserTargetsFlattenAndServerHintWins(t *testing.T) {
	kl, _, log := fake(t, func(s seen) (int, any) {
		if s.Body["action"] == "click" {
			return 400, map[string]any{"code": "AMBIGUOUS", "message": "3 match", "hint": "add nth"}
		}
		return 200, map[string]any{"ok": true}
	})
	b := kl.Boxes
	b.BrowserType(BrowserType{Box: "b", Target: Target{Text: "Message", Nth: Ptr(int64(1))}, Value: "hi"})
	eq(t, log()[0].Body, map[string]any{"text": "Message", "nth": float64(1), "value": "hi", "action": "type"})
	b.BrowserSnapshot(BrowserSnapshot{Box: "b", MaxChars: 2000, InteractiveOnly: true, Offset: 40})
	eq(t, log()[1].Body, map[string]any{"max_chars": float64(2000), "interactive_only": true, "offset": float64(40), "action": "snapshot"})
	_, err := b.BrowserClick(BrowserClick{Box: "b", Target: Target{Point: &Point{1, 2}}})
	var ae *ApiError
	if !errors.As(err, &ae) {
		t.Fatalf("want ApiError, got %v", err)
	}
	eq(t, ae.Code, "AMBIGUOUS")
	eq(t, ae.Hint, "add nth")
	eq(t, log()[2].Path, "/v1/boxes/b/browser/actions")
	b.BrowserNavigate("b", "https://example.com", "")
	eq(t, log()[3].Body, map[string]any{"url": "https://example.com", "action": "navigate"})
	b.BrowserDoor("b", "view")
	eq(t, log()[4].Path, "/v1/boxes/b/browser/door")
	eq(t, log()[4].Body, map[string]any{"mode": "view"})
	b.BrowserControl("b", "take")
	eq(t, log()[5].Path, "/v1/boxes/b/browser/control")
	eq(t, log()[5].Body, map[string]any{"action": "take"})
}

func TestAskHumanCallsAgainWhileWaiting(t *testing.T) {
	n := 0
	kl, _, log := fake(t, func(seen) (int, any) {
		if n++; n < 3 {
			return 200, map[string]any{"state": "waiting", "handedBack": false, "remaining_secs": 10}
		}
		return 200, map[string]any{"state": "handed_back", "handedBack": true, "controller": "agent"}
	})
	r, err := kl.Boxes.BrowserAskHuman(AskHuman{Box: "b", Reason: "captcha", WaitSecs: 300})
	if err != nil {
		t.Fatal(err)
	}
	eq(t, r.State, "handed_back")
	eq(t, len(log()), 3)
	eq(t, log()[0].Body, map[string]any{"action": "ask_human", "reason": "captcha", "wait_secs": float64(300)})
}

func TestBoxesRoutes(t *testing.T) {
	kl, _, log := fake(t, func(s seen) (int, any) { return 200, map[string]any{} })
	if _, err := kl.Boxes.Create(CreateBox{Box: "acme/notes", SizeGb: 2, Capabilities: []string{"code"}}); err != nil {
		t.Fatal(err)
	}
	if _, err := kl.Boxes.Enable("notes", "", BoxCode{MemoryMb: 256}); err != nil {
		t.Fatal(err)
	}
	if _, err := kl.Boxes.Disable("notes", ""); err != nil {
		t.Fatal(err)
	}
	if _, err := kl.ToolBoxes.Control("cad", "take"); err != nil {
		t.Fatal(err)
	}
	l := log()
	eq(t, []string{l[0].Method, l[0].Path}, []string{"POST", "/v1/boxes"})
	eq(t, l[0].Body, map[string]any{"name": "notes", "team": "acme", "size_gb": float64(2), "capabilities": []any{"code"}})
	eq(t, []string{l[1].Method, l[1].Path}, []string{"PUT", "/v1/boxes/notes/capabilities/code"})
	eq(t, l[1].Body, map[string]any{"limits": map[string]any{"memoryMb": float64(256)}})
	eq(t, []string{l[2].Method, l[2].Path}, []string{"DELETE", "/v1/boxes/notes/capabilities/code"})
	eq(t, []string{l[3].Path}, []string{"/v1/tool-boxes/cad/control"})
	eq(t, l[3].Body, map[string]any{"action": "take"})
}
