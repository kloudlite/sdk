# Kloudlite SDK for Ruby

```sh
gem install kloudlite-sdk
```

```ruby
require "kloudlite"

kl = Kloudlite::Client.new # uses the credentials of `kloudlite login`
```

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

A refusal is an `ApiError` with a `code` and a `hint` (the server's, else the SDK's):

```ruby
begin
  kl.tool_boxes.start(box: "acme/cad")
rescue Kloudlite::ApiError => e
  puts "#{e.status} #{e.code}: #{e.hint}" # 409 RUNNING_LIMIT: stop another running box first, ...
end
```
