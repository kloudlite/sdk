package kloudlite

import (
	"fmt"
	"net/url"
	"strings"
)

// A box's capabilities, one method per documented operation, named <Cap><Verb>.
// A method takes the box, its required fields, and opt: the optional request
// fields under their wire names (nil for none). The answer is the parsed JSON.
// Each posts a door (POST /v1/boxes/{id}/files) for the mode its route needs,
// write when it changes the box, and calls it with the door's token.

// BoxCapability is one row of Capabilities.
type BoxCapability struct {
	Name      string `json:"name"`
	On        bool   `json:"on"`
	Available bool   `json:"available"`
	Sensitive bool   `json:"sensitive"`
}

// Capabilities lists all fourteen capabilities of the box.
func (s *Boxes) Capabilities(box string) ([]BoxCapability, error) {
	var out []BoxCapability
	err := s.at("GET", box, "/capabilities", nil, nil, &out)
	return out, err
}

// kv is opt plus the pairs given (a new map; nil values left out).
func kv(opt map[string]any, pairs ...any) map[string]any {
	m := map[string]any{}
	for k, v := range opt {
		m[k] = v
	}
	for i := 0; i+1 < len(pairs); i += 2 {
		if pairs[i+1] != nil {
			m[pairs[i].(string)] = pairs[i+1]
		}
	}
	return m
}

// work calls a box's files door: POST /files for mode, then path under its
// url, moved to /boxwork/ for the work service (svc "files" keeps kode-files).
// GET and DELETE send args as the query, the rest as the body.
func (s *Boxes) work(mode, box, method, path string, args map[string]any, svc string) (any, error) {
	var door struct{ URL, Token string }
	if err := s.at("POST", box, "/files", nil, map[string]string{"mode": mode}, &door); err != nil {
		return nil, err
	}
	base := door.URL
	if svc != "files" {
		base = strings.Replace(base, "/files/", "/boxwork/", 1)
	}
	ide := NewIde(IdeOptions{URL: base, Token: door.Token})
	if method == "GET" || method == "DELETE" {
		q := url.Values{}
		for k, v := range args {
			q.Set(k, fmt.Sprint(v))
		}
		if len(q) > 0 {
			path += "?" + q.Encode()
		}
		args = nil
	}
	return ide.send(method, path, args)
}

func (s *Boxes) any(method, box, tail string, body any) (any, error) {
	var out any
	err := s.at(method, box, tail, nil, body, &out)
	return out, err
}

// Grep answers {matches: [{path, line, text}], truncated}; opt: path, limit.
func (s *Boxes) Grep(box, pattern string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/grep", kv(opt, "pattern", pattern), "files")
}

func (s *Boxes) Diff(box, path, to string) (any, error) {
	return s.work("read", box, "GET", "/diff", kv(nil, "path", path, "to", to), "files")
}

// Pack archives path into to (.zip, .tar, .tar.gz, .tar.zst).
func (s *Boxes) Pack(box, path, to string) (any, error) {
	return s.work("write", box, "POST", "/pack", kv(nil, "path", path, "to", to), "files")
}

func (s *Boxes) Unpack(box, path, to string) (any, error) {
	return s.work("write", box, "POST", "/unpack", kv(nil, "path", path, "to", to), "files")
}

func (s *Boxes) BrowserStart(box string) (any, error) {
	return s.any("POST", box, "/browser/start", nil)
}

func (s *Boxes) BrowserStop(box string) (any, error) { return s.any("POST", box, "/browser/stop", nil) }

// BrowserAction runs one action of the browser tool, as BrowserSandboxes.Act.
func (s *Boxes) BrowserAction(box, action string, args map[string]any) (any, error) {
	return s.any("POST", box, "/browser/actions", kv(args, "action", action))
}

// AuthenticatorAdd keeps the TOTP secret of an otpauth://totp/ URI, which never
// comes back out; opt: name.
func (s *Boxes) AuthenticatorAdd(box, uri string, opt map[string]any) (any, error) {
	return s.any("POST", box, "/authenticator", kv(opt, "uri", uri))
}

func (s *Boxes) AuthenticatorList(box string) (any, error) {
	return s.any("GET", box, "/authenticator", nil)
}

func (s *Boxes) AuthenticatorCode(box, name string) (any, error) {
	return s.any("POST", box, "/authenticator/"+seg(name)+"/code", nil)
}

