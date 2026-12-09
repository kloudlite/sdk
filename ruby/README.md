# Kloudlite SDK for Ruby

```sh
gem install kloudlite-sdk
```

```ruby
require "kloudlite"

kl = Kloudlite::Client.new # uses the login of `kode login`
```

The clients use the login of `kode`: run `kode login` once and a client needs no arguments. The origin and the token come from the first source that has each: the argument, then `KODE_URL` and `KODE_TOKEN`, then `api` and `token` in `config.json` in `~/.config/kode` (`KODE_CONFIG_DIR` moves the folder). A missing or expired login stops with an error that says to run `kode login`.

A snapshot push is a storage commit; a tag names one and moves only when asked:

```ruby
kl.workspaces.take_snapshot(workspace: "api", tag: "wip-auth", labels: ["auth"])
kl.volumes.list(label: "auth")
kl.volumes.describe(owner: "acme", name: "api-home", description: "API dev home")
kl.volumes.set_tag(owner: "acme", name: "api-home", tag: "base", version: 4)
kl.volumes.delete_tag(owner: "acme", name: "api-home", tag: "wip-auth")
```

A tool box is one engine in a VM of its own; `forma` models in 3D. Its renders and exports come back through the same call:

```ruby
kl.tool_boxes.create(box: "acme/cad", kind: "forma")
r = kl.tool_boxes.eval(box: "acme/cad", code: "cube(10)", out: ["a.png"])
r["images"][0]["png"]                                  # base64 PNG
kl.tool_boxes.export(box: "acme/cad", path: "out/plate.step")["paths"]
File.binwrite("plate.step", kl.tool_boxes.download(box: "acme/cad", path: "out/plate.step"))
url = kl.tool_boxes.embed_url(box: "acme/cad")         # put it in an <iframe src=...>
```

## Boxes

A box is a folder of files with capabilities turned on one by one: `code`, `browser`, `authenticator`, `data`, `documents`, `media`, `git`, `ask`, `publish`, `endpoint`, `mail`, `sheet`, `board` and `search`, plus the always-on `grep`, `diff`, `pack` and `unpack`. `capabilities` lists them (`on`, `available`, `sensitive`); `enable` and `disable` take any of them, with the capability's own settings. Each operation is one method named `<capability>_<verb>` (`data_query`, `mail_send`, `ask_question`, ...), and the SDK opens the door the call needs. A box cannot answer its own question; that is the console's.

```ruby
b = kl.boxes
b.enable(box: "notes", capability: "data")
r = b.data_query(box: "notes", sql: "select count(*) from 'sales.csv'")
hits = b.grep(box: "notes", pattern: "TODO", limit: 20)
```

A box's files are `ls`, `stat`, `read`, `read_text`, `write`, `mkdir`, `move`, `rm`, `download` and `upload`:

```ruby
b.write(box: "notes", path: "docs/a.txt", data: "hello", make_parents: true)
text = b.read_text(box: "notes", path: "docs/a.txt")
b.upload(box: "notes", local_path: "./report.pdf", path: "docs/report.pdf") # streams; over 64 MiB in chunks
b.download(box: "notes", path: "docs/report.pdf", local_path: "./copy.pdf")
```

A refusal is an `ApiError` with a `code` and a `hint` (the server's, else the SDK's):

```ruby
begin
  kl.tool_boxes.start(box: "acme/cad")
rescue Kloudlite::ApiError => e
  puts "#{e.status} #{e.code}: #{e.hint}" # 409 RUNNING_LIMIT: stop another running box first, ...
end
```
