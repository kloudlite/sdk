# Kloudlite SDK for TypeScript

```sh
npm install @kloudlite/sdk
```

```ts
import { Kloudlite } from "@kloudlite/sdk";

const kl = new Kloudlite(); // uses the login of `kode login`
```

A snapshot push is a storage commit; a tag names one and moves only when asked:

```ts
await kl.workspaces.takeSnapshot({ workspace: "api", tag: "wip-auth", labels: ["auth"] });
await kl.volumes.list({ label: "auth" });
await kl.volumes.describe({ owner: "acme", name: "api-home", description: "API dev home" });
await kl.volumes.setTag({ owner: "acme", name: "api-home", tag: "base", version: 4 });
await kl.volumes.deleteTag({ owner: "acme", name: "api-home", tag: "wip-auth" });
```

## Login

The clients use the login of `kode`: run `kode login` once and a client needs no arguments. The origin and the token come from the first source that has each: the argument, then `KODE_URL` and `KODE_TOKEN`, then `api` and `token` in `config.json` in `~/.config/kode` (`KODE_CONFIG_DIR` moves the folder). A missing or expired login stops with an error that says to run `kode login`.

## Tool boxes

A tool box is one engine of a kind (`forma`, 3D modeling) in a VM of its own; its scene survives stop and start.

```ts
await kl.toolBoxes.create({ box: "bracket", kind: "forma" });
const r = await kl.toolBoxes.eval({ box: "bracket", code: "plate = box(80, 40, 4)", out: ["out/plate.png"] });
// r.images[0].png is the render, base64
const { paths } = await kl.toolBoxes.export({ box: "bracket", paths: ["out/plate.step", "out/plate.stl"] });
const step = await kl.toolBoxes.download({ box: "bracket", path: paths[0] }); // Uint8Array
```

Embed the live view in your product: mint the URL on your server, render it in an iframe, and listen for its messages.

```ts
import type { ToolBoxEmbedMessage } from "@kloudlite/sdk";

const src = await kl.toolBoxes.embedUrl({ box: "bracket", mode: "view", ttlSecs: 600 }); // server side
// browser side: <iframe src={src}>
window.addEventListener("message", (e: MessageEvent<ToolBoxEmbedMessage>) => {
  if (e.data?.type === "kode:toolbox:event") console.log(e.data.seq, e.data.action, e.data.ok, e.data.summary);
});
```

A refusal is an `ApiError` with `code` (`QUEUE_FULL`, `BAD_INPUT`, `NOT_CONTROLLER`, `HUMAN_IN_CONTROL`, …) and a `hint`:

```ts
try {
  await kl.toolBoxes.tx({ box: "bracket", action: "checkpoint", tag: "v1" });
} catch (e) {
  if (e instanceof ApiError && e.code === "STOPPED") await kl.toolBoxes.start({ box: "bracket" });
  else throw e;
}
```

Requires Node 20.16 or newer.

## Boxes

A box is a folder of files with capabilities turned on one by one: `code`, `browser`, `authenticator`, `data`, `documents`, `media`, `git`, `ask`, `publish`, `endpoint`, `mail`, `sheet`, `board` and `search`, plus the always-on `grep`, `diff`, `pack` and `unpack`. `capabilities` lists them (`on`, `available`, `sensitive`); `enable` and `disable` take any of them, with the capability's own settings. Each operation is one method named `<capability>_<verb>` (`data_query`, `mail_send`, `ask_question`, ...), and the SDK opens the door the call needs. A box cannot answer its own question; that is the console's.

Methods are camel case: `dataQuery`, `mailSend`, `askQuestion`.

```ts
const b = kl.boxes;
await b.enable({ box: "notes", capability: "data" });
const r = await b.dataQuery({ box: "notes", sql: "select count(*) from 'sales.csv'" });
const hits = await b.grep({ box: "notes", pattern: "TODO", limit: 20 });
```

A box's files are `ls`, `stat`, `read`, `readText`, `write`, `mkdir`, `move`, `rm`, `download` and `upload`:

```ts
await b.write({ box: "notes", path: "docs/a.txt", data: "hello", makeParents: true });
const text = await b.readText({ box: "notes", path: "docs/a.txt" });
await b.upload({ box: "notes", localPath: "./report.pdf", path: "docs/report.pdf" }); // streams; over 64 MiB in chunks
await b.download({ box: "notes", path: "docs/report.pdf", localPath: "./copy.pdf" });
```