func (s *Boxes) AuthenticatorRm(box, name string) (any, error) {
	return s.any("DELETE", box, "/authenticator/"+seg(name), nil)
}

// DataQuery runs SQL over the box's files and tables (a write door); opt: to
// writes the rows to a file.
func (s *Boxes) DataQuery(box, sql string, opt map[string]any) (any, error) {
	return s.work("write", box, "POST", "/data/query", kv(opt, "sql", sql), "")
}

func (s *Boxes) DataTables(box string) (any, error) {
	return s.work("read", box, "GET", "/data/tables", nil, "")
}

// DataDescribe describes a table or a file; opt: name or path.
func (s *Boxes) DataDescribe(box string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/data/describe", opt, "")
}

func (s *Boxes) documents(mode, box, verb string, args map[string]any) (any, error) {
	return s.work(mode, box, "POST", "/documents/"+verb, args, "")
}

func (s *Boxes) DocumentsText(box, doc string) (any, error) {
	return s.documents("read", box, "text", kv(nil, "doc", doc))
}

func (s *Boxes) DocumentsInfo(box, doc string) (any, error) {
	return s.documents("read", box, "info", kv(nil, "doc", doc))
}

// DocumentsConvert converts by out's extension; opt: sheet.
func (s *Boxes) DocumentsConvert(box, doc, out string, opt map[string]any) (any, error) {
	return s.documents("write", box, "convert", kv(opt, "doc", doc, "out", out))
}

// DocumentsRender renders PDF pages to out/page-N.png; opt: pages, dpi.
func (s *Boxes) DocumentsRender(box, doc, out string, opt map[string]any) (any, error) {
	return s.documents("write", box, "render", kv(opt, "doc", doc, "out", out))
}

// DocumentsOcr reads an image or PDF pages; opt: pages.
func (s *Boxes) DocumentsOcr(box, doc string, opt map[string]any) (any, error) {
	return s.documents("read", box, "ocr", kv(opt, "doc", doc))
}

// DocumentsPdf: op is merge (docs), split (doc) or pages (keep pages of doc);
// opt: doc, docs, pages.
func (s *Boxes) DocumentsPdf(box, op, out string, opt map[string]any) (any, error) {
	return s.documents("write", box, "pdf", kv(opt, "op", op, "out", out))
}

// DocumentsWrite writes out (.docx, .xlsx, .pptx); opt: blocks, sheets, template, replace.
func (s *Boxes) DocumentsWrite(box, out string, opt map[string]any) (any, error) {
	return s.documents("write", box, "write", kv(opt, "out", out))
}

func (s *Boxes) MediaProbe(box, path string) (any, error) {
	return s.work("read", box, "GET", "/media/probe", kv(nil, "path", path), "")
}

func (s *Boxes) media(box, op, path string, to any, opt map[string]any) (any, error) {
	return s.work("write", box, "POST", "/media/"+op, kv(opt, "path", path, "to", to), "")
}

// MediaConvert, MediaTrim, MediaThumbnail, MediaFrames and MediaTranscribe
// write to; opt: height (convert, trim, thumbnail, frames), start_s and end_s
// (trim), at_s (thumbnail), every_s and max_frames (frames), transcript and
// language (transcribe, whose to is optional: "" leaves it out).
func (s *Boxes) MediaConvert(box, path, to string, opt map[string]any) (any, error) {
	return s.media(box, "convert", path, to, opt)
}

func (s *Boxes) MediaTrim(box, path, to string, opt map[string]any) (any, error) {
	return s.media(box, "trim", path, to, opt)
}

func (s *Boxes) MediaThumbnail(box, path, to string, opt map[string]any) (any, error) {
	return s.media(box, "thumbnail", path, to, opt)
}

func (s *Boxes) MediaFrames(box, path, to string, opt map[string]any) (any, error) {
	return s.media(box, "frames", path, to, opt)
}

func (s *Boxes) MediaTranscribe(box, path, to string, opt map[string]any) (any, error) {
	var t any
	if to != "" {
		t = to
	}
	return s.media(box, "transcribe", path, t, opt)
}

// MediaJob reads a long call's job, which answered "running" with its id.
func (s *Boxes) MediaJob(box, jobID string) (any, error) {
	return s.work("read", box, "GET", "/media/job", kv(nil, "id", jobID), "")
}

