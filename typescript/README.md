# Kloudlite SDK for TypeScript

```sh
npm install @kloudlite/sdk
```

```ts
import { Kloudlite } from "@kloudlite/sdk";

const kl = new Kloudlite(); // uses the credentials of `kloudlite login`
```

A snapshot push is a storage commit; a tag names one and moves only when asked:

```ts
await kl.workspaces.takeSnapshot({ workspace: "api", tag: "wip-auth", labels: ["auth"] });
await kl.volumes.list({ label: "auth" });
await kl.volumes.describe({ owner: "acme", name: "api-home", description: "API dev home" });
await kl.volumes.setTag({ owner: "acme", name: "api-home", tag: "base", version: 4 });
await kl.volumes.deleteTag({ owner: "acme", name: "api-home", tag: "wip-auth" });
```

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
