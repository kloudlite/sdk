// Run: javac -d OUT Kloudlite.java KloudliteTest.java && java -cp OUT io.kloudlite.KloudliteTest
// A fake api and box door on 127.0.0.1; any failed check throws. Not part of the published jar (pom.xml compiles Kloudlite.java only).
package io.kloudlite;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

public class KloudliteTest {
    /** One request the fake saw. */
    record Seen(String path, String auth, String raw) {
        Map<String, Object> body() throws Exception {
            return raw.isEmpty() ? Map.of() : Kloudlite.JsonReader.parsed(raw);
        }
    }

    /** A handler answers {status, json}. */
    static final class Fake implements AutoCloseable {
        final HttpServer server;
        final List<Seen> seen = new ArrayList<>();
        final Kloudlite kl;
        final String base;

        Fake(Function<Seen, String[]> handler) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            base = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/", ex -> {
                String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Seen s = new Seen(ex.getRequestURI().toString(), ex.getRequestHeaders().getFirst("Authorization"), raw);
                seen.add(s);
                String[] out = handler.apply(s);
                byte[] b = out[1].getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(Integer.parseInt(out[0]), b.length == 0 ? -1 : b.length);
                if (b.length > 0) ex.getResponseBody().write(b);
                ex.close();
            });
            server.start();
            kl = new Kloudlite(new Kloudlite.Options().baseUrl(base).token("t0"));
        }

        public void close() {
            server.stop(0);
        }
    }

    static String[] ok(String json) { return new String[] {"200", json}; }

    static void eq(Object want, Object got) {
        if (!want.equals(got)) throw new AssertionError("want " + want + ", got " + got);
    }

    static Map<String, Object> json(String s) throws Exception {
        return Kloudlite.JsonReader.parsed(s);
    }

    static void actOpensAControlDoorThenPostsToActPath() throws Exception {
        String[] base = {""};
        try (Fake f = new Fake(s -> {
            if (s.path().equals("/v1/tool-boxes/cad/door?owner=acme")) return ok("{\"url\":\"" + base[0] + "/toolbox/tb-1\",\"token\":\"door\",\"mode\":\"control\"}");
            if (s.path().equals("/toolbox/tb-1/act/eval")) return ok("{\"text\":\"ok\",\"images\":[{\"path\":\"a.png\",\"bytes\":3,\"png\":\"AAAA\"}]}");
            return new String[] {"404", "{\"error\":\"no\"}"};
        })) {
            base[0] = f.base;
            String r = f.kl.toolBoxes().eval(new Kloudlite.EvalForma().box("acme/cad").code("cube(1)").out("a.png"));
            eq(true, r.contains("\"png\":\"AAAA\""));
            eq(Map.of("mode", "control"), f.seen.get(0).body());
            eq("Bearer door", f.seen.get(1).auth());
            eq(Map.of("code", "cube(1)", "out", List.of("a.png")), f.seen.get(1).body());
        }
    }

    static void exportAnswersPathsAndDownloadReadsInChunks() throws Exception {
        String[] base = {""};
        String big = "x".repeat(1024 * 1024);
        try (Fake f = new Fake(s -> {
            if (s.path().endsWith("/door")) return ok("{\"url\":\"" + base[0] + "/tb\",\"token\":\"d\",\"mode\":\"view\"}");
            if (s.path().equals("/tb/act/export")) return ok("{\"text\":\"wrote 1\",\"images\":[]}");
            if (s.path().equals("/tb/act/read")) {
                boolean first = s.raw().contains("\"offset\":0,");
                return ok(first ? "{\"text\":\"" + big + "\"}" : "{\"base64\":\"" + Base64.getEncoder().encodeToString(new byte[] {(byte) 0xff, 1}) + "\"}");
            }
            return new String[] {"404", "{}"};
        })) {
            base[0] = f.base;
            Kloudlite.ExportResult e = f.kl.toolBoxes().export(new Kloudlite.ExportForma().box("cad").path("out/plate.step"));
            eq(List.of("out/plate.step"), e.paths);
            byte[] bytes = f.kl.toolBoxes().download("cad", "out/plate.step");
            eq(1024 * 1024 + 2, bytes.length);
            eq((byte) 0xff, bytes[1024 * 1024]);
            List<Object> reads = new ArrayList<>();
            for (Seen s : f.seen) if (s.path().equals("/tb/act/read")) reads.add(s.body().get("offset") + ":" + s.body().get("length"));
            eq(List.of("0:1048576", "1048576:1048576"), reads);
            Seen lastDoor = f.seen.stream().filter(s -> s.path().endsWith("/door")).reduce((a, b) -> b).get();
            eq("view", lastDoor.body().get("mode"));
        }
    }

    static void embedUrlAsksForAnEmbedDoor() throws Exception {
        try (Fake f = new Fake(s -> ok("{\"url\":\"u\",\"token\":\"t\",\"mode\":\"view\",\"embed_url\":\"https://gw/toolbox/tb-1/embed#t\"}"))) {
            eq("https://gw/toolbox/tb-1/embed#t", f.kl.toolBoxes().embedUrl(new Kloudlite.EmbedToolBox().box("cad").ttlSecs(600)));
            eq(Map.of("mode", "view", "embed", true, "ttlSecs", 600L), f.seen.get(0).body());
        }
    }

    static void lifecycleRoutesAndACodedRefusalCarryCodeAndHint() throws Exception {
        try (Fake f = new Fake(s -> s.path().startsWith("/v1/tool-boxes/cad/start")
                ? new String[] {"409", "{\"code\":\"RUNNING_LIMIT\",\"message\":\"too many\"}"} : new String[] {"201", "{}"})) {
            f.kl.toolBoxes().create(new Kloudlite.CreateToolBox().box("cad").kind("forma").running(false));
            eq(Map.of("name", "cad", "kind", "forma", "running", false), f.seen.get(0).body());
            f.kl.toolBoxes().handoff("cad", null);
            eq("/v1/tool-boxes/cad/handoff", f.seen.get(1).path());
            eq(true, f.seen.get(1).body().containsKey("agent") && f.seen.get(1).body().get("agent") == null);
            try {
                f.kl.toolBoxes().start("cad");
                throw new AssertionError("expected ApiException");
            } catch (Kloudlite.ApiException e) {
                eq(409, e.status);
                eq("RUNNING_LIMIT", e.code);
                eq(true, e.hint.contains("stop another"));
            }
        }
    }

    static void browserTargetsFlattenAndAServerHintWins() throws Exception {
        try (Fake f = new Fake(s -> s.raw().contains("\"click\"")
                ? new String[] {"400", "{\"code\":\"AMBIGUOUS\",\"message\":\"3 match\",\"hint\":\"add nth\"}"} : ok("{\"ok\":true}"))) {
            Kloudlite.Boxes b = f.kl.boxes();
            b.browserType(new Kloudlite.BrowserType().box("b").target(Kloudlite.Target.byText("Message").nth(1)).value("hi"));
            eq(Map.of("text", "Message", "nth", 1L, "value", "hi", "action", "type"), f.seen.get(0).body());
            b.browserSnapshot(new Kloudlite.BrowserSnapshot().box("b").maxChars(2000).interactiveOnly(true).offset(40));
            eq(Map.of("max_chars", 2000L, "interactive_only", true, "offset", 40L, "action", "snapshot"), f.seen.get(1).body());
            try {
                b.browserClick(new Kloudlite.BrowserClick().box("b").target(Kloudlite.Target.at(1, 2)));
                throw new AssertionError("expected ApiException");
            } catch (Kloudlite.ApiException e) {
                eq("AMBIGUOUS", e.code);
                eq("add nth", e.hint);
            }
            eq("/v1/boxes/b/browser/actions", f.seen.get(2).path());
            b.browserNavigate("b", "https://example.com", null);
            eq(Map.of("action", "navigate", "url", "https://example.com"), f.seen.get(3).body());
            b.browserDoor("b", "view");
            eq("/v1/boxes/b/browser/door", f.seen.get(4).path());
            eq(Map.of("mode", "view"), f.seen.get(4).body());
            b.browserControl("b", "take");
            eq("/v1/boxes/b/browser/control", f.seen.get(5).path());
            eq(Map.of("action", "take"), f.seen.get(5).body());
        }
    }

    static void askHumanCallsAgainWhileWaiting() throws Exception {
        int[] n = {0};
        try (Fake f = new Fake(s -> ok(++n[0] < 3 ? "{\"state\":\"waiting\",\"handedBack\":false,\"remaining_secs\":10}"
                : "{\"state\":\"handed_back\",\"handedBack\":true,\"controller\":\"agent\"}"))) {
            String r = f.kl.boxes().browserAskHuman(new Kloudlite.BrowserAskHuman().box("b").reason("captcha").waitSecs(300));
            eq("handed_back", json(r).get("state"));
            eq(3, f.seen.size());
            eq(Map.of("action", "ask_human", "reason", "captcha", "wait_secs", 300L), f.seen.get(0).body());
        }
    }

    static void boxesRoutesAndNoSnapshots() throws Exception {
        try (Fake f = new Fake(s -> ok("{}"))) {
            f.kl.boxes().create(new Kloudlite.CreateBox().box("acme/notes").sizeGb(2).capabilities("code"));
            eq("/v1/boxes", f.seen.get(0).path());
            eq(Map.of("name", "notes", "team", "acme", "size_gb", 2L, "capabilities", List.of("code")), f.seen.get(0).body());
            f.kl.boxes().enable(new Kloudlite.EnableCapability().box("notes").memoryMb(256));
            eq("/v1/boxes/notes/capabilities/code", f.seen.get(1).path());
            eq(Map.of("limits", Map.of("memoryMb", 256L)), f.seen.get(1).body());
            f.kl.boxes().disable("notes", null);
            eq("/v1/boxes/notes/capabilities/code", f.seen.get(2).path());
            f.kl.toolBoxes().control("cad", "take");
            eq("/v1/tool-boxes/cad/control", f.seen.get(3).path());
            eq(Map.of("action", "take"), f.seen.get(3).body());
            for (Class<?> c : new Class<?>[] {Kloudlite.Boxes.class})
                for (java.lang.reflect.Method m : c.getDeclaredMethods())
                    if (List.of("snapshots", "takeSnapshot", "restore", "clone").contains(m.getName()))
                        throw new AssertionError(c.getSimpleName() + " still has " + m.getName());
        }
    }

    static void boxCapabilitiesHitTheRightRoutes() throws Exception {
        String[] base = {""};
        try (Fake f = new Fake(s -> s.path().startsWith("/v1/boxes/docs/files")
                ? ok("{\"url\":\"" + base[0] + "/files/vol-1\",\"token\":\"door\"}") : ok("{}"))) {
            base[0] = f.base;
            Kloudlite.Boxes b = f.kl.boxes();
            b.capabilities("docs");
            eq("/v1/boxes/docs/capabilities", f.seen.get(0).path());
            b.enable(new Kloudlite.EnableCapability().box("docs").capability("mail").settings("{\"name\":\"docs\"}"));
            eq("/v1/boxes/docs/capabilities/mail", f.seen.get(1).path());
            eq(Map.of("name", "docs"), f.seen.get(1).body());
            b.askQuestion("docs", "approve", "Ship?", null);
            eq("/v1/boxes/docs/ask", f.seen.get(2).path());
            eq(Map.of("kind", "approve", "question", "Ship?"), f.seen.get(2).body());
            b.dataQuery("docs", "select 1", null);
            eq(Map.of("mode", "write"), f.seen.get(3).body());
            eq("/boxwork/vol-1/data/query", f.seen.get(4).path());
            eq("Bearer door", f.seen.get(4).auth());
            eq(Map.of("sql", "select 1"), f.seen.get(4).body());
            b.mailSend("docs", List.of("a@b.c"), "hi", "yo", null, null, null);
            eq("/boxwork/vol-1/mail/send", f.seen.get(6).path());
            eq(Map.of("to", List.of("a@b.c"), "subject", "hi", "text", "yo"), f.seen.get(6).body());
            b.grep("docs", "todo", null, 5L);
            eq(Map.of("mode", "read"), f.seen.get(7).body());
            eq("/files/vol-1/grep?pattern=todo&limit=5", f.seen.get(8).path());
            for (java.lang.reflect.Method m : Kloudlite.Boxes.class.getDeclaredMethods())
                if (m.getName().startsWith("askAnswer")) throw new AssertionError("a box must not answer an ask");
        }
    }

    static void loginIsTheKodeConfigFile() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("kode");
        java.util.Map<String, String> env = new java.util.HashMap<>();
        env.put("KODE_CONFIG_DIR", dir.toString());
        java.util.function.UnaryOperator<String> e = env::get;
        Kloudlite.Options none = new Kloudlite.Options();
        java.util.function.Consumer<String> write = doc -> {
            try { java.nio.file.Files.writeString(dir.resolve("config.json"), doc); } catch (IOException x) { throw new RuntimeException(x); }
        };
        write.accept("{\"api\":\"https://x.test/\",\"token\":\"tok\",\"expires_at\":\"2999-01-01T00:00:00Z\",\"username\":\"u\"}");
        Kloudlite c = new Kloudlite(none, e, "/nowhere");
        eq("https://x.test", field(c, "baseUrl"));
        eq("tok", field(c, "token"));
        env.put("KODE_URL", "https://env.test");
        env.put("KODE_TOKEN", "envtok");
        c = new Kloudlite(none, e, "/nowhere");
        eq("https://env.test", field(c, "baseUrl"));
        eq("envtok", field(c, "token"));
        eq("arg", field(new Kloudlite(new Kloudlite.Options().token("arg"), e, "/nowhere"), "token"));
        env.remove("KODE_URL");
        env.remove("KODE_TOKEN");
        write.accept("{\"api\":\"https://dev.kloudlite.io\",\"token\":\"tok\",\"expires_at\":\"2999-01-01T00:00:00Z\"}");
        eq("https://dev.kodespace.io", field(new Kloudlite(none, e, "/nowhere"), "baseUrl"));
        write.accept("{\"api\":\"https://x.test\",\"token\":\"tok\",\"expires_at\":\"2001-01-01T00:00:00Z\"}");
        try { new Kloudlite(none, e, "/nowhere"); throw new AssertionError("expired"); }
        catch (IllegalStateException x) { eq(true, x.getMessage().contains("expired") && x.getMessage().contains("kode login")); }
        java.nio.file.Files.delete(dir.resolve("config.json"));
        try { new Kloudlite(none, e, "/nowhere"); throw new AssertionError("missing"); }
        catch (IllegalStateException x) { eq(Kloudlite.NO_LOGIN, x.getMessage()); }
        env.remove("KODE_CONFIG_DIR");
        env.put("XDG_CONFIG_HOME", dir.toString());
        java.nio.file.Files.createDirectory(dir.resolve("kode"));
        java.nio.file.Files.writeString(dir.resolve("kode").resolve("config.json"), "{\"api\":\"https://x.test\",\"token\":\"xdg\"}");
        eq("xdg", field(new Kloudlite(none, e, "/nowhere"), "token"));
    }

    static String field(Kloudlite c, String name) throws Exception {
        java.lang.reflect.Field f = Kloudlite.class.getDeclaredField(name);
        f.setAccessible(true);
        return (String) f.get(c);
    }

    static void boxFilesGoThroughTheFilesDoor() throws Exception {
        String[] base = {""};
        try (Fake f = new Fake(s -> s.path().endsWith("/files")
                ? ok("{\"url\":\"" + base[0] + "/files/vol-1\",\"token\":\"door\"}") : ok("{\"upload\":\"u1\"}"))) {
            base[0] = f.base;
            Kloudlite.Boxes b = f.kl.boxes();
            b.write("docs", "/a.txt", "hi", true);
            b.mkdir("docs", "/d", true);
            b.move("docs", "/a", "/b");
            b.rm("docs", "/d", true);
            b.ls("docs", "/");
            b.stat("docs", "/a");
            List<String> paths = new ArrayList<>(), modes = new ArrayList<>();
            for (Seen s : f.seen) {
                if (s.path().startsWith("/files/vol-1")) { paths.add(s.path()); eq("Bearer door", s.auth()); }
                else modes.add((String) s.body().get("mode"));
            }
            eq(List.of("/files/vol-1/content?path=%2Fa.txt&mkdirs=true", "/files/vol-1/mkdir", "/files/vol-1/move",
                "/files/vol-1/content?path=%2Fd&recursive=true", "/files/vol-1/list?path=%2F", "/files/vol-1/stat?path=%2Fa"), paths);
            eq(List.of("write", "write", "write", "write", "read", "read"), modes);
            eq("hi", f.seen.get(1).raw());
            eq(Map.of("from", "/a", "to", "/b"), f.seen.get(5).body());
            // over 64 MiB goes up in 16 MiB chunks
            java.nio.file.Path big = java.nio.file.Files.createTempFile("big", ".bin");
            try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(big.toFile(), "rw")) { r.setLength(64L * 1024 * 1024 + 1); }
            f.seen.clear();
            b.upload("docs", big.toString(), "/big");
            java.nio.file.Files.delete(big);
            List<String> ups = new ArrayList<>();
            for (Seen s : f.seen) if (s.path().contains("/uploads")) ups.add(s.path());
            eq(List.of("/files/vol-1/uploads?path=%2Fbig&size=67108865",
                "/files/vol-1/uploads/u1?offset=0", "/files/vol-1/uploads/u1?offset=16777216", "/files/vol-1/uploads/u1?offset=33554432",
                "/files/vol-1/uploads/u1?offset=50331648", "/files/vol-1/uploads/u1?offset=67108864", "/files/vol-1/uploads/u1/commit"), ups);
        }
    }

    public static void main(String[] args) throws Exception {
        actOpensAControlDoorThenPostsToActPath();
        exportAnswersPathsAndDownloadReadsInChunks();
        embedUrlAsksForAnEmbedDoor();
        lifecycleRoutesAndACodedRefusalCarryCodeAndHint();
        browserTargetsFlattenAndAServerHintWins();
        askHumanCallsAgainWhileWaiting();
        boxesRoutesAndNoSnapshots();
        boxCapabilitiesHitTheRightRoutes();
        loginIsTheKodeConfigFile();
        boxFilesGoThroughTheFilesDoor();
        System.out.println("ok: 10 passed");
    }
}