// GitClone clones an https url; opt: repo, branch, depth, token, user.
func (s *Boxes) GitClone(box, url string, opt map[string]any) (any, error) {
	return s.work("write", box, "POST", "/git/clone", kv(opt, "url", url), "")
}

func (s *Boxes) GitStatus(box, repo string) (any, error) {
	return s.work("read", box, "GET", "/git/status", kv(nil, "repo", repo), "")
}

// GitLog opt: rev, limit.
func (s *Boxes) GitLog(box, repo string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/git/log", kv(opt, "repo", repo), "")
}

// GitDiff opt: from, to, staged, path.
func (s *Boxes) GitDiff(box, repo string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/git/diff", kv(opt, "repo", repo), "")
}

// GitShow opt: rev, path.
func (s *Boxes) GitShow(box, repo string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/git/show", kv(opt, "repo", repo), "")
}

// GitBranch: op list (default, a read door), create or switch (a write door);
// opt: op, name, from.
func (s *Boxes) GitBranch(box, repo string, opt map[string]any) (any, error) {
	mode := "read"
	if op, _ := opt["op"].(string); op != "" && op != "list" {
		mode = "write"
	}
	return s.work(mode, box, "POST", "/git/branch", kv(opt, "repo", repo), "")
}

func (s *Boxes) GitAdd(box, repo string, paths []string) (any, error) {
	return s.work("write", box, "POST", "/git/add", kv(nil, "repo", repo, "paths", paths), "")
}

func (s *Boxes) GitCommit(box, repo, message string) (any, error) {
	return s.work("write", box, "POST", "/git/commit", kv(nil, "repo", repo, "message", message), "")
}

// GitPull opt: token, user.
func (s *Boxes) GitPull(box, repo string, opt map[string]any) (any, error) {
	return s.work("write", box, "POST", "/git/pull", kv(opt, "repo", repo), "")
}

// GitPush opt: branch, token, user.
func (s *Boxes) GitPush(box, repo string, opt map[string]any) (any, error) {
	return s.work("write", box, "POST", "/git/push", kv(opt, "repo", repo), "")
}

// AskQuestion asks the person a question; kind is approve, choice, text or
// secret; opt: options. Answering is the console's alone. 201 with the id.
func (s *Boxes) AskQuestion(box, kind, question string, opt map[string]any) (any, error) {
	return s.any("POST", box, "/ask", kv(opt, "kind", kind, "question", question))
}

func (s *Boxes) AskList(box string) (any, error) { return s.any("GET", box, "/ask", nil) }

// AskWait is one long-poll (wait seconds, 0 for the default); the answer is
// null until answered, so call again.
func (s *Boxes) AskWait(box, questionID string, wait int64) (any, error) {
	q := url.Values{}
	if wait != 0 {
		q.Set("wait", fmt.Sprint(wait))
	}
	var out any
	err := s.at("GET", box, "/ask/"+seg(questionID), q, nil, &out)
	return out, err
}

func (s *Boxes) AskCancel(box, questionID string) (any, error) {
	return s.any("DELETE", box, "/ask/"+seg(questionID), nil)
}

func (s *Boxes) MailAddress(box string) (any, error) {
	return s.work("read", box, "GET", "/mail/address", nil, "files")
}

// MailList is the inbox, newest first; opt: limit.
func (s *Boxes) MailList(box string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/mail/list", opt, "files")
}

// MailRead reads one inbox message by its path; saveTo (non-empty) also saves
// its attachments there, with a write door.
func (s *Boxes) MailRead(box, message, saveTo string) (any, error) {
	if saveTo != "" {
		return s.work("write", box, "POST", "/mail/read?"+url.Values{"path": {message}, "to": {saveTo}}.Encode(), nil, "files")
	}
	return s.work("read", box, "GET", "/mail/read", kv(nil, "path", message), "files")
}

// MailSend sends to recipients; opt: text, html, attachments, reply_to.
func (s *Boxes) MailSend(box string, recipients []string, subject string, opt map[string]any) (any, error) {
	return s.work("write", box, "POST", "/mail/send", kv(opt, "to", recipients, "subject", subject), "")
}

// MailSent lists what was sent, newest first; opt: limit.
func (s *Boxes) MailSent(box string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/mail/sent", opt, "")
}

