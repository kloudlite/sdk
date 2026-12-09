package kloudlite

import (
	"strings"
	"testing"
)

func TestBoxCapabilities(t *testing.T) {
	var base string
	kl, _, log := fake(t, func(s seen) (int, any) {
		if strings.HasPrefix(s.Path, "/v1/boxes/docs/files") {
			return 200, map[string]any{"url": base + "/files/vol-1", "token": "door", "mode": s.Body["mode"]}
		}
		if strings.HasSuffix(s.Path, "/capabilities") {
			return 200, []map[string]any{{"name": "mail", "on": false, "available": true, "sensitive": true}}
		}
		return 200, map[string]any{"ok": true}
	})
	base = kl.baseURL
	last := func() seen { l := log(); return l[len(l)-1] }

	if _, err := kl.Boxes.Capabilities("docs"); err != nil {
		t.Fatal(err)
	}
	eq(t, [2]string{last().Method, last().Path}, [2]string{"GET", "/v1/boxes/docs/capabilities"})

	kl.Boxes.Enable("docs", "mail", BoxCode{Settings: map[string]any{"name": "docs"}})
	eq(t, [2]string{last().Method, last().Path}, [2]string{"PUT", "/v1/boxes/docs/capabilities/mail"})
	eq(t, last().Body, map[string]any{"name": "docs"})

	kl.Boxes.AskQuestion("docs", "approve", "Ship?", nil)
	eq(t, [2]string{last().Method, last().Path}, [2]string{"POST", "/v1/boxes/docs/ask"})
	eq(t, last().Body, map[string]any{"kind": "approve", "question": "Ship?"})

	kl.Boxes.DataQuery("docs", "select 1", nil)
	l := log()
	eq(t, l[len(l)-2].Body, map[string]any{"mode": "write"})
	eq(t, [3]string{last().Method, last().Path, last().Auth}, [3]string{"POST", "/boxwork/vol-1/data/query", "Bearer door"})
	eq(t, last().Body, map[string]any{"sql": "select 1"})

	kl.Boxes.MailSend("docs", []string{"a@b.c"}, "hi", map[string]any{"text": "yo"})
	eq(t, last().Path, "/boxwork/vol-1/mail/send")
	eq(t, last().Body, map[string]any{"to": []any{"a@b.c"}, "subject": "hi", "text": "yo"})

	kl.Boxes.Grep("docs", "todo", map[string]any{"limit": 5})
	l = log()
	eq(t, l[len(l)-2].Body, map[string]any{"mode": "read"})
	eq(t, [2]string{last().Method, last().Path}, [2]string{"GET", "/files/vol-1/grep?limit=5&pattern=todo"})
}
