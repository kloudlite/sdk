# Kloudlite SDKs

Small clients for the Kloudlite API in Go, Python, TypeScript, Ruby and Java.
Each has no dependencies beyond its language's standard library. Every client
takes the API base URL and an optional Bearer token (omit it for anonymous
access to public data), returns decoded JSON (the Java client returns the raw
JSON string) and raises an error carrying the HTTP status and the server's
message.

A capsule is a disposable container that runs one command or one shell and is deleted when it exits. Pipeline jobs run in capsules.

The full manual is at <https://dev.kloudlite.io/docs>.

## Install

| Language   | How                                                                 |
| ---------- | ------------------------------------------------------------------- |
| Go         | `go get github.com/kloudlite/sdk/go`                                |
| Python     | copy `python/kloudlite.py` into your project                        |
| TypeScript | copy `typescript/index.ts` into your project (no npm package yet)   |
| Ruby       | copy `ruby/kloudlite.rb` into your project                          |
| Java       | copy `java/Kloudlite.java` into your project                        |

## Login

The clients use the login of `kode`: run `kode login` once and a client needs no arguments. The origin and the token come from the first source that has each: the argument, then `KODE_URL` and `KODE_TOKEN`, then `api` and `token` in `config.json` in `~/.config/kode` (`KODE_CONFIG_DIR` moves the folder). A missing or expired login stops with an error that says to run `kode login`.

## Every input is named

No call depends on argument order: keyword arguments in Python and Ruby, one
options object in TypeScript, one request struct in Go, one fluent params
object in Java. A workspace,
environment or netgroup is `"name"` (your own) or `"team/name"`.

## Example

List your workspaces.

Go

```go
kl := kloudlite.New(kloudlite.Options{BaseURL: "https://dev.kloudlite.io", Token: "…"})
workspaces, err := kl.Workspaces.List("")
```

Python

```python
from kloudlite import Kloudlite
kl = Kloudlite(base_url="https://dev.kloudlite.io", token="…")
workspaces = kl.workspaces.list()
```

TypeScript

```ts
import { Kloudlite } from "./index.ts";
const kl = new Kloudlite({ baseUrl: "https://dev.kloudlite.io", token: "…" });
const workspaces = await kl.workspaces.list();
```

Ruby

```ruby
require_relative "kloudlite"
kl = Kloudlite::Client.new(base_url: "https://dev.kloudlite.io", token: "…")
workspaces = kl.workspaces.list
```

Java

```java
Kloudlite kl = new Kloudlite(new Kloudlite.Options().baseUrl("https://dev.kloudlite.io").token("…"));
String workspaces = kl.workspaces().list(null);
```

## Snapshots and tags

A snapshot push is a storage commit of the workspace's or environment's volume;
its number is the snapshot's version (`v4`). A tag names one snapshot and moves
only when asked: a push with `tag` puts that tag on the new snapshot, moving it
from wherever it was, and a push without one is untagged (the answer carries
`tag`). A reference is `name` (its snapshot tagged `base`, else its newest),
`name@N`, `name@<tag>` or a snapshot id. Each client also describes a volume
(description and labels), lists volumes by label, and puts, moves or removes a
tag.

```go
kl.Workspaces.TakeSnapshot(kloudlite.TakeWorkspaceSnapshot{Workspace: "api", Tag: "wip-auth", Labels: []string{"auth"}})
kl.Volumes.SetTag(kloudlite.SetTag{Owner: "acme", Name: "api-home", Tag: "base", Version: 4})
kl.Volumes.DeleteTag(kloudlite.DeleteTag{Owner: "acme", Name: "api-home", Tag: "wip-auth"})
```

## Tool boxes (Go)

A tool box runs one engine (kind `forma`, 3D modeling) in a VM of its own. Actions go through a door; the SDK opens it for you.

```go
tb := kl.ToolBoxes
tb.Create(kloudlite.CreateToolBox{Box: "acme/cad", Kind: "forma"})
r, _ := tb.Eval(kloudlite.EvalForma{Box: "acme/cad", Code: "cube(1)", Out: []string{"a.png"}}) // r["images"][0]["png"] is base64
tb.Export(kloudlite.ExportForma{Box: "acme/cad", Path: "out/plate.step"}) // answers "paths"
step, _ := tb.Download(kloudlite.ToolBoxFile{Box: "acme/cad", Path: "out/plate.step"})
src, _ := tb.EmbedURL(kloudlite.EmbedToolBox{Box: "acme/cad"}) // an iframe src; it posts kode:toolbox:* messages
```

## Boxes

A box is a folder of files with capabilities turned on one by one: `code`, `browser`, `authenticator`, `data`, `documents`, `media`, `git`, `ask`, `publish`, `endpoint`, `mail`, `sheet`, `board` and `search`, plus the always-on `grep`, `diff`, `pack` and `unpack`. `capabilities` lists them (`on`, `available`, `sensitive`); `enable` and `disable` take any of them, with the capability's own settings. Each operation is one method named `<capability>_<verb>` (`data_query`, `mail_send`, `ask_question`, ...), and the SDK opens the door the call needs. A box cannot answer its own question; that is the console's.

Go methods are `DataQuery`, `MailSend`, `AskQuestion`, ...; required fields are arguments, optional ones go in the `opt` map under their wire names.

```go
b := kl.Boxes
b.Enable("notes", "data", kloudlite.BoxCode{})
r, _ := b.DataQuery("notes", "select count(*) from 'sales.csv'", nil)
hits, _ := b.Grep("notes", "TODO", map[string]any{"limit": 20})
```

A box's files are `Ls`, `Stat`, `Read`, `Write`, `Mkdir`, `Move`, `Rm`, `Download` and `Upload`:

```go
b.Write("notes", "docs/a.txt", []byte("hello"), true) // true: make the folders
text, _ := b.ReadText("notes", "docs/a.txt")
b.Upload("notes", "./report.pdf", "docs/report.pdf") // streams; over 64 MiB in chunks
b.Download("notes", "docs/report.pdf", "./copy.pdf")
```

A refusal is an `*ApiError` with `Code` and `Hint` (the server's, else the one in `kloudlite.ErrorHints`):

```go
var e *kloudlite.ApiError
if errors.As(err, &e) && e.Code == "RUNNING_LIMIT" { fmt.Println(e.Hint) }
```

A box's browser has typed helpers too (`b.BrowserNavigate`, `b.BrowserSnapshot`, `b.BrowserClick`, `b.BrowserType`, `b.BrowserWaitFor`, `b.BrowserAskHuman`, ...); a `Target` is a `Ref`, `Text` or `Point`.

## License

Apache-2.0, see [LICENSE](LICENSE).
