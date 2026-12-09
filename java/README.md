# Kloudlite SDK for Java

```xml
<dependency>
  <groupId>io.kloudlite</groupId>
  <artifactId>kloudlite-sdk</artifactId>
  <version>0.9.0</version>
</dependency>
```

Requires Java 11 or newer. No dependencies.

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

A refusal is an `ApiException` with the HTTP `status`, the machine-readable `code` and a `hint` (the server's, else the SDK's `ERROR_HINTS`):

```java
try { kl.toolBoxes().start("acme/cad"); }
catch (Kloudlite.ApiException e) { if ("RUNNING_LIMIT".equals(e.code)) System.err.println(e.hint); }
```

Browser sandboxes have a typed helper per action (`snapshot`, `click`, `type`, `waitFor`, `askHuman`, ...); a `Target` is a ref, visible text or a point:

```java
kl.browserSandboxes().click(new Kloudlite.BrowserClick().sandbox("b").target(Kloudlite.Target.byText("Sign in").nth(0)));
```
