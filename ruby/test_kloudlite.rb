# Run: ruby test_kloudlite.rb (Ruby 3.0+). A fake api and box door on 127.0.0.1.
require "minitest/autorun"
require "socket"
require "json"
require "tmpdir"
require_relative "kloudlite"

class FakeServer
  attr_reader :seen, :base

  # The block gets one request {method, path, auth, body} and answers [status, object].
  def initialize(&handler)
    @seen = []
    @server = TCPServer.new("127.0.0.1", 0)
    @base = "http://127.0.0.1:#{@server.addr[1]}"
    @thread = Thread.new do
      loop do
        sock = @server.accept
        Thread.new(sock) { |c| serve(c, handler) }
      end
    rescue IOError, Errno::EBADF
      nil
    end
  end

  def close
    @server.close
    @thread.join
  end

  private

  def serve(sock, handler)
    method, path = sock.gets.split
    headers = {}
    while (line = sock.gets) && line != "\r\n"
      k, v = line.split(": ", 2)
      headers[k.downcase] = v.strip
    end
    raw = (n = headers["content-length"].to_i) > 0 ? sock.read(n) : ""
    s = { method: method, path: path, auth: headers["authorization"], body: raw.empty? ? nil : (raw.start_with?("{", "[") ? JSON.parse(raw) : raw) }
    @seen << s
    status, out = handler.call(s)
    data = out.nil? ? "" : JSON.generate(out)
    sock.write "HTTP/1.1 #{status} X\r\nContent-Type: application/json\r\nContent-Length: #{data.bytesize}\r\nConnection: close\r\n\r\n#{data}"
  ensure
    sock.close
  end
end