func (s *Boxes) SheetList(box string) (any, error) {
	return s.work("read", box, "GET", "/sheet/list", nil, "")
}

func (s *Boxes) SheetCreate(box, workbook string) (any, error) {
	return s.work("write", box, "POST", "/sheet/create", kv(nil, "workbook", workbook), "")
}

// SheetRead opt: sheet, range.
func (s *Boxes) SheetRead(box, workbook string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/sheet/read", kv(opt, "workbook", workbook), "")
}

// SheetWrite opt: sheet.
func (s *Boxes) SheetWrite(box, workbook string, cells any, opt map[string]any) (any, error) {
	return s.work("write", box, "POST", "/sheet/write", kv(opt, "workbook", workbook, "cells", cells), "")
}

func (s *Boxes) SheetImport(box, workbook, xlsx string) (any, error) {
	return s.work("write", box, "POST", "/sheet/import", kv(nil, "workbook", workbook, "xlsx", xlsx), "")
}

func (s *Boxes) SheetExport(box, workbook, xlsx string) (any, error) {
	return s.work("write", box, "POST", "/sheet/export", kv(nil, "workbook", workbook, "xlsx", xlsx), "")
}

func (s *Boxes) SheetDelete(box, workbook string) (any, error) {
	return s.work("write", box, "POST", "/sheet/delete", kv(nil, "workbook", workbook), "")
}

func (s *Boxes) BoardNote(box, note string) (any, error) {
	return s.work("write", box, "POST", "/board/notes", kv(nil, "note", note), "")
}

// BoardNotes opt: after.
func (s *Boxes) BoardNotes(box string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/board/notes", opt, "")
}

func (s *Boxes) BoardGet(box, key string) (any, error) {
	return s.work("read", box, "GET", "/board/kv", kv(nil, "key", key), "")
}

// BoardSet sets a key; opt: version, so it only sets while it is that version.
func (s *Boxes) BoardSet(box, key string, value any, opt map[string]any) (any, error) {
	return s.work("write", box, "PUT", "/board/kv", kv(opt, "key", key, "value", value), "")
}

// BoardDelete opt: version.
func (s *Boxes) BoardDelete(box, key string, opt map[string]any) (any, error) {
	return s.work("write", box, "DELETE", "/board/kv", kv(opt, "key", key), "")
}

// BoardKeys opt: prefix.
func (s *Boxes) BoardKeys(box string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/board/keys", opt, "")
}

// BoardLock takes a lease lock; opt: ttl_secs. The answer's fence goes to
// BoardRenew and BoardUnlock.
func (s *Boxes) BoardLock(box, lock string, opt map[string]any) (any, error) {
	return s.work("write", box, "POST", "/board/lock", kv(opt, "lock", lock), "")
}

// BoardRenew opt: ttl_secs.
func (s *Boxes) BoardRenew(box, lock string, fence int64, opt map[string]any) (any, error) {
	return s.work("write", box, "POST", "/board/renew", kv(opt, "lock", lock, "fence", fence), "")
}

func (s *Boxes) BoardUnlock(box, lock string, fence int64) (any, error) {
	return s.work("write", box, "POST", "/board/unlock", kv(nil, "lock", lock, "fence", fence), "")
}

func (s *Boxes) BoardPublish(box string, event any) (any, error) {
	return s.work("write", box, "POST", "/board/events", kv(nil, "event", event), "")
}

// BoardEvents long-polls; opt: after, wait_secs.
func (s *Boxes) BoardEvents(box string, opt map[string]any) (any, error) {
	return s.work("read", box, "GET", "/board/events", opt, "")
}

// SearchQuery opt: path, type, limit.
func (s *Boxes) SearchQuery(box, query string, opt map[string]any) (any, error) {
	return s.work("read", box, "POST", "/search/query", kv(opt, "query", query), "")
}

func (s *Boxes) SearchIndex(box string) (any, error) {
	return s.work("read", box, "POST", "/search/index", map[string]any{}, "")
}

func (s *Boxes) SearchStatus(box string) (any, error) {
	return s.work("read", box, "GET", "/search/status", nil, "")
}

// SearchReset deletes the index (a write door).
func (s *Boxes) SearchReset(box string) (any, error) {
	return s.work("write", box, "POST", "/search/reset", map[string]any{}, "")
}
