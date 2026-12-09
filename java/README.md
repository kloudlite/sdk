# Kloudlite SDK for Java

```xml
<dependency>
  <groupId>io.kloudlite</groupId>
  <artifactId>kloudlite-sdk</artifactId>
  <version>0.9.1</version>
</dependency>
```

Requires Java 11 or newer. No dependencies.

The clients use the login of `kode`: run `kode login` once and a client needs no arguments. The origin and the token come from the first source that has each: the argument, then `KODE_URL` and `KODE_TOKEN`, then `api` and `token` in `config.json` in `~/.config/kode` (`KODE_CONFIG_DIR` moves the folder). A missing or expired login stops with an error that says to run `kode login`.

A snapshot push is a storage commit; a tag names one and moves only when asked:

```java
kl.workspaces().takeSnapshot(new Kloudlite.TakeWorkspaceSnapshot().workspace("api").tag("wip-auth").labels("auth"));
kl.volumes().list(new Kloudlite.ListVolumes().label("auth"));
kl.volumes().describe(new Kloudlite.DescribeVolume().owner("acme").name("api-home").description("API dev home"));
kl.volumes().setTag(new Kloudlite.SetTag().owner("acme").name("api-home").tag("base").version(4));
kl.volumes().deleteTag("acme", "api-home", "wip-auth");
```

Tool boxes run one engine (3D modeling with `forma`) in a VM of their own; their files outlive stop and start:

```java
kl.toolBoxes().create(new Kloudlite.CreateToolBox().box("acme/cad").kind("forma"));
String r = kl.toolBoxes().eval(new Kloudlite.EvalForma().box("acme/cad").code("cube(10)").out("plate.png")); // images[].png is base64
Kloudlite.ExportResult e = kl.toolBoxes().export(new Kloudlite.ExportForma().box("acme/cad").path("plate.step"));
byte[] step = kl.toolBoxes().download("acme/cad", e.paths.get(0));    // 1 MiB reads over one view door
String viewer = kl.toolBoxes().embedUrl("acme/cad");                   // <iframe src="..."> a live view
```

## Boxes

A box is a folder of files with capabilities turned on one by one: `code`, `browser`, `authenticator`, `data`, `documents`, `media`, `git`, `ask`, `publish`, `endpoint`, `mail`, `sheet`, `board` and `search`, plus the always-on `grep`, `diff`, `pack` and `unpack`. `capabilities` lists them (`on`, `available`, `sensitive`); `enable` and `disable` take any of them, with the capability's own settings. Each operation is one method named `<capability>_<verb>` (`data_query`, `mail_send`, `ask_question`, ...), and the SDK opens the door the call needs. A box cannot answer its own question; that is the console's.

Methods are camel case (`dataQuery`, `mailSend`, `askQuestion`); an unset optional is `null`, and a free-form value is a JSON string (`boardSet(box, key, "{\"n\":1}", null)`).

```java
Kloudlite.Boxes b = kl.boxes();
b.enable(new Kloudlite.EnableCapability().box("notes").capability("data"));
String r = b.dataQuery("notes", "select count(*) from 'sales.csv'", null);
String hits = b.grep("notes", "TODO", null, 20L);
```

A box's files are `ls` (one page; pass its `next_cursor` to `ls(box, path, cursor)` for the next), `stat`, `read`, `readText`, `write`, `mkdir`, `move`, `rm`, `download` and `upload`:

```java
b.write("notes", "docs/a.txt", "hello", true);
String text = b.readText("notes", "docs/a.txt");
b.upload("notes", "./report.pdf", "docs/report.pdf"); // streams; over 64 MiB in chunks
b.download("notes", "docs/report.pdf", "./copy.pdf");
```

A refusal is an `ApiException` with the HTTP `status`, the machine-readable `code` and a `hint` (the server's, else the SDK's `ERROR_HINTS`):

```java
try { kl.toolBoxes().start("acme/cad"); }
catch (Kloudlite.ApiException e) { if ("RUNNING_LIMIT".equals(e.code)) System.err.println(e.hint); }
```

A box's browser has a typed helper per action (`browserNavigate`, `browserSnapshot`, `browserClick`, `browserType`, `browserWaitFor`, `browserReadText`, `browserScreenshot`, `browserAskHuman`, ...); a `Target` is a ref, visible text or a point:

```java
kl.boxes().browserClick(new Kloudlite.BrowserClick().box("b").target(Kloudlite.Target.byText("Sign in").nth(0)));
```