class KloudliteTest < Minitest::Test
  def fake(&handler)
    @f = FakeServer.new(&handler)
    @kl = Kloudlite::Client.new(base_url: @f.base, token: "t0")
    @f
  end

  def teardown = @f&.close

  def test_act_opens_a_control_door_then_posts_to_url_act_action
    f = fake do |s|
      case s[:path]
      when "/v1/tool-boxes/cad/door?owner=acme" then [200, { url: "#{f.base}/toolbox/tb-1", token: "door", mode: s[:body]["mode"] }]
      when "/toolbox/tb-1/act/eval" then [200, { text: "ok", images: [{ path: "a.png", bytes: 3, png: "AAAA" }] }]
      else [404, { error: "no" }]
      end
    end
    r = @kl.tool_boxes.eval(box: "acme/cad", code: "cube(1)", out: ["a.png"])
    assert_equal "AAAA", r["images"][0]["png"]
    assert_equal({ "mode" => "control" }, f.seen[0][:body])
    assert_equal "Bearer door", f.seen[1][:auth]
    assert_equal({ "code" => "cube(1)", "out" => ["a.png"] }, f.seen[1][:body])
  end

  def test_boxes_routes_and_no_snapshots
    f = fake { |_s| [200, {}] }
    @kl.boxes.create(box: "acme/notes", size_gb: 2, capabilities: ["code"])
    assert_equal ["/v1/boxes", { "name" => "notes", "team" => "acme", "size_gb" => 2, "capabilities" => ["code"] }],
                 [f.seen[0][:path], f.seen[0][:body]]
    @kl.boxes.enable(box: "notes", memory_mb: 256)
    assert_equal ["PUT", "/v1/boxes/notes/capabilities/code", { "limits" => { "memoryMb" => 256 } }],
                 [f.seen[1][:method], f.seen[1][:path].split("?").first, f.seen[1][:body]]
    @kl.boxes.disable(box: "notes")
    assert_equal ["DELETE", "/v1/boxes/notes/capabilities/code"], [f.seen[2][:method], f.seen[2][:path].split("?").first]
    @kl.tool_boxes.control(box: "cad", action: "take")
    assert_equal ["/v1/tool-boxes/cad/control", { "action" => "take" }], [f.seen[3][:path].split("?").first, f.seen[3][:body]]
    refute_respond_to @kl, :browser_sandboxes
    %i[snapshots take_snapshot restore].each do |gone|
      refute_respond_to @kl.boxes, gone
    end
  end

  def test_export_answers_paths_and_download_reads_1mib_chunks
    big = "x" * (1024 * 1024)
    f = fake do |s|
      if s[:path].end_with?("/door") then [200, { url: "#{f.base}/tb", token: "d", mode: s[:body]["mode"] }]
      elsif s[:path] == "/tb/act/export" then [200, { text: "wrote 1", images: [] }]
      elsif s[:path] == "/tb/act/read"
        [200, s[:body]["offset"] == 0 ? { text: big } : { base64: ["\xff\x01".b].pack("m0") }]
      else [404, {}]
      end
    end
    e = @kl.tool_boxes.export(box: "cad", path: "out/plate.step")
    assert_equal ["out/plate.step"], e["paths"]
    bytes = @kl.tool_boxes.download(box: "cad", path: "out/plate.step")
    assert_equal 1024 * 1024 + 2, bytes.bytesize
    assert_equal 0xff, bytes.getbyte(1024 * 1024)
    reads = f.seen.select { |s| s[:path] == "/tb/act/read" }
    assert_equal [[0, 1_048_576], [1_048_576, 1_048_576]], reads.map { |s| [s[:body]["offset"], s[:body]["length"]] }
    assert_equal "view", f.seen.select { |s| s[:path].end_with?("/door") }.last[:body]["mode"]
  end

  def test_embed_url_asks_for_an_embed_door
    f = fake { [200, { url: "u", token: "t", mode: "view", embed_url: "https://gw/toolbox/tb-1/embed#t" }] }
    assert_equal "https://gw/toolbox/tb-1/embed#t", @kl.tool_boxes.embed_url(box: "cad", ttl_secs: 600)
    assert_equal({ "mode" => "view", "embed" => true, "ttlSecs" => 600 }, f.seen[0][:body])
  end

  def test_lifecycle_routes_and_a_coded_refusal_carry_code_and_hint
    f = fake { |s| s[:path].start_with?("/v1/tool-boxes/cad/start") ? [409, { code: "RUNNING_LIMIT", message: "too many" }] : [201, {}] }
    @kl.tool_boxes.create(box: "cad", kind: "forma", running: false)
    assert_equal({ "name" => "cad", "kind" => "forma", "running" => false }, f.seen[0][:body])
    @kl.tool_boxes.handoff(box: "cad", agent: nil)
    assert_equal ["/v1/tool-boxes/cad/handoff", { "agent" => nil }], [f.seen[1][:path], f.seen[1][:body]]
    err = assert_raises(Kloudlite::ApiError) { @kl.tool_boxes.start(box: "cad") }
    assert_equal 409, err.status
    assert_equal "RUNNING_LIMIT", err.code
    assert_match(/stop another/, err.hint)
  end

  def test_browser_targets_flatten_type_sends_value_and_a_server_hint_wins
    f = fake { |s| s[:body]["action"] == "click" ? [400, { code: "AMBIGUOUS", message: "3 match", hint: "add nth" }] : [200, { ok: true }] }
    @kl.boxes.browser_type(box: "b", target: { text: "Message", nth: 1 }, value: "hi")
    assert_equal({ "text" => "Message", "nth" => 1, "value" => "hi", "action" => "type" }, f.seen[0][:body])
    @kl.boxes.browser_snapshot(box: "b", max_chars: 2000, interactive_only: true, offset: 40)
    assert_equal({ "max_chars" => 2000, "interactive_only" => true, "offset" => 40, "action" => "snapshot" }, f.seen[1][:body])
    err = assert_raises(Kloudlite::ApiError) { @kl.boxes.browser_click(box: "b", target: { x: 1, y: 2 }) }
    assert_equal "AMBIGUOUS", err.code
    assert_equal "add nth", err.hint
    assert_equal "/v1/boxes/b/browser/actions", f.seen[2][:path].split("?").first
    @kl.boxes.browser_navigate(box: "b", url: "https://example.com")
    assert_equal({ "url" => "https://example.com", "action" => "navigate" }, f.seen[3][:body])
    @kl.boxes.browser_door(box: "b", mode: "view")
    assert_equal ["/v1/boxes/b/browser/door", { "mode" => "view" }], [f.seen[4][:path].split("?").first, f.seen[4][:body]]
    @kl.boxes.browser_control(box: "b", action: "take")
    assert_equal ["/v1/boxes/b/browser/control", { "action" => "take" }], [f.seen[5][:path].split("?").first, f.seen[5][:body]]
  end

  def test_ask_human_calls_again_while_the_state_is_waiting
    n = 0
    f = fake { [200, (n += 1) < 3 ? { state: "waiting", handedBack: false, remaining_secs: 10 } : { state: "handed_back", handedBack: true, controller: "agent" }] }
    r = @kl.boxes.browser_ask_human(box: "b", reason: "captcha", wait_secs: 300)
    assert_equal "handed_back", r["state"]
    assert_equal 3, f.seen.length
    assert_equal({ "action" => "ask_human", "reason" => "captcha", "wait_secs" => 300 }, f.seen[0][:body])
  end

  def test_box_capabilities
    f = fake do |s|
      s[:path].start_with?("/v1/boxes/docs/files") ? [200, { url: "#{f.base}/files/vol-1", token: "door", mode: s[:body]["mode"] }] : [200, { ok: true }]
    end
    b = @kl.boxes
    b.capabilities(box: "docs")
    assert_equal ["GET", "/v1/boxes/docs/capabilities"], f.seen.last.values_at(:method, :path)
    b.enable(box: "docs", capability: "mail", settings: { name: "docs", allow: ["a@b.c"] })
    assert_equal ["PUT", "/v1/boxes/docs/capabilities/mail", { "name" => "docs", "allow" => ["a@b.c"] }], f.seen.last.values_at(:method, :path, :body)
    b.ask_question(box: "docs", kind: "approve", question: "Ship?")
    assert_equal ["POST", "/v1/boxes/docs/ask", { "kind" => "approve", "question" => "Ship?" }], f.seen.last.values_at(:method, :path, :body)
    refute b.respond_to?(:ask_answer)
    b.data_query(box: "docs", sql: "select 1")
    door, call = f.seen.last(2)
    assert_equal({ "mode" => "write" }, door[:body])
    assert_equal ["POST", "/boxwork/vol-1/data/query", "Bearer door", { "sql" => "select 1" }], call.values_at(:method, :path, :auth, :body)
    b.mail_send(box: "docs", recipients: ["a@b.c"], subject: "hi", text: "yo")
    assert_equal ["/boxwork/vol-1/mail/send", { "to" => ["a@b.c"], "subject" => "hi", "text" => "yo" }], f.seen.last.values_at(:path, :body)
    b.grep(box: "docs", pattern: "todo", limit: 5)
    assert_equal({ "mode" => "read" }, f.seen[-2][:body])
    assert_equal ["GET", "/files/vol-1/grep?pattern=todo&limit=5"], f.seen.last.values_at(:method, :path)
  end
