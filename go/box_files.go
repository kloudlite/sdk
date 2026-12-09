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
	"strings"
)

// filesPutMax is the most one PUT body may hold; a larger file goes up in
// filesChunk pieces (vars so a test can lower them).
var (
	filesPutMax int64 = 64 << 20
	filesChunk  int64 = 16 << 20
)

// Ls lists a folder of the box: {entries: [{name, type, size, ...}], next_cursor}.
// Every page is followed, so next_cursor is nil.
func (s *Boxes) Ls(box, path string) (any, error) {
	entries, cursor := []any{}, ""
	for {
		r, err := s.work("read", box, "GET", "/list", kv(nil, "path", path, "cursor", nilIf(cursor)), "files")
		if err != nil {
			return nil, err
		}
		m, _ := r.(map[string]any)
		page, _ := m["entries"].([]any)
		entries = append(entries, page...)
		if cursor, _ = m["next_cursor"].(string); cursor == "" {
			return map[string]any{"entries": entries, "next_cursor": nil}, nil
		}
	}
}

func nilIf(s string) any {
	if s == "" {
		return nil
	}
	return s
}

// Stat answers one entry: {name, type, size, ...}.
func (s *Boxes) Stat(box, path string) (any, error) {
	return s.work("read", box, "GET", "/stat", kv(nil, "path", path), "files")
}

// Read answers a file's bytes.
func (s *Boxes) Read(box, path string) ([]byte, error) {
	resp, err := s.file("read", box, "GET", "/content", url.Values{"path": {path}}, nil, -1, false)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	return io.ReadAll(resp.Body)
}

func (s *Boxes) ReadText(box, path string) (string, error) {
	b, err := s.Read(box, path)
	return string(b), err
}

// Write creates or replaces a file, up to 64 MiB (Upload takes more):
// {path, size, etag}. makeParents creates its missing folders.
func (s *Boxes) Write(box, path string, data []byte, makeParents bool) (any, error) {
	if int64(len(data)) > filesPutMax {
		return nil, errors.New("Write takes at most 64 MiB; use Upload for a larger file")
	}
	q := url.Values{"path": {path}}
	if makeParents {
		q.Set("mkdirs", "true")
	}
	return s.fileJSON("write", box, "PUT", "/content", q, bytes.NewReader(data), int64(len(data)), false)
}

func (s *Boxes) WriteString(box, path, data string, makeParents bool) (any, error) {
	return s.Write(box, path, []byte(data), makeParents)
}

func (s *Boxes) Mkdir(box, path string, parents bool) (any, error) {
	return s.work("write", box, "POST", "/mkdir", map[string]any{"path": path, "parents": parents}, "files")
}

// Move renames src to dst; an existing dst is a conflict.
func (s *Boxes) Move(box, src, dst string) (any, error) {
	return s.work("write", box, "POST", "/move", map[string]any{"from": src, "to": dst, "overwrite": false}, "files")
}

// Rm deletes a file or an empty folder; recursive also a folder with content.
func (s *Boxes) Rm(box, path string, recursive bool) error {
	q := url.Values{"path": {path}}
	if recursive {
		q.Set("recursive", "true")
	}
	resp, err := s.file("write", box, "DELETE", "/content", q, nil, -1, false)
	if err == nil {
		resp.Body.Close()
	}
	return err
}

// Download streams a file to localPath and answers the byte count.
func (s *Boxes) Download(box, path, localPath string) (int64, error) {
	resp, err := s.file("read", box, "GET", "/content", url.Values{"path": {path}}, nil, -1, true)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	f, err := os.Create(localPath)
	if err != nil {
		return 0, err
	}
	n, err := io.Copy(f, resp.Body)
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	return n, err
}

// Upload streams localPath up to path, creating its folders. Up to 64 MiB is one
// PUT; a larger file goes up in 16 MiB chunks (POST /uploads, PUT
// /uploads/{id}?offset=, POST /uploads/{id}/commit).
func (s *Boxes) Upload(box, localPath, path string) (any, error) {
	f, err := os.Open(localPath)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return nil, err
	}
	size := st.Size()
	if size <= filesPutMax {
		return s.fileJSON("write", box, "PUT", "/content", url.Values{"path": {path}, "mkdirs": {"true"}}, f, size, true)
	}
	start, err := s.fileJSON("write", box, "POST", "/uploads", url.Values{"path": {path}, "size": {fmt.Sprint(size)}}, nil, -1, false)
	if err != nil {
		return nil, err
	}
	id, _ := start.(map[string]any)["upload"].(string)
	for off := int64(0); off < size; off += filesChunk {
		n := min(filesChunk, size-off)
		q := url.Values{"offset": {fmt.Sprint(off)}}
		resp, err := s.file("write", box, "PUT", "/uploads/"+id, q, io.NewSectionReader(f, off, n), n, true)
		if err != nil {
			return nil, err
		}
		resp.Body.Close()
	}
	return s.fileJSON("write", box, "POST", "/uploads/"+id+"/commit", nil, nil, -1, false)
}

func (s *Boxes) fileJSON(mode, box, method, path string, q url.Values, body io.Reader, size int64, stream bool) (any, error) {
	resp, err := s.file(mode, box, method, path, q, body, size, stream)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil || len(raw) == 0 {
		return nil, err
	}
	var out any
	return out, json.Unmarshal(raw, &out)
}

// file is a raw request to the files door; size < 0 means no body, stream drops
// the overall time limit (a big file takes as long as it takes). A non-2xx
// answer is an *ApiError.
func (s *Boxes) file(mode, box, method, path string, q url.Values, body io.Reader, size int64, stream bool) (*http.Response, error) {
	var door struct{ URL, Token string }
	if err := s.at("POST", box, "/files", nil, map[string]string{"mode": mode}, &door); err != nil {
		return nil, err
	}
	u := strings.TrimRight(door.URL, "/") + path
	if len(q) > 0 {
		u += "?" + q.Encode()
	}
	if size == 0 {
		body = http.NoBody
	}
	req, err := http.NewRequest(method, u, body)
	if err != nil {
		return nil, err
	}
	if size >= 0 {
		req.ContentLength = size
		req.Header.Set("Content-Type", "application/octet-stream")
	}
	req.Header.Set("User-Agent", "kloudlite-sdk-go/"+Version)
	req.Header.Set("Authorization", "Bearer "+door.Token)
	hc := s.c.http
	if stream {
		hc = &http.Client{}
	}
	resp, err := hc.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		defer resp.Body.Close()
		raw, _ := io.ReadAll(resp.Body)
		return nil, apiError(resp.StatusCode, raw)
	}
	return resp, nil
}
