package kloudlite

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLoginIsTheKodeConfigFile(t *testing.T) {
	dir := t.TempDir()
	for _, k := range []string{"KODE_URL", "KODE_TOKEN", "KLOUDLITE_URL", "KLOUDLITE_TOKEN", "KLOUDLITE_CONFIG_DIR", "XDG_CONFIG_HOME"} {
		t.Setenv(k, "")
	}
	t.Setenv("KODE_CONFIG_DIR", dir)
	write := func(doc string) { os.WriteFile(filepath.Join(dir, "config.json"), []byte(doc), 0o600) }

	write(`{"api":"https://x.test/","token":"tok","expires_at":"2999-01-01T00:00:00Z","username":"u"}`)
	c := New(Options{})
	eq(t, [3]any{c.baseURL, c.token, c.Err()}, [3]any{"https://x.test", "tok", error(nil)})

	t.Setenv("KODE_URL", "https://env.test")
	t.Setenv("KODE_TOKEN", "envtok")
	c = New(Options{})
	eq(t, [2]string{c.baseURL, c.token}, [2]string{"https://env.test", "envtok"})
	eq(t, New(Options{Token: "arg"}).token, "arg")
	t.Setenv("KODE_URL", "")
	t.Setenv("KODE_TOKEN", "")

	write(`{"api":"https://dev.kloudlite.io","token":"tok","expires_at":"2999-01-01T00:00:00Z"}`)
	eq(t, New(Options{}).baseURL, "https://dev.kodespace.io")

	write(`{"api":"https://x.test","token":"tok","expires_at":"2001-01-01T00:00:00Z"}`)
	if err := New(Options{}).Err(); err == nil || !strings.Contains(err.Error(), "kode login") || !strings.Contains(err.Error(), "expired") {
		t.Fatalf("expired login: %v", err)
	}
	os.Remove(filepath.Join(dir, "config.json"))
	if err := New(Options{}).Err(); err == nil || err.Error() != NoLogin {
		t.Fatalf("missing login: %v", err)
	}
}

func TestBoxFilesGoThroughTheFilesDoor(t *testing.T) {
	var base string
	kl, _, log := fake(t, func(s seen) (int, any) {
		if strings.HasPrefix(s.Path, "/v1/boxes/docs/files") {
			return 200, map[string]any{"url": base + "/files/vol-1", "token": "door"}
		}
		return 200, map[string]any{"entries": []any{}, "upload": "u1"}
	})
	base = kl.baseURL
	b := kl.Boxes
	b.WriteString("docs", "/a.txt", "hi", true)
	b.Mkdir("docs", "/d", true)
	b.Move("docs", "/a", "/b")
	b.Rm("docs", "/d", true)
	b.Ls("docs", "/")
	b.Stat("docs", "/a")
	var got, modes []string
	for _, s := range log() {
		if strings.HasPrefix(s.Path, "/files/vol-1") {
			got = append(got, s.Method+" "+s.Path)
			eq(t, s.Auth, "Bearer door")
		} else if m, ok := s.Body["mode"].(string); ok {
			modes = append(modes, m)
		}
	}
	eq(t, got, []string{
		"PUT /files/vol-1/content?mkdirs=true&path=%2Fa.txt",
		"POST /files/vol-1/mkdir",
		"POST /files/vol-1/move",
		"DELETE /files/vol-1/content?path=%2Fd&recursive=true",
		"GET /files/vol-1/list?path=%2F",
		"GET /files/vol-1/stat?path=%2Fa",
	})
	eq(t, modes, []string{"write", "write", "write", "write", "read", "read"})
}

func TestLargeUploadGoesUpInChunks(t *testing.T) {
	filesPutMax, filesChunk = 4, 4
	t.Cleanup(func() { filesPutMax, filesChunk = 64<<20, 16<<20 })
	var base string
	kl, _, log := fake(t, func(s seen) (int, any) {
		if strings.HasPrefix(s.Path, "/v1/boxes/docs/files") {
			return 200, map[string]any{"url": base + "/files/vol-1", "token": "door"}
		}
		return 200, map[string]any{"upload": "u1"}
	})
	base = kl.baseURL
	p := filepath.Join(t.TempDir(), "u")
	os.WriteFile(p, []byte("abcdefghij"), 0o600)
	if _, err := kl.Boxes.Upload("docs", p, "/big"); err != nil {
		t.Fatal(err)
	}
	var got []string
	for _, s := range log() {
		if strings.Contains(s.Path, "/uploads") {
			got = append(got, s.Method+" "+s.Path)
		}
	}
	eq(t, got, []string{"POST /files/vol-1/uploads?path=%2Fbig&size=10", "PUT /files/vol-1/uploads/u1?offset=0",
		"PUT /files/vol-1/uploads/u1?offset=4", "PUT /files/vol-1/uploads/u1?offset=8", "POST /files/vol-1/uploads/u1/commit"})
}