end

class LoginTest < Minitest::Test
  KEYS = %w[KODE_URL KODE_TOKEN KLOUDLITE_URL KLOUDLITE_TOKEN KLOUDLITE_CONFIG_DIR XDG_CONFIG_HOME KODE_CONFIG_DIR].freeze

  def setup
    @saved = KEYS.to_h { |k| [k, ENV[k]] }
    KEYS.each { |k| ENV.delete(k) }
    @dir = Dir.mktmpdir
    ENV["KODE_CONFIG_DIR"] = @dir
  end

  def teardown
    @saved.each { |k, v| v.nil? ? ENV.delete(k) : ENV[k] = v }
    FileUtils.remove_entry(@dir)
  end

  def login(doc)
    File.write(File.join(@dir, "config.json"), JSON.generate(doc))
  end

  def test_the_kode_login_file_is_the_last_source
    login(api: "https://x.test/", token: "tok", expires_at: "2999-01-01T00:00:00Z", username: "u")
    c = Kloudlite::Client.new
    assert_equal ["https://x.test", "tok"], [c.instance_variable_get(:@base_url), c.instance_variable_get(:@token)]
  end

  def test_env_beats_the_file_and_arguments_beat_env
    login(api: "https://x.test", token: "tok", expires_at: "2999-01-01T00:00:00Z")
    ENV["KODE_URL"] = "https://env.test"
    ENV["KODE_TOKEN"] = "envtok"
    c = Kloudlite::Client.new
    assert_equal ["https://env.test", "envtok"], [c.instance_variable_get(:@base_url), c.instance_variable_get(:@token)]
    assert_equal "arg", Kloudlite::Client.new(token: "arg").instance_variable_get(:@token)
  end

  def test_xdg_config_home_names_the_kode_folder
    ENV.delete("KODE_CONFIG_DIR")
    ENV["XDG_CONFIG_HOME"] = @dir
    FileUtils.mkdir_p(File.join(@dir, "kode"))
    File.write(File.join(@dir, "kode", "config.json"), JSON.generate(api: "https://x.test", token: "tok", expires_at: "2999-01-01T00:00:00Z"))
    assert_equal "tok", Kloudlite::Client.new.instance_variable_get(:@token)
  end

  def test_the_retired_host_reads_as_its_new_one
    login(api: "https://dev.kloudlite.io", token: "tok", expires_at: "2999-01-01T00:00:00Z")
    assert_equal "https://dev.kodespace.io", Kloudlite::Client.new.instance_variable_get(:@base_url)
  end

  def test_missing_or_expired_login_says_run_kode_login
    assert_match(/run kode login/, assert_raises(RuntimeError) { Kloudlite::Client.new }.message)
    login(api: "https://x.test", token: "tok", expires_at: "2001-01-01T00:00:00Z")
    assert_match(/expired.*kode login/, assert_raises(RuntimeError) { Kloudlite::Client.new }.message)
  end
end

class BoxFilesTest < Minitest::Test
  def test_file_calls_go_through_the_door_with_the_right_mode_and_route
    base = nil
    f = FakeServer.new do |s|
      s[:path].end_with?("/files") ? [200, { "url" => "#{base}/files/vol-1", "token" => "door" }] : [200, { "entries" => [], "upload" => "u1" }]
    end
    base = f.base
    b = Kloudlite::Client.new(base_url: base, token: "t0").boxes
    b.write(box: "docs", path: "/a.txt", data: "hi", make_parents: true)
    b.mkdir(box: "docs", path: "/d", parents: true)
    b.move(box: "docs", src: "/a", dst: "/b")
    b.rm(box: "docs", path: "/d", recursive: true)
    b.ls(box: "docs", path: "/")
    b.stat(box: "docs", path: "/a")
    calls = f.seen.select { |s| s[:path].start_with?("/files/vol-1") }
    assert_equal [
      ["PUT", "/files/vol-1/content?path=%2Fa.txt&mkdirs=true", "hi"],
      ["POST", "/files/vol-1/mkdir", { "path" => "/d", "parents" => true }],
      ["POST", "/files/vol-1/move", { "from" => "/a", "to" => "/b", "overwrite" => false }],
      ["DELETE", "/files/vol-1/content?path=%2Fd&recursive=true", nil],
      ["GET", "/files/vol-1/list?path=%2F", nil],
      ["GET", "/files/vol-1/stat?path=%2Fa", nil]
    ], calls.map { |s| s.values_at(:method, :path, :body) }
    assert_equal %w[write write write write read read], f.seen.select { |s| s[:path].end_with?("/files") }.map { |s| s[:body]["mode"] }
    assert(calls.all? { |s| s[:auth] == "Bearer door" })
  ensure
    f&.close
  end

  def test_a_large_upload_goes_up_in_chunks
    base = nil
    f = FakeServer.new do |s|
      s[:path].end_with?("/files") ? [200, { "url" => "#{base}/files/vol-1", "token" => "door" }] : [200, { "upload" => "u1" }]
    end
    base = f.base
    b = Kloudlite::Client.new(base_url: base, token: "t0").boxes
    p = File.join(Dir.mktmpdir, "u")
    File.binwrite(p, "abcdefghij")
    stub = ->(name, v) { Kloudlite.send(:remove_const, name); Kloudlite.const_set(name, v) }
    stub.call(:FILES_PUT_MAX, 4)
    stub.call(:FILES_CHUNK, 4)
    begin
      b.upload(box: "docs", local_path: p, path: "/big")
    ensure
      stub.call(:FILES_PUT_MAX, 64 * 1024 * 1024)
      stub.call(:FILES_CHUNK, 16 * 1024 * 1024)
    end
    ups = f.seen.select { |s| s[:path].include?("/uploads") }
    assert_equal ["POST /files/vol-1/uploads?path=%2Fbig&size=10", "PUT /files/vol-1/uploads/u1?offset=0", "PUT /files/vol-1/uploads/u1?offset=4",
                  "PUT /files/vol-1/uploads/u1?offset=8", "POST /files/vol-1/uploads/u1/commit"], ups.map { |s| "#{s[:method]} #{s[:path]}" }
    assert_equal %w[abcd efgh ij], ups.select { |s| s[:path].include?("offset") }.map { |s| s[:body] }
  ensure
    f&.close
  end
end
