# Kloudlite SDK for Ruby — stdlib only (net/http + json). Needs Ruby 3.0 or later (endless
# methods); an older Ruby stops at the first such method with a SyntaxError.
#
# Auth is a Bearer token (a CLI token). Every module hangs off the one client:
#
#   require_relative "kloudlite"
#   kl = Kloudlite::Client.new   # the login of `kode`; see "Discovery" below
#   workspaces = kl.workspaces.list
#
# Discovery: the API origin and the token each come from the first source that has one:
# 1. the keywords base_url: / token:; 2. the environment KODE_URL / KODE_TOKEN (KLOUDLITE_URL /
# KLOUDLITE_TOKEN still work); 3. "api" / "token" in the `kode` login, config.json in KODE_CONFIG_DIR
# (KLOUDLITE_CONFIG_DIR still works), else $XDG_CONFIG_HOME/kode, else ~/.config/kode. "/v1" is
# added to the origin. With no token, or an expired login, the constructor raises RuntimeError
# carrying the sentence "no Kode login: pass token=, set KODE_TOKEN, or run kode login".
#
# Every public method takes KEYWORD arguments, so no caller has to remember an order; a
# resource is always the keyword named after it (workspace:, environment:, netgroup:,
# volume:, snapshot:, capsule:, run:), and a new object made from an existing one is to:.

raise LoadError, "kloudlite.rb needs Ruby 3.0 or later, found #{RUBY_VERSION}" if RUBY_VERSION < "3.0"

require "json"
require "net/http"
require "securerandom"
require "time"
require "timeout"
require "uri"

module Kloudlite
  VERSION = "0.9.0"
  USER_AGENT = "kloudlite-sdk-ruby/#{VERSION}".freeze
  NO_LOGIN = "no Kode login: pass token=, set KODE_TOKEN, or run kode login"
  EXPIRED = "the Kode login has expired: run kode login"
  # The CLI moved its api here; a saved login against the old host is read as the new one (kode config.rs MOVED).
  MOVED_API = { "https://dev.kloudlite.io" => "https://dev.kodespace.io" }.freeze
  FILES_PUT_MAX = 64 * 1024 * 1024 # one PUT body at most; a larger file goes up in chunks
  FILES_CHUNK = 16 * 1024 * 1024
  FILES_TIMEOUT = 30

  # What to do about each code a tool box or browser sandbox answers in {code, message, hint?},
  # when the server sends no hint of its own.
  ERROR_HINTS = {
    "STOPPED" => "start the box, then repeat the action; nothing starts one implicitly",
    "RUNNING_LIMIT" => "stop another running box first, or create this one with running: false",
    "NO_CAPACITY" => "no capacity right now; retry in a little while",
    "QUEUE_FULL" => "the box has 16 actions waiting; wait for some to finish, then retry",
    "HUMAN_IN_CONTROL" => "a person holds control; wait until they hand back, then retry (read-only actions still run)",
    "NOT_CONTROLLER" => "another agent controls this box; ask its owner to hand it off (handoff), or open a view door",
    "VIEW_ONLY" => "a view door cannot write; open a control door",
    "BAD_INPUT" => "check the input against the action's schema (describe, or kinds)",
    "NO_SUCH_ACTION" => "list the kind's actions with describe or kinds",
    "ACTION_TIMEOUT" => "the action ran past its timeout; split the work into smaller actions",
    "ENGINE_RESTARTED" => "the engine died and was restarted with the scene replayed; retry the action",
    "TOO_LARGE" => "ask for less: read with offset and length, or write a smaller file",
    "BAD_PATH" => "use a relative path under files/ with one of the kind's extensions, no .. and no symlink out",
    "ENGINE_ERROR" => "the engine refused the input; fix it from the message (nothing was journaled)",
    "JOURNAL_FULL" => "the engine journal is full: tx reset, then rebuild the scene from a script in files/",
    "ENGINE_MISMATCH" => "the box's engine would not start or lacks a tool; upgrade the box",
    "KIND_MISMATCH" => "the box's disk was made for another kind version; upgrade the box",
    "AMBIGUOUS" => "add nth (0-based) or exact: true, or use a ref from a snapshot",
    "DIALOG_OPEN" => "answer it with dialog (accept true or false, prompt_text for a prompt), then retry",
    "HUMAN_NEEDED" => "call ask_human with a reason and wait until the person hands back; never try to solve or get around it"
  }.freeze

  # A non-2xx answer. +status+ is the HTTP code, +message+ the server's text; +code+ and +hint+
  # are set when the server answered {code, message, hint?} (the hint falls back to ERROR_HINTS).
  class ApiError < StandardError
    attr_reader :status, :message, :code, :hint

    def initialize(status, message, code = nil, hint = nil)
      @status = status
      @message = message
      @code = code
      @hint = hint
      super("#{status}: #{message}#{" [#{code}]" if code}")
    end
  end

  # A capsule that ended while the caller waited for it to run; +reason+ is the server's
  # (Timeout, Idle, Unplaceable, …). An ApiError so one rescue covers both.
  class CapsuleTerminated < ApiError
    attr_reader :reason

    def initialize(capsule, reason, detail)
      @reason = reason
      text = "capsule #{capsule} is terminated (#{reason || 'unknown'})"
      text += ": #{detail}" unless detail.nil? || detail.to_s.empty?
      super(409, text)
    end
  end

  # A client-side wait ran out. A ::Timeout::Error, so a generic rescue still catches it.
  class TimeoutError < ::Timeout::Error; end

  # The naming rules (and the push body) every module shares. Mixed in privately; never part of the public surface.
  module Names
    private

    # "name" → [nil, name]; "team/name" → [team, name]. Workspaces, environments and netgroups
    # send the pair as path segment +name+ plus ?owner=team, which the server folds back.
    def owned(s)
      s = s.to_s
      i = s.rindex("/")
      return [nil, s] if i.nil?
      owner, name = s[0...i], s[(i + 1)..]
      raise ArgumentError, "expected name or team/name, got #{s.inspect}" if owner.empty? || name.empty? || owner.include?("/")
      [owner, name]
    end

    # Ruby 3.0 has no URI.encode_uri_component (3.2); this is the same escape.
    def seg(s)
      URI.encode_www_form_component(s.to_s).gsub("+", "%20")
    end

    # The body of a workspace or environment push, shared so the two never drift apart.
    def snapshot_body(message, volume, description, labels, tag, ttl_secs, never)
      { message: message, volume: volume, description: description, labels: labels,
        tag: tag, ttl_secs: ttl_secs, never: never }.compact
    end
  end

  class Client
    attr_reader :workspaces, :environments, :netgroups, :volumes,
                :secrets, :connectors, :capsules, :pipelines,
                :boxes, :mcp_servers, :browser_sandboxes, :tool_boxes

    def initialize(base_url: nil, token: nil, timeout: 30)
      base_url = presence(base_url) || presence(ENV["KODE_URL"]) || presence(ENV["KLOUDLITE_URL"])
      token = presence(token) || presence(ENV["KODE_TOKEN"]) || presence(ENV["KLOUDLITE_TOKEN"])
      expired = false
      if base_url.nil? || token.nil?
        cfg = login
        base_url ||= presence(MOVED_API.fetch(cfg["api"].to_s.sub(%r{/+\z}, ""), cfg["api"]))
        if token.nil? && (token = presence(cfg["token"]))
          expired = cfg["expires_at"].is_a?(String) && (Time.iso8601(cfg["expires_at"]) <= Time.now rescue false)
        end
      end
      raise RuntimeError, NO_LOGIN if token.nil?
      raise RuntimeError, EXPIRED if expired
      raise RuntimeError, "no Kode API URL: pass base_url=, set KODE_URL, or run kode login" if base_url.nil?

      @base_url = base_url.sub(%r{/+\z}, "").sub(%r{/v1\z}, "") # paths carry /v1
      @token = token
      @timeout = timeout
      @workspaces = Workspaces.new(self)
      @environments = Environments.new(self)
      @netgroups = Netgroups.new(self)
      @volumes = Volumes.new(self)
      @secrets = Secrets.new(self)
      @connectors = Connectors.new(self)
      @capsules = Capsules.new(self)
      @pipelines = Pipelines.new(self)
      @boxes = Boxes.new(self)
      @mcp_servers = McpServers.new(self)
      @browser_sandboxes = BrowserSandboxes.new(self)
      @tool_boxes = ToolBoxes.new(self)
    end

    # The ceiling and what is against it; +owner+ defaults to the caller's own.
    def quota(owner: nil)
      request("GET", "/v1/quota", query: { owner: owner })
    end

    # One HTTP round trip. Returns parsed JSON (or nil on an empty body);
    # raises ApiError on any non-2xx status.
    def request(method, path, body: nil, query: nil, timeout: nil)
      text = perform(method, path, body, query, "application/json", timeout || @timeout).body
      text.nil? || text.empty? ? nil : JSON.parse(text)
    end

    # The error of a non-2xx answer: {code, message|error, hint?}, {error} or plain text. Shared with Ide.
    def self.api_error(status, raw)
      text = (raw || "").strip
      begin
        p = JSON.parse(text)
        if p.is_a?(Hash) && (p.key?("error") || p.key?("code") || p.key?("message"))
          code = p["code"].is_a?(String) ? p["code"] : nil
          hint = p["hint"].is_a?(String) ? p["hint"] : (code && ERROR_HINTS[code])
          return ApiError.new(status, (p["message"] || p["error"] || code).to_s, code, hint)
        end
      rescue JSON::ParserError
        # plain text
      end
      ApiError.new(status, text.empty? ? "request failed" : text)
    end

    private

    def presence(v)
      v.nil? || v.to_s.empty? ? nil : v.to_s
    end

    # config.json of the `kode` login; {} when it is absent or unreadable. The folder is the CLI's
    # (bins/kode/src/config.rs): KODE_CONFIG_DIR, else $XDG_CONFIG_HOME/kode, else ~/.config/kode.
    def login
      xdg = presence(ENV["XDG_CONFIG_HOME"])
      dir = presence(ENV["KODE_CONFIG_DIR"]) || presence(ENV["KLOUDLITE_CONFIG_DIR"]) ||
            File.join(xdg || File.join(Dir.home, ".config"), "kode")
      doc = JSON.parse(File.read(File.join(dir, "config.json")))
      doc.is_a?(Hash) ? doc : {}
    rescue SystemCallError, IOError, JSON::ParserError, ArgumentError
      {}
    end

    # The raw Net::HTTP response of a 2xx; ApiError otherwise. The text, header-reading and
    # no-timeout (+read_timeout+ nil) callers reach it through __send__ — not public surface.
    def perform(method, path, body, query, accept, read_timeout)
      uri = URI.parse(@base_url + path)
      q = (query || {}).compact
      uri.query = URI.encode_www_form(q) unless q.empty?
      req = Net::HTTP.const_get(method.capitalize).new(uri)
      req["User-Agent"] = USER_AGENT
      req["Accept"] = accept
      req["Authorization"] = "Bearer #{@token}"
      unless body.nil?
        req["Content-Type"] = "application/json"
        req.body = JSON.generate(body)
      end
      resp = Net::HTTP.start(uri.hostname, uri.port, use_ssl: uri.scheme == "https",
                             open_timeout: @timeout, read_timeout: read_timeout) { |http| http.request(req) }
      raise self.class.api_error(resp.code.to_i, resp.body) unless resp.is_a?(Net::HTTPSuccess)
      resp
    end
  end

  # Btrfs-backed dev workspaces, over /v1/workspaces. A workspace is named like an environment —
  # "name" for the caller's own, "team/name" for a team's — or by its id; pushes cut snapshots,
  # kept on the workspace's VOLUME — see Volumes for history, restore targets and deletion.
  class Workspaces
    include Names

    def initialize(client)
      @c = client
    end

    # +workspace+ ("name" or "team/name") is split into the body's name and team. +packages+ are
    # nixpkgs attributes, optionally pinned ("attr@version"). +ttl_secs+ (600..=2592000) deletes
    # it after that long unused; absent, never. +env+ maps variables to literals or
    # "${{ secrets.NAME }}" references. Unset keywords are omitted (202).
    def create(workspace:, quota_gb:, image: nil, packages: nil, ttl_secs: nil, env: nil)
      team, name = owned(workspace)
      @c.request("POST", "/v1/workspaces",
                 body: { name: name, quota_gb: quota_gb, team: team, image: image,
                         packages: packages, ttl_secs: ttl_secs, env: env }.compact)
    end

    # The caller's workspaces; +team+ scopes to their workspaces in that team.
    def list(team: nil)
      @c.request("GET", "/v1/workspaces", query: { team: team })
    end

    def get(workspace:)
      at("GET", workspace)
    end

    # Runs the worktree finalizer: the volume survives while a pushed snapshot references it.
    def delete(workspace:)
      at("DELETE", workspace)
    end

    def start(workspace:)
      at("POST", workspace, "/start")
    end

    # A stop cuts a sync point and tears the workspace down — seconds, never waiting on a replica.
    def stop(workspace:)
      at("POST", workspace, "/stop")
    end

    # Restart a running workspace so it gets the current env (202); 409 when not running.
    def restart(workspace:)
      at("POST", workspace, "/restart")
    end

    # Push a SNAPSHOT of the working copy — the one durable, restorable state (202). +volume+
    # names the volume and is required on its first push; +ttl_secs+ (3600..=31536000) or
    # never: true set its expiry. +push+ is the old name.
    # The push is a storage commit of the volume. +description+ and +labels+ describe the volume
    # (a given one replaces the stored one). +tag+ puts that tag on the new snapshot, moving it
    # from wherever it was; without it the snapshot is untagged (a volume's first is tagged
    # "base"). The answer carries +tag+.
    def take_snapshot(workspace:, message: nil, volume: nil, description: nil, labels: nil,
                      tag: nil, ttl_secs: nil, never: nil)
      at("POST", workspace, "/snapshots",
         body: snapshot_body(message, volume, description, labels, tag, ttl_secs, never))
    end
    alias_method :push, :take_snapshot

    # A new workspace +to+ from this one's state, cut at the moment of the request; the
    # answer's +based_on+ names exactly what it grafted onto.
    def clone(workspace:, to:, task: nil)
      at("POST", workspace, "/clone", body: { name: to, task: task })
    end

    # A new workspace +to+ grafted onto a PUSHED +snapshot+ (a volume name — its snapshot tagged
    # "base", else its newest — "name@N", "name@<tag>" or a snapshot id) — also one
    # whose workspace is long gone. +team+ (or to: "team/name") is required for a
    # team's volume. Absent overrides mean "whatever the snapshot froze".
    def restore(snapshot:, to:, team: nil, image: nil, packages: nil, quota_gb: nil)
      owner, name = owned(to)
      @c.request("POST", "/v1/workspaces/restore",
                 body: { name: name, snapshot_id: snapshot, team: team || owner,
                         image: image, packages: packages, quota_gb: quota_gb }.compact)
    end

    # Replace the package list; pinned entries are locked before anything is written.
    def set_packages(workspace:, packages:)
      at("PATCH", workspace, body: { packages: packages })
    end

    # Seconds unused before the workspace is deleted (600..=2592000); nil clears it. Not for a
    # capsule or a bench.
    def set_ttl(workspace:, ttl_secs:)
      at("PUT", workspace, "/ttl", body: { ttl_secs: ttl_secs })
    end

    # Replace the whole env (literals or "${{ secrets.NAME }}" references); takes effect on the
    # next start. A running workspace is only marked restart_required unless
    # restart_on_env_change: true.
    def set_env(workspace:, env:, restart_on_env_change: nil)
      at("PUT", workspace, "/env", body: { env: env, restartOnEnvChange: restart_on_env_change }.compact)
    end

    # Re-resolve every pinned package — the only call that moves existing locks.
    def update_packages(workspace:)
      at("POST", workspace, "/packages/update")
    end

    # The workspace's tool-server address and token — answered to the owner alone.
    def tools(workspace:)
      at("GET", workspace, "/tools")
    end

    # An Ide bound to this workspace's tool server. The address is a private IP: reachable from
    # inside Kloudlite (a bench); from a laptop, tunnel with `kl-connect ws ide` and use
    # Ide.new(url: "http://127.0.0.1:7788", token: token) instead.
    def ide(workspace:)
      doc = tools(workspace: workspace)
      Ide.new(url: "http://#{doc['address']}", token: doc["token"])
    end

    private

    def at(method, workspace, tail = "", body: nil)
      owner, name = owned(workspace)
      @c.request(method, "/v1/workspaces/#{seg(name)}#{tail}", body: body, query: { owner: owner })
    end
  end

  # A workspace's tool server (`kl ide serve`): the full tool set over plain HTTP — GET /tools
  # lists every tool with its schema, POST /tools/{name} runs one. +call+ takes anything the
  # listing names; nil arguments are dropped, so every optional means "the tool's own default".
  class Ide
    def initialize(url:, token: nil, timeout: 630)
      @url = url.sub(%r{/+\z}, "")
      @token = token
      @timeout = timeout
    end

    # Every tool, with its JSON schema — the authority on arguments.
    def list
      http("GET", "/tools")
    end

    # +tool+ names it; every other keyword is the tool's own argument, sent as given.
    def call(tool:, **args)
      body = args.compact.transform_keys(&:to_s)
      http("POST", "/tools/#{URI.encode_www_form_component(tool.to_s).gsub("+", "%20")}", body)
    end

    # files
    def read(path: nil, paths: nil, offset: nil, limit: nil)
      call(tool: "read", path: path, paths: paths, offset: offset, limit: limit)
    end

    def write(path:, content:)
      call(tool: "write", path: path, content: content)
    end

    # One file as (path:, edits:), several as files: [{path:, edits:}]; each edit is
    # {old:, new:, replace_all:?} and the whole call is atomic.
    def edit(path: nil, edits: nil, files: nil)
      call(tool: "edit", path: path, edits: edits, files: files)
    end

    def patch(diff:, cwd: nil)
      call(tool: "patch", diff: diff, cwd: cwd)
    end

    def glob(pattern:, cwd: nil)
      call(tool: "glob", pattern: pattern, cwd: cwd)
    end

    def grep(pattern:, cwd: nil, glob: nil, mode: nil, context: nil, ignore_case: nil, max: nil)
      call(tool: "grep", pattern: pattern, cwd: cwd, glob: glob, mode: mode,
                         context: context, ignore_case: ignore_case, max: max)
    end

    # commands and processes — background: true (formerly detach:, still read) answers {id}, passed back as +process+
    def exec(cmd:, cwd: nil, env: nil, timeout_ms: nil, head: nil, tail: nil, quiet: nil, background: nil, detach: nil)
      call(tool: "exec", cmd: cmd, cwd: cwd, env: env, timeout_ms: timeout_ms,
                         head: head, tail: tail, quiet: quiet, background: background.nil? ? detach : background)
    end

    def process_list
      call(tool: "process_list")
    end

    def process_output(process:, since: nil, since_err: nil)
      call(tool: "process_output", id: process, since: since, since_err: since_err)
    end

    def process_write(process:, data:)
      call(tool: "process_write", id: process, data: data)
    end

    def process_kill(process:, signal: nil)
      call(tool: "process_kill", id: process, signal: signal)
    end

    # watches — +watch+ answers {id}, passed back as +watch+
    def watch(paths: nil, cmd: nil, pattern: nil, once: nil)
      call(tool: "watch", paths: paths, cmd: cmd, pattern: pattern, once: once)
    end

    def watch_poll(watch:, since: nil)
      call(tool: "watch_poll", id: watch, since: since)
    end

    def watch_stop(watch:)
      call(tool: "watch_stop", id: watch)
    end

    # containers (the hidden per-owner builder)
    def container_build(tags:, context: nil, file: nil, build_args: nil, platform: nil,
                        no_cache: nil, timeout_ms: nil, head: nil, tail: nil)
      call(tool: "container_build", tags: tags, context: context, file: file, build_args: build_args,
                                    platform: platform, no_cache: no_cache, timeout_ms: timeout_ms,
                                    head: head, tail: tail)
    end

    def container_push(src:, dst:)
      call(tool: "container_push", src: src, dst: dst)
    end

    private

    def http(method, path, body = nil)
      uri = URI.parse(@url + path)
      req = Net::HTTP.const_get(method.capitalize).new(uri)
      req["User-Agent"] = USER_AGENT
      req["Accept"] = "application/json"
      req["Authorization"] = "Bearer #{@token}" if @token
      if body
        req["Content-Type"] = "application/json"
        req.body = JSON.generate(body)
      end
      resp = Net::HTTP.start(uri.hostname, uri.port,
                             use_ssl: uri.scheme == "https",
                             open_timeout: @timeout, read_timeout: @timeout) { |http| http.request(req) }
      raise Client.api_error(resp.code.to_i, resp.body) unless resp.is_a?(Net::HTTPSuccess)
      resp.body.nil? || resp.body.empty? ? nil : JSON.parse(resp.body)
    end
  end

  # Multi-service environments, over /v1/environments: a set of containers sharing one disk. An
  # environment is named by ONE string — "name" for the caller's own, "team/name" for a team's —
  # or by its id ("env-…"). Each service is a hash: +name+ and +image+, plus optional +ports+,
  # +env+, +command+ and +mounts+ ([{ folder:, path: }], a folder of the environment's disk).
  class Environments
    include Names

    def initialize(client)
      @c = client
    end

    # +snapshot+ grows it from a pushed snapshot — also one of a deleted environment — and
    # then +services+ default to the ones that snapshot froze. +ttl_secs+ (600..=2592000) deletes
    # it after that long unused; absent, never.
    def create(environment:, services: nil, quota_gb: nil, snapshot: nil, ttl_secs: nil)
      owner, name = owned(environment)
      @c.request("POST", "/v1/environments",
                 body: { name: name, owner: owner,
                         services: services.nil? || services.empty? ? nil : fill(services),
                         quota_gb: quota_gb, snapshot_id: snapshot, ttl_secs: ttl_secs }.compact)
    end

    # The caller's environments and their teams'; +owner+ narrows to one handle or team.
    def list(owner: nil)
      @c.request("GET", "/v1/environments", query: { owner: owner })
    end

    def get(environment:)
      at("GET", environment)
    end

    # Replace the WHOLE service list. A removed service keeps its folders, so re-adding finds its
    # data. A changed env only marks a running service restartRequired unless
    # restart_on_env_change: true.
    def set_services(environment:, services:, restart_on_env_change: nil)
      at("PATCH", environment,
         body: { services: fill(services), restartOnEnvChange: restart_on_env_change }.compact)
    end

    def start(environment:)
      at("POST", environment, "/start")
    end

    def stop(environment:)
      at("POST", environment, "/stop")
    end

    # Restart one service so it gets the current env (202); 409 when the environment is not running.
    def restart(environment:, service:)
      at("POST", environment, "/services/#{seg(service)}/restart")
    end

    # Seconds the environment may sit unused (600..=2592000) before it is deleted; nil clears.
    def set_ttl(environment:, ttl_secs:)
      at("PUT", environment, "/ttl", body: { ttl_secs: ttl_secs })
    end

    # The volume survives while a pushed snapshot references it.
    def delete(environment:)
      at("DELETE", environment)
    end

    # Push a SNAPSHOT of every service's data and the service list, a storage commit (202).
    # +volume+ names the volume and is required on its first push; +description+, +labels+ and
    # +tag+ are as in Workspaces#take_snapshot. +push+ is the old name.
    def take_snapshot(environment:, message: nil, volume: nil, description: nil, labels: nil,
                      tag: nil, ttl_secs: nil, never: nil)
      at("POST", environment, "/snapshots",
         body: snapshot_body(message, volume, description, labels, tag, ttl_secs, never))
    end
    alias_method :push, :take_snapshot

    # A new environment +to+ ("name"; "team/name" only with +snapshot+): a copy of the live disk,
    # or with +snapshot+ of one of this environment's snapshots. +services+ and +quota_gb+ apply
    # only with +snapshot+.
    def clone(environment:, to:, snapshot: nil, services: nil, quota_gb: nil, ttl_secs: nil)
      owner, name = owned(to)
      at("POST", environment, "/clone",
         body: { name: name, owner: owner, snapshot_id: snapshot,
                 services: services.nil? || services.empty? ? nil : fill(services),
                 quota_gb: quota_gb, ttl_secs: ttl_secs }.compact)
    end

    # Put THIS environment back to one of its own snapshots, services and data (202). A
    # persistent service the snapshot lacks is a 409 naming it; list it in +discard+ to accept
    # losing its data.
    def restore(environment:, snapshot:, discard: nil)
      at("POST", environment, "/restore", body: { snapshot_id: snapshot, discard: discard }.compact)
    end

    private

    def at(method, environment, tail = "", body: nil)
      owner, name = owned(environment)
      @c.request(method, "/v1/environments/#{seg(name)}#{tail}", body: body, query: { owner: owner })
    end

    # The server requires every field; fill the ones a caller leaves out.
    def fill(services)
      services.map { |sv| { command: [], env: {}, mounts: [], ports: [] }.merge(sv.transform_keys(&:to_sym)) }
    end
  end

  # Netgroups, over /v1/netgroups: some of YOUR workspaces in one team, joined to one
  # environment, with one idle clock. Many people's netgroups connect to the same environment
  # and collaborate through it; an intercept a netgroup takes is environment-wide, and the
  # netgroup owns it — only it can release it, and a member leaving or the netgroup ending
  # releases it.
  #
  # A netgroup is named like an environment — "name" (personal) or "team/name" — or by its id;
  # a workspace by its id, name or "team/name", sent verbatim.
  class Netgroups
    include Names

    def initialize(client)
      @c = client
    end

    # +environment+, when given, must be the netgroup's team's: an id, a name or "team/name";
    # without one it connects to nothing until +connect+. +ttl_secs+ (600..=2592000) deletes it
    # after that long unused; +idle_secs+ (60..=1800) idle-stops its members after that long
    # unused, in place of the region's window.
    def create(netgroup:, environment: nil, ttl_secs: nil, idle_secs: nil)
      team, name = owned(netgroup)
      @c.request("POST", "/v1/netgroups",
                 body: { name: name, team: team, environment: environment, ttl_secs: ttl_secs,
                         idle_secs: idle_secs }.compact)
    end

    # Seconds unused before its members idle-stop (60..=1800); nil follows the region's window again.
    def set_idle(netgroup:, secs:)
      at("PUT", netgroup, "/idle", body: { idle_secs: secs })
    end

    # Seconds unused before the netgroup is deleted (600..=2592000); nil clears it.
    def set_ttl(netgroup:, ttl_secs:)
      at("PUT", netgroup, "/ttl", body: { ttl_secs: ttl_secs })
    end

    def list(team: nil)
      @c.request("GET", "/v1/netgroups", query: { team: team })
    end

    # The netgroup with its +workspaces+ and the +intercepts+ it holds.
    def get(netgroup:)
      at("GET", netgroup)
    end

    # Releases its intercepts, deletes the workspaces made in it and lets the joined ones go.
    def delete(netgroup:)
      at("DELETE", netgroup)
    end

    # Sets, switches or (nil) clears the netgroup's environment. Its intercepts in the old
    # environment are released first.
    def connect(netgroup:, environment:)
      at("PUT", netgroup, "/environment", body: { environment: environment })
    end

    # Stop every workspace in the netgroup (202, {"stopped" => [ids]}).
    def stop(netgroup:)
      at("POST", netgroup, "/stop")
    end

    # Start the netgroup's environment and every workspace in it.
    def start(netgroup:)
      at("POST", netgroup, "/start")
    end

    # Create a workspace +workspace+ (a bare name) in the netgroup, in its team (201); it is
    # deleted with the netgroup. +cpu+ (1..=8) and +memory_gb+ (1..=32) size it.
    def create_workspace(netgroup:, workspace:, image: nil, packages: nil, ttl_secs: nil, env: nil, cpu: nil, memory_gb: nil)
      at("POST", netgroup, "/workspaces",
         body: { name: workspace, image: image, packages: packages, ttl_secs: ttl_secs, env: env,
                 cpu: cpu, memory_gb: memory_gb }.compact)
    end

    # A standalone workspace of yours (a device one too) joins: it follows the netgroup's idle
    # clock and reaches its environment.
    def join(netgroup:, workspace:)
      at("POST", netgroup, "/workspaces", body: { workspace: workspace })
    end

    # The workspace leaves and is standalone again, its intercepts released; +delete+ deletes it
    # instead (a capsule, or a workspace made in the netgroup).
    def leave(netgroup:, workspace:, delete: false)
      owner, name = owned(netgroup)
      @c.request("DELETE", "/v1/netgroups/#{seg(name)}/workspaces/#{seg(workspace)}",
                 query: { owner: owner, delete: delete ? "true" : nil })
    end

    # Create a capsule in the netgroup (202), in its team and reaching its environment.
    # Same inputs as Capsules#create (+team+ must be the netgroup's).
    def create_capsule(netgroup:, cmd:, **options)
      Capsule.new(@c, at("POST", netgroup, "/capsules", body: Capsules.body(cmd: cmd, **options)))
    end

    # Send everything that calls +service+ in the environment to +workspace+ (a member), +ports+
    # mapping each service port to the workspace port that answers it ({ 8080 => 3000 }); an
    # unmapped port answers on the same number.
    def intercept(netgroup:, service:, workspace:, ports: nil)
      at("POST", netgroup, "/intercepts",
         body: { service: service, workspace: workspace,
                 ports: (ports || {}).map { |s, w| { service: Integer(s), workspace: Integer(w) } } })
    end

    def release(netgroup:, service:)
      at("DELETE", netgroup, "/intercepts/#{seg(service)}")
    end

    private

    def at(method, netgroup, tail = "", body: nil)
      owner, name = owned(netgroup)
      @c.request(method, "/v1/netgroups/#{seg(name)}#{tail}", body: body, query: { owner: owner })
    end
  end

  # Boxes, over /v1/boxes: a folder of files on a volume of its own size cap, with no VM. With its
  # "code" capability on it also runs JavaScript cells over the files, and the names a cell saves
  # outlive it. A box is named "name" (your own), "team/name" (a team's) or by its id. An MCP
  # attachment is { server: id, as: alias, vars: {…}, tools: […] }, all but +server+ optional.
  class Boxes
    include Names

    def initialize(client)
      @c = client
    end

    # 201 with the box. +capabilities+ (["code"]) turns on what it does beyond holding files;
    # +code+ is the settings of #enable ({ limits:, mcp:, attachKode: }).
    def create(box:, size_gb:, capabilities: nil, code: nil)
      team, name = owned(box)
      @c.request("POST", "/v1/boxes",
                 body: { name: name, team: team, size_gb: size_gb, capabilities: capabilities,
                         code: code }.compact)
    end

    # Your boxes (or +team+'s); +shared+ adds those shared with you.
    def list(team: nil, shared: false)
      @c.request("GET", "/v1/boxes", query: { team: team, shared: shared ? "1" : nil })
    end

    def get(box:)
      at("GET", box)
    end

    # 202; its files and saved state go with it.
    def delete(box:)
      at("DELETE", box)
    end

    # Grow while the quota has room; a shrink below the bytes it holds is a 409.
    def resize(box:, size_gb:)
      at("PUT", box, "/size", body: { size_gb: size_gb })
    end

    # Share it with +team+, +mode+ "read" or "write"; again changes the mode.
    def share(box:, team:, mode: "read")
      at("PUT", box, "/shares", body: { team: team, mode: mode })
    end

    def unshare(box:, team:)
      at("DELETE", box, "/shares", body: { team: team })
    end

    # All fourteen capabilities as [{"name", "on", "available", "sensitive"}].
    def capabilities(box:)
      at("GET", box, "/capabilities")
    end

    # Turn +capability+ on; the settings given replace the kept ones. +settings+ is the capability's
    # own body (mail: {name:, allow:}, publish: {path:}, browser: {locale:, viewport:, ...}); code also
    # has the keywords: +attach_kode+ (server default true) attaches Kode's own tools as "kode".
    def enable(box:, capability: "code", memory_mb: nil, cell_timeout_ms: nil, mcp: nil, attach_kode: nil, settings: nil)
      limits = { memoryMb: memory_mb, cellTimeoutMs: cell_timeout_ms }.compact
      body = { limits: limits.empty? ? nil : limits, mcp: mcp, attachKode: attach_kode }.compact.merge(settings || {})
      at("PUT", box, "/capabilities/#{seg(capability)}", body: body.empty? ? nil : body)
    end

    # Turn any +capability+ off; its settings and files stay.
    def disable(box:, capability: "code")
      at("DELETE", box, "/capabilities/#{seg(capability)}")
    end

    # Run one cell: a door from POST /door, then POST {url}/cells. A retry with the same
    # +request_id+ (a fresh one by default) answers the first run's answer.
    def run(box:, code:, timeout_ms: nil, request_id: nil)
      door = at("POST", box, "/door")
      Ide.new(url: door["url"], token: door["token"]).__send__(
        :http, "POST", "/cells",
        { code: code, timeoutMs: timeout_ms, requestId: request_id || SecureRandom.uuid }.compact
      )
    end

    # Replace the box's MCP attachments.
    def set_mcp(box:, attachments:)
      at("PUT", box, "/mcp", body: attachments)
    end

    # Change one attachment's var overrides or tools; each given replaces.
    def update_mcp(box:, alias_name:, vars: nil, tools: nil)
      at("PATCH", box, "/mcp/#{seg(alias_name)}", body: { vars: vars, tools: tools }.compact)
    end

    def detach_mcp(box:, alias_name:)
      at("DELETE", box, "/mcp/#{seg(alias_name)}")
    end

    # Check one attachment with its effective vars.
    def check_mcp(box:, alias_name:)
      at("POST", box, "/mcp/#{seg(alias_name)}/check")
    end

    # The saved names with kind and size; with +name+, that one's value.
    def state(box:, name: nil)
      at("GET", box, "/state", query: { name: name })
    end

    # The ledger entries after cell +since+ (default 0).
    def ledger(box:, since: nil)
      at("GET", box, "/ledger", query: { since: since })
    end

    def checkpoint(box:)
      at("POST", box, "/checkpoint")
    end

    # Capabilities, <cap>_<verb>: each posts a door (POST /files) for the mode its route needs (write
    # when it changes the box) and calls it. The answer is the parsed JSON.

    # {"matches" => [{"path", "line", "text"}], "truncated"}.
    def grep(box:, pattern:, path: nil, limit: nil)
      work("read", box, "GET", "/grep", query: { pattern: pattern, path: path, limit: limit }, svc: "files")
    end

    def diff(box:, path:, to:)
      work("read", box, "GET", "/diff", query: { path: path, to: to }, svc: "files")
    end

    # Archive +path+ into +to+ (.zip, .tar, .tar.gz, .tar.zst).
    def pack(box:, path:, to:)
      work("write", box, "POST", "/pack", { path: path, to: to }, svc: "files")
    end

    def unpack(box:, path:, to:)
      work("write", box, "POST", "/unpack", { path: path, to: to }, svc: "files")
    end

    def browser_start(box:)
      at("POST", box, "/browser/start")
    end

    def browser_stop(box:)
      at("POST", box, "/browser/stop")
    end

    # One action of the browser tool, as BrowserSandboxes#act: browser_action(box: b, action: "navigate", url: u).
    def browser_action(box:, action:, **args)
      at("POST", box, "/browser/actions", body: { action: action, **args }.compact)
    end

    # Keep the TOTP secret of an otpauth://totp/ URI; it never comes back out.
    def authenticator_add(box:, uri:, name: nil)
      at("POST", box, "/authenticator", body: { uri: uri, name: name }.compact)
    end

    def authenticator_list(box:)
      at("GET", box, "/authenticator")
    end

    def authenticator_code(box:, name:)
      at("POST", box, "/authenticator/#{seg(name)}/code")
    end

    def authenticator_rm(box:, name:)
      at("DELETE", box, "/authenticator/#{seg(name)}")
    end

    # SQL over the box's files and tables (a write door); +to+ writes the rows to a file.
    def data_query(box:, sql:, to: nil)
      work("write", box, "POST", "/data/query", { sql: sql, to: to })
    end

    def data_tables(box:)
      work("read", box, "GET", "/data/tables")
    end

    def data_describe(box:, name: nil, path: nil)
      work("read", box, "GET", "/data/describe", query: { name: name, path: path })
    end

    def documents_text(box:, doc:)
      work("read", box, "POST", "/documents/text", { doc: doc })
    end

    def documents_info(box:, doc:)
      work("read", box, "POST", "/documents/info", { doc: doc })
    end

    def documents_convert(box:, doc:, out:, sheet: nil)
      work("write", box, "POST", "/documents/convert", { doc: doc, out: out, sheet: sheet })
    end

    def documents_render(box:, doc:, out:, pages: nil, dpi: nil)
      work("write", box, "POST", "/documents/render", { doc: doc, out: out, pages: pages, dpi: dpi })
    end

    def documents_ocr(box:, doc:, pages: nil)
      work("read", box, "POST", "/documents/ocr", { doc: doc, pages: pages })
    end

    # +op+ is "merge" (+docs+), "split" (+doc+) or "pages" (keep +pages+ of +doc+).
    def documents_pdf(box:, op:, out:, doc: nil, docs: nil, pages: nil)
      work("write", box, "POST", "/documents/pdf", { op: op, out: out, doc: doc, docs: docs, pages: pages })
    end

    def documents_write(box:, out:, blocks: nil, sheets: nil, template: nil, replace: nil)
      work("write", box, "POST", "/documents/write", { out: out, blocks: blocks, sheets: sheets, template: template, replace: replace })
    end

    def media_probe(box:, path:)
      work("read", box, "GET", "/media/probe", query: { path: path })
    end

    def media_convert(box:, path:, to:, height: nil)
      work("write", box, "POST", "/media/convert", { path: path, to: to, height: height })
    end

    def media_trim(box:, path:, to:, end_s:, start_s: nil, height: nil)
      work("write", box, "POST", "/media/trim", { path: path, to: to, start_s: start_s, end_s: end_s, height: height })
    end

    def media_thumbnail(box:, path:, to:, at_s: nil, height: nil)
      work("write", box, "POST", "/media/thumbnail", { path: path, to: to, at_s: at_s, height: height })
    end

    def media_frames(box:, path:, to:, every_s: nil, max_frames: nil, height: nil)
      work("write", box, "POST", "/media/frames", { path: path, to: to, every_s: every_s, max_frames: max_frames, height: height })
    end

    def media_transcribe(box:, path:, to: nil, transcript: nil, language: nil)
      work("write", box, "POST", "/media/transcribe", { path: path, to: to, transcript: transcript, language: language })
    end

    # A long media call answers "running" with its id; poll it here.
    def media_job(box:, job_id:)
      work("read", box, "GET", "/media/job", query: { id: job_id })
    end

    def git_clone(box:, url:, repo: nil, branch: nil, depth: nil, token: nil, git_user: nil)
      work("write", box, "POST", "/git/clone", { url: url, repo: repo, branch: branch, depth: depth, token: token, user: git_user })
    end

    def git_status(box:, repo:)
      work("read", box, "GET", "/git/status", query: { repo: repo })
    end

    def git_log(box:, repo:, rev: nil, count: nil)
      work("read", box, "GET", "/git/log", query: { repo: repo, rev: rev, limit: count })
    end

    def git_diff(box:, repo:, rev: nil, against: nil, staged: nil, file: nil)
      work("read", box, "GET", "/git/diff", query: { repo: repo, from: rev, to: against, staged: staged || nil, path: file })
    end

    def git_show(box:, repo:, rev: nil, file: nil)
      work("read", box, "GET", "/git/show", query: { repo: repo, rev: rev, path: file })
    end

    # +op+ "list" (default, a read door), "create" or "switch" (a write door).
    def git_branch(box:, repo:, op: nil, branch: nil, rev: nil)
      work(op.nil? || op == "list" ? "read" : "write", box, "POST", "/git/branch", { repo: repo, op: op, name: branch, from: rev })
    end

    def git_add(box:, repo:, paths:)
      work("write", box, "POST", "/git/add", { repo: repo, paths: paths })
    end

    def git_commit(box:, repo:, message:)
      work("write", box, "POST", "/git/commit", { repo: repo, message: message })
    end

    def git_pull(box:, repo:, token: nil, git_user: nil)
      work("write", box, "POST", "/git/pull", { repo: repo, token: token, user: git_user })
    end

    def git_push(box:, repo:, branch: nil, token: nil, git_user: nil)
      work("write", box, "POST", "/git/push", { repo: repo, branch: branch, token: token, user: git_user })
    end

    # Ask the person a question; +kind+ is approve, choice, text or secret. Answering is the console's
    # alone. 201 with the question's "id".
    def ask_question(box:, kind:, question:, options: nil)
      at("POST", box, "/ask", body: { kind: kind, question: question, options: options }.compact)
    end

    def ask_list(box:)
      at("GET", box, "/ask")
    end

    # One long-poll; "answer" is nil until answered, so call again.
    def ask_wait(box:, question_id:, wait: nil)
      at("GET", box, "/ask/#{seg(question_id)}", query: { wait: wait })
    end

    def ask_cancel(box:, question_id:)
      at("DELETE", box, "/ask/#{seg(question_id)}")
    end

    def mail_address(box:)
      work("read", box, "GET", "/mail/address", svc: "files")
    end

    # The inbox, newest first.
    def mail_list(box:, limit: nil)
      work("read", box, "GET", "/mail/list", query: { limit: limit }, svc: "files")
    end

    # One inbox message by its path; +save_to+ also saves its attachments there (a write door).
    def mail_read(box:, message:, save_to: nil)
      work(save_to ? "write" : "read", box, save_to ? "POST" : "GET", "/mail/read", query: { path: message, to: save_to }, svc: "files")
    end

    def mail_send(box:, recipients:, subject:, text: nil, html: nil, attachments: nil, reply_to: nil)
      work("write", box, "POST", "/mail/send", { to: recipients, subject: subject, text: text, html: html, attachments: attachments, reply_to: reply_to })
    end

    def mail_sent(box:, limit: nil)
      work("read", box, "GET", "/mail/sent", query: { limit: limit })
    end

    def sheet_list(box:)
      work("read", box, "GET", "/sheet/list")
    end

    def sheet_create(box:, workbook:)
      work("write", box, "POST", "/sheet/create", { workbook: workbook })
    end

    def sheet_read(box:, workbook:, sheet: nil, range: nil)
      work("read", box, "GET", "/sheet/read", query: { workbook: workbook, sheet: sheet, range: range })
    end

    def sheet_write(box:, workbook:, cells:, sheet: nil)
      work("write", box, "POST", "/sheet/write", { workbook: workbook, sheet: sheet, cells: cells })
    end

    def sheet_import(box:, workbook:, xlsx:)
      work("write", box, "POST", "/sheet/import", { workbook: workbook, xlsx: xlsx })
    end

    def sheet_export(box:, workbook:, xlsx:)
      work("write", box, "POST", "/sheet/export", { workbook: workbook, xlsx: xlsx })
    end

    def sheet_delete(box:, workbook:)
      work("write", box, "POST", "/sheet/delete", { workbook: workbook })
    end

    def board_note(box:, note:)
      work("write", box, "POST", "/board/notes", { note: note })
    end

    def board_notes(box:, after: nil)
      work("read", box, "GET", "/board/notes", query: { after: after })
    end

    def board_get(box:, key:)
      work("read", box, "GET", "/board/kv", query: { key: key })
    end

    # Set a key; with +version+ only if it is still that version (compare-and-swap).
    def board_set(box:, key:, value:, version: nil)
      work("write", box, "PUT", "/board/kv", { key: key, value: value, version: version })
    end

    def board_delete(box:, key:, version: nil)
      work("write", box, "DELETE", "/board/kv", query: { key: key, version: version })
    end

    def board_keys(box:, prefix: nil)
      work("read", box, "GET", "/board/keys", query: { prefix: prefix })
    end

    # A lease lock; the answer's fence token goes to board_renew and board_unlock.
    def board_lock(box:, lock:, ttl_secs: nil)
      work("write", box, "POST", "/board/lock", { lock: lock, ttl_secs: ttl_secs })
    end

    def board_renew(box:, lock:, fence:, ttl_secs: nil)
      work("write", box, "POST", "/board/renew", { lock: lock, fence: fence, ttl_secs: ttl_secs })
    end

    def board_unlock(box:, lock:, fence:)
      work("write", box, "POST", "/board/unlock", { lock: lock, fence: fence })
    end

    def board_publish(box:, event:)
      work("write", box, "POST", "/board/events", { event: event })
    end

    def board_events(box:, after: nil, wait_secs: nil)
      work("read", box, "GET", "/board/events", query: { after: after, wait_secs: wait_secs })
    end

    def search_query(box:, query:, path: nil, file_type: nil, limit: nil)
      work("read", box, "POST", "/search/query", { query: query, path: path, type: file_type, limit: limit })
    end

    def search_index(box:)
      work("read", box, "POST", "/search/index", {})
    end

    def search_status(box:)
      work("read", box, "GET", "/search/status")
    end

    # Delete the index (a write door).
    def search_reset(box:)
      work("write", box, "POST", "/search/reset", {})
    end

    # Files: the box's own folder, through the files door (/list, /content, ...).

    # { "entries" => [{ "name", "type", "size", ... }], "next_cursor" => nil }; every page is followed.
    def ls(box:, path: "/")
      entries = []
      cursor = nil
      loop do
        r = work("read", box, "GET", "/list", nil, query: { path: path, cursor: cursor }, svc: "files")
        entries.concat(r["entries"] || [])
        cursor = r["next_cursor"]
        return { "entries" => entries, "next_cursor" => nil } if cursor.nil? || cursor.empty?
      end
    end

    def stat(box:, path:)
      work("read", box, "GET", "/stat", nil, query: { path: path }, svc: "files")
    end

    # A file's bytes (a binary String).
    def read(box:, path:)
      file("read", box, "GET", "/content", { path: path }).body.to_s.b
    end

    def read_text(box:, path:)
      read(box: box, path: path).force_encoding(Encoding::UTF_8)
    end

    # Create or replace a file from a String, up to 64 MiB (upload takes more): { "path", "size", "etag" }.
    def write(box:, path:, data:, make_parents: false)
      data = data.to_s.b
      raise ArgumentError, "write takes at most 64 MiB; use upload for a larger file" if data.bytesize > FILES_PUT_MAX
      json(file("write", box, "PUT", "/content", { path: path, mkdirs: (make_parents || nil) }, body: data))
    end

    def mkdir(box:, path:, parents: false)
      work("write", box, "POST", "/mkdir", { path: path, parents: parents }, svc: "files")
    end

    def move(box:, src:, dst:, overwrite: false)
      work("write", box, "POST", "/move", { from: src, to: dst, overwrite: overwrite }, svc: "files")
    end

    def rm(box:, path:, recursive: false)
      file("write", box, "DELETE", "/content", { path: path, recursive: (recursive || nil) })
      nil
    end

    # Stream a file to +local_path+; returns the byte count.
    def download(box:, path:, local_path:)
      n = 0
      File.open(local_path, "wb") do |f|
        file("read", box, "GET", "/content", { path: path }, stream: true) do |resp|
          resp.read_body { |chunk| n += f.write(chunk) }
        end
      end
      n
    end

    # Stream +local_path+ up. Up to 64 MiB is one PUT; a larger file goes up in 16 MiB chunks
    # (POST /uploads, PUT /uploads/{id}?offset=, POST /uploads/{id}/commit).
    def upload(box:, local_path:, path:, make_parents: true)
      size = File.size(local_path)
      File.open(local_path, "rb") do |f|
        if size <= FILES_PUT_MAX
          return json(file("write", box, "PUT", "/content", { path: path, mkdirs: (make_parents || nil) },
                           body_stream: f, length: size, stream: true))
        end
        id = work("write", box, "POST", "/uploads", {}, query: { path: path, size: size }, svc: "files")["upload"]
        off = 0
        while off < size
          chunk = f.read(FILES_CHUNK)
          file("write", box, "PUT", "/uploads/#{id}", { offset: off }, body: chunk, stream: true)
          off += chunk.bytesize
        end
        work("write", box, "POST", "/uploads/#{id}/commit", {}, svc: "files")
      end
    end

    private

    # Call a box's files door: POST /files for +mode+, then +path+ under its url, moved to /boxwork/
    # for the work service (svc "files" keeps kode-files).
    def work(mode, box, method, path, body = nil, query: {}, svc: "boxwork")
      door = at("POST", box, "/files", body: { mode: mode })
      base = svc == "files" ? door["url"] : door["url"].sub("/files/", "/boxwork/")
      q = URI.encode_www_form(query.compact)
      Ide.new(url: base, token: door["token"]).__send__(:http, method, q.empty? ? path : "#{path}?#{q}", body&.compact)
    end

    def json(resp)
      resp.body.nil? || resp.body.empty? ? nil : JSON.parse(resp.body)
    end

    # A raw request to the files door for a body (+body+ String or +body_stream+ IO). The Net::HTTP
    # response of a 2xx, ApiError otherwise; +stream+ drops the read time limit and yields the
    # response before its body is read.
    def file(mode, box, method, path, query = {}, body: nil, body_stream: nil, length: nil, stream: false, &block)
      door = at("POST", box, "/files", body: { mode: mode })
      uri = URI.parse(door["url"] + path)
      q = query.compact
      uri.query = URI.encode_www_form(q) unless q.empty?
      req = Net::HTTP.const_get(method.capitalize).new(uri)
      req["User-Agent"] = USER_AGENT
      req["Authorization"] = "Bearer #{door["token"]}"
      if body || body_stream
        req["Content-Type"] = "application/octet-stream"
        body ? req.body = body : (req.body_stream = body_stream)
        req["Content-Length"] = (length || body.bytesize).to_s
      end
      Net::HTTP.start(uri.hostname, uri.port, use_ssl: uri.scheme == "https", open_timeout: FILES_TIMEOUT,
                      read_timeout: stream ? nil : FILES_TIMEOUT) do |http|
        http.request(req) do |resp|
          raise Client.api_error(resp.code.to_i, resp.body) unless resp.is_a?(Net::HTTPSuccess)
          block ? block.call(resp) : resp.body # read the body now: it is gone once the request returns
          return resp
        end
      end
    end

    def at(method, box, tail = "", body: nil, query: {})
      owner, name = owned(box)
      @c.request(method, "/v1/boxes/#{seg(name)}#{tail}", body: body, query: { owner: owner, **query })
    end
  end

  # MCP servers that boxes attach, over /v1/mcp-servers. A server is named "name",
  # "team/name" or by its id. A var is { name:, default:, secret:, description: }; ${NAME} in
  # +url+ or +headers+ is filled from it.
  class McpServers
    include Names

    def initialize(client)
      @c = client
    end

    # 201 { id, status }; the first check runs before the answer.
    def create(server:, url:, description: nil, headers: nil, vars: nil, tools: nil, protocol_version: nil)
      team, name = owned(server)
      @c.request("POST", "/v1/mcp-servers",
                 body: { name: name, team: team, url: url, description: description, headers: headers,
                         vars: vars, tools: tools, protocolVersion: protocol_version }.compact)
    end

    # Your servers (or +team+'s) and the built-in "kode".
    def list(team: nil)
      @c.request("GET", "/v1/mcp-servers", query: { team: team })
    end

    def get(server:)
      at("GET", server)
    end

    # Change the given fields, then re-check.
    def update(server:, url: nil, description: nil, headers: nil, vars: nil, tools: nil, protocol_version: nil)
      at("PATCH", server, body: { url: url, description: description, headers: headers, vars: vars,
                                  tools: tools, protocolVersion: protocol_version }.compact)
    end

    # 204, or 409 IN_USE naming the boxes that attach it.
    def delete(server:)
      at("DELETE", server)
    end

    # Check it now with the defaults.
    def check(server:)
      at("POST", server, "/check")
    end

    # Its tools with input schemas, fetched live; +via+ ("box/alias") uses that attachment's vars.
    def tools(server:, via: nil)
      at("GET", server, "/tools", query: { via: via })
    end

    private

    def at(method, server, tail = "", body: nil, query: {})
      owner, name = owned(server)
      @c.request(method, "/v1/mcp-servers/#{seg(name)}#{tail}", body: body, query: { owner: owner, **query })
    end
  end

  # Cloud Chromium browsers that keep cookies, storage, tabs and downloads, over
  # /v1/browser-sandboxes. A sandbox is named "name", "team/name" or by its id.
  class BrowserSandboxes
    include Names

    def initialize(client)
      @c = client
    end

    # 201; it starts running unless +running+ is false. +viewport+ is { width:, height: }.
    def create(sandbox:, size_gb:, locale: nil, timezone: nil, viewport: nil, tabs: nil, memory_mb: nil,
               running: nil, idle_stop_minutes: nil)
      team, name = owned(sandbox)
      limits = { tabs: tabs, memoryMb: memory_mb }.compact
      @c.request("POST", "/v1/browser-sandboxes",
                 body: { name: name, team: team, sizeGb: size_gb, locale: locale, timezone: timezone,
                         viewport: viewport, limits: limits.empty? ? nil : limits, running: running,
                         idleStopMinutes: idle_stop_minutes }.compact)
    end

    def list(team: nil)
      @c.request("GET", "/v1/browser-sandboxes", query: { team: team })
    end

    def get(sandbox:)
      at("GET", sandbox)
    end

    # 202; its state, downloads and snapshots go with it.
    def delete(sandbox:)
      at("DELETE", sandbox)
    end

    def resize(sandbox:, size_gb:)
      at("PUT", sandbox, "/size", body: { sizeGb: size_gb })
    end

    # Minutes unused before a running browser stops itself (0..=1440, 0 never); from the next start.
    def set_idle(sandbox:, minutes:)
      at("PATCH", sandbox, body: { idleStopMinutes: minutes })
    end

    # 409 RUNNING_LIMIT past 3 running; 503 NO_CAPACITY means try again.
    def start(sandbox:)
      at("POST", sandbox, "/start")
    end

    # Saves the state and closes the browser.
    def stop(sandbox:)
      at("POST", sandbox, "/stop")
    end

    # One action of the browser tool, e.g. act(sandbox: s, action: "navigate", url: u); every
    # other keyword is that action's own argument.
    def act(sandbox:, action:, **args)
      at("POST", sandbox, "/actions", body: { **args, action: action }.compact)
    end

    # "take": a person takes control from the agent; "release" hands it back.
    def control(sandbox:, action:)
      at("POST", sandbox, "/control", body: { action: action })
    end

    # The helpers below wrap +act+. A +target+ is { ref: } | { text:, nth:?, exact:? } | { x:, y: },
    # plus an optional tab:, and is flattened into the action's arguments.

    # The page as an accessibility tree with refs; +scope+ (a ref or text) narrows it, +offset+
    # (lines) pages on from the answer's "next_offset"; "challenge" says a captcha needs a person
    # (see ask_human). Answers tab, url, title, tree, refs, truncated.
    def snapshot(sandbox:, tab: nil, scope: nil, max_chars: nil, interactive_only: nil, offset: nil)
      act(sandbox: sandbox, action: "snapshot", tab: tab, scope: scope, max_chars: max_chars,
          interactive_only: interactive_only, offset: offset)
    end

    # Answers what the click changed: "url", "navigated", "opened_tab", "dialog", "message".
    def click(sandbox:, target:, button: nil, count: nil, modifiers: nil)
      act(sandbox: sandbox, action: "click", **target, button: button, count: count, modifiers: modifiers)
    end

    def dblclick(sandbox:, target:, button: nil, modifiers: nil)
      act(sandbox: sandbox, action: "dblclick", **target, button: button, modifiers: modifiers)
    end

    # Drag +target+ onto +to+ (a target, kept nested) or the point +to_x+/+to_y+.
    def drag(sandbox:, target:, to: nil, to_x: nil, to_y: nil)
      act(sandbox: sandbox, action: "drag", **target, to: to, to_x: to_x, to_y: to_y)
    end

    def hover(sandbox:, target:)
      act(sandbox: sandbox, action: "hover", **target)
    end

    def focus(sandbox:, target:)
      act(sandbox: sandbox, action: "focus", **target)
    end

    # Type +value+ into +target+; +submit+ presses Enter after.
    def type(sandbox:, target:, value:, submit: nil)
      act(sandbox: sandbox, action: "type", **target, value: value, submit: submit)
    end

    def select(sandbox:, target:, value:)
      act(sandbox: sandbox, action: "select", **target, value: value)
    end

    # Put a file into a file input: +path+ in the sandbox's files area, or +name+ with +content_b64+.
    def upload(sandbox:, target:, path: nil, name: nil, content_b64: nil)
      act(sandbox: sandbox, action: "upload", **target, path: path, name: name, content_b64: content_b64)
    end

    # No target: the page; a target alone: into view; +direction+ (up/down/left/right) with +amount+
    # (CSS px) wheels at the target or the viewport.
    def scroll(sandbox:, target: nil, direction: nil, amount: nil)
      act(sandbox: sandbox, action: "scroll", **(target || {}), direction: direction, amount: amount)
    end

    # innerText of +target+, the page, or a downloaded +file+; answers text, chars, truncated.
    def read_text(sandbox:, target: nil, max_chars: nil, file: nil)
      act(sandbox: sandbox, action: "read_text", **(target || {}), max_chars: max_chars, file: file)
    end

    # Wait for one of +text+, +selector+, +url+ (contains), +ref+ or +idle+; +gone+ waits for it to go away.
    def wait_for(sandbox:, text: nil, selector: nil, url: nil, ref: nil, idle: nil, gone: nil, timeout_ms: nil, tab: nil)
      act(sandbox: sandbox, action: "wait_for", text: text, selector: selector, url: url, ref: ref,
          idle: idle, gone: gone, timeout_ms: timeout_ms, tab: tab)
    end

    # Answer the tab's open JS dialog.
    def dialog(sandbox:, accept:, prompt_text: nil, tab: nil)
      act(sandbox: sandbox, action: "dialog", accept: accept, prompt_text: prompt_text, tab: tab)
    end

    def switch_tab(sandbox:, tab:)
      act(sandbox: sandbox, action: "switch_tab", tab: tab)
    end

    # Play, pause, seek (to +time+ seconds), mute or unmute a <video> or <audio>.
    def media(sandbox:, target:, op:, time: nil)
      act(sandbox: sandbox, action: "media", **target, op: op, time: time)
    end

    # Finished downloads ("files") and those still running ("in_progress").
    def downloads(sandbox:)
      act(sandbox: sandbox, action: "downloads")
    end

    # Ask a person to take over (a captcha, a login) and wait until they hand back or +wait_secs+
    # runs out. The service holds each call up to 50 s and answers state "waiting"; this calls
    # again until the state is not "waiting". Answers { state: handed_back|timed_out, handedBack,
    # controller, remaining_secs?, hint? }.
    def ask_human(sandbox:, reason:, wait_secs: nil)
      loop do
        r = at("POST", sandbox, "/actions", body: { action: "ask_human", reason: reason, wait_secs: wait_secs }.compact,
               timeout: 70)
        return r unless r.is_a?(Hash) && r["state"] == "waiting"
      end
    end

    private

    def at(method, sandbox, tail = "", body: nil, timeout: nil)
      owner, name = owned(sandbox)
      @c.request(method, "/v1/browser-sandboxes/#{seg(name)}#{tail}", body: body, query: { owner: owner }, timeout: timeout)
    end
  end

  # Tool boxes, over /v1/tool-boxes: one engine of a KIND (phase 1: "forma", 3D modeling) in a VM of
  # its own, with state that outlives stop and start. A box is named "name", "team/name" or by its
  # id ("tb-…"). Actions go through the box's door: POST /door, then POST {url}/act/{action}. A
  # writing action needs a "control" door, which only the box's one agent gets (403 NOT_CONTROLLER
  # for anyone else). A refusal is an ApiError carrying +code+ and +hint+.
  class ToolBoxes
    include Names

    # The most one +read+ answers; +download+ reads in chunks of it.
    READ_MAX = 1024 * 1024
    # Seconds: above the longest action timeout (30 min).
    ACT_TIMEOUT = 1830

    def initialize(client)
      @c = client
    end

    # The catalog: each kind's id, classes and whole manifest (actions with input schemas).
    def kinds
      @c.request("GET", "/v1/tool-kinds")
    end

    # 201 with the box; it starts running unless +running+ is false. +klass+ is the size class;
    # +from_box+ (with +from_snapshot+, else its newest) makes a clone.
    def create(box:, kind:, klass: nil, size_gb: nil, running: nil, idle_stop_minutes: nil,
               from_box: nil, from_snapshot: nil)
      team, name = owned(box)
      @c.request("POST", "/v1/tool-boxes",
                 body: { name: name, kind: kind, team: team, class: klass, sizeGb: size_gb, running: running,
                         idleStopMinutes: idle_stop_minutes,
                         from: from_box && { box: from_box, snapshot: from_snapshot }.compact }.compact)
    end

    def list(team: nil, kind: nil)
      @c.request("GET", "/v1/tool-boxes", query: { team: team, kind: kind })
    end

    def get(box:)
      at("GET", box)
    end

    # 202; its disk and snapshots go with it. The owner or a team admin only.
    def delete(box:)
      at("DELETE", box)
    end

    # 409 RUNNING_LIMIT past 2 running per owner.
    def start(box:)
      at("POST", box, "/start")
    end

    def stop(box:)
      at("POST", box, "/stop")
    end

    # A class or size applies at the next start; a size only grows.
    def patch(box:, idle_stop_minutes: nil, klass: nil, size_gb: nil)
      at("PATCH", box, "", { idleStopMinutes: idle_stop_minutes, class: klass, sizeGb: size_gb }.compact)
    end

    # Give control to +agent+ ("token:<id16>" or "netgroup:<name>"); nil frees it for the next agent
    # that opens a control door.
    def handoff(box:, agent:)
      at("POST", box, "/handoff", { agent: agent })
    end

    # "take": a person takes control of the box; "release" hands it back.
    def control(box:, action:)
      at("POST", box, "/control", { action: action })
    end

    # Move a stopped box to its kind's newest version (empties the journal).
    def upgrade(box:)
      at("POST", box, "/upgrade")
    end

    # { "url", "token", "expires_at", "mode", "embed_url"? }; +mode+ is "control" or "view".
    def door(box:, mode:)
      at("POST", box, "/door", { mode: mode })
    end

    # An iframe-able live viewer of the box at the gateway (the token is in the URL fragment). It
    # posts { type: "kode:toolbox:ready" } and then, per action the box runs,
    # { type: "kode:toolbox:event", seq:, action:, ok:, summary: } to the parent page.
    def embed_url(box:, mode: "view", ttl_secs: nil)
      d = at("POST", box, "/door", { mode: mode, embed: true, ttlSecs: ttl_secs }.compact)
      d && d["embed_url"] or raise "the door answer carried no embed_url"
    end

    # Run one action of the box's kind (or a built-in) through a control door; +input+ is checked
    # against its schema. Answers { "text", "images": [{ "path", "bytes", "png"? }] }.
    def act(box:, action:, input: {})
      through(box, "control", "POST", "/act/#{seg(action)}", input)
    end

    # Forma: run Forma code against the scene; +out+ paths are built, rendered and exported in the
    # same call. +view+ is quad|front|back|right|left|top|iso.
    def eval(box:, code:, strict: nil, out: nil, part: nil, scene: nil, size: nil, view: nil)
      act(box: box, action: "eval",
          input: { code: code, strict: strict, out: out, part: part, scene: scene, size: size, view: view }.compact)
    end

    # Forma: read the scene (invariants), one +part+, +lint+, or a language +topic+; writes nothing.
    def inspect(box: nil, topic: nil, part: nil, lint: nil)
      return super() if box.nil? # Object#inspect stays usable
      act(box: box, action: "inspect", input: { topic: topic, part: part, lint: lint }.compact)
    end

    # Forma: scene checkpoints: "checkpoint"/"rollback" a +tag+, "undo", or "reset" (also empties the journal).
    def tx(box:, action:, tag: nil)
      act(box: box, action: "tx", input: { action: action, tag: tag }.compact)
    end

    # Forma: write the scene (or one +part+) to +path+ or +paths+ (.glb .step .stl .3mf .obj .svg
    # .png). Answers the act result plus "paths", the files written (as download and read take them).
    def export(box:, path: nil, paths: nil, part: nil, scene: nil, size: nil, view: nil)
      input = { path: path, paths: paths, part: part, scene: scene, size: size, view: view }.compact
      act(box: box, action: "export", input: input).merge("paths" => paths || (path ? [path] : []))
    end

    # The entries of a directory under files/ (the root by default).
    def files(box:, path: nil)
      through(box, "view", "POST", "/act/files", { path: path }.compact)
    end

    # At most +length+ (<= 1 MiB) bytes of a file from +offset+: "text" when UTF-8, else "base64".
    def read(box:, path:, offset: nil, length: nil)
      through(box, "view", "POST", "/act/read", { path: path, offset: offset, length: length }.compact)
    end

    # Write text (at most 1 MiB) to a file under files/.
    def write(box:, path:, content:)
      through(box, "control", "POST", "/act/write", { path: path, content: content })
    end

    # The kind's manifest, the engine's own descriptions and the built-ins.
    def describe(box:)
      through(box, "view", "GET", "/describe", nil)
    end

    # A whole file's bytes (a binary String), read through +read+ 1 MiB at a time over one view door.
    def download(box:, path:)
      d = door(box: box, mode: "view")
      ide = Ide.new(url: d["url"], token: d["token"])
      out = String.new(encoding: Encoding::BINARY)
      loop do
        r = ide.__send__(:http, "POST", "/act/read", { path: path, offset: out.bytesize, length: READ_MAX })
        chunk = r["base64"] ? r["base64"].unpack1("m") : r["text"].to_s.encode("UTF-8").b
        out << chunk
        break if chunk.bytesize < READ_MAX
      end
      out
    end

    # The box's recent actions (the last 200), read through the api.
    def history(box:)
      at("GET", box, "/history")
    end

    # Newest first.
    def snapshots(box:)
      at("GET", box, "/snapshots")
    end

    # 202 { "snapshot", "version" }; a running box is 409: stop it first.
    def take_snapshot(box:, message: nil)
      at("POST", box, "/snapshots", { message: message }.compact)
    end

    # A stopped box's disk goes back to +snapshot+ (a version or an id) before its next start.
    def restore(box:, snapshot:)
      at("POST", box, "/restore", { from: snapshot })
    end

    private

    def through(box, mode, method, path, body)
      d = door(box: box, mode: mode)
      Ide.new(url: d["url"], token: d["token"], timeout: ACT_TIMEOUT).__send__(:http, method, path, body)
    end

    def at(method, box, tail = "", body = nil)
      owner, name = owned(box)
      @c.request(method, "/v1/tool-boxes/#{seg(name)}#{tail}", body: body, query: { owner: owner })
    end
  end

  # An owner's named secrets, over /v1/secrets. A value goes in and never comes back: +list+
  # answers names with who and when. Reference one from a workspace env as "${{ secrets.NAME }}".
  # +scope+ "mine" (default) is your own secret in the team +owner+ (for your own handle, your
  # personal one); "team" is the team's shared secret and needs an admin.
  class Secrets
    include Names

    def initialize(client)
      @c = client
    end

    def set(owner:, name:, value:, scope: "mine")
      @c.request("PUT", path(owner, scope, name), body: { value: value })
      nil
    end

    def list(owner:, scope: "mine")
      @c.request("GET", path(owner, scope))
    end

    # 409 while a workspace or environment still references it; the body names them.
    def delete(owner:, name:, scope: "mine")
      @c.request("DELETE", path(owner, scope, name))
      nil
    end

    private

    def path(owner, scope, name = nil)
      raise ArgumentError, "scope is 'mine' or 'team', got #{scope.inspect}" unless %w[mine team].include?(scope.to_s)

      "/v1/secrets/#{seg(owner)}#{'/mine' if scope.to_s == 'mine'}#{"/#{seg(name)}" if name}"
    end
  end

  # The provider accounts linked to an owner, over /v1/connectors.
  class Connectors
    include Names

    def initialize(client)
      @c = client
    end

    # Connectors by name; +owner+ is a handle or team slug, default your own.
    def list(owner: nil)
      @c.request("GET", "/v1/connectors", query: { owner: owner })
    end

    # Remove a connector (204); a team's needs an admin.
    def delete(name:)
      @c.request("DELETE", "/v1/connectors/#{seg(name)}")
      nil
    end
  end

  # The btrfs volumes behind workspaces and environments: their snapshots, restore targets, and
  # the deletes — over /v1/volumes.
  class Volumes
    include Names

    def initialize(client)
      @c = client
    end

    # +kind+ is "workspace" or "environment"; +owner+ a handle or team slug; +label+ keeps the
    # volumes that carry it.
    def list(kind: nil, owner: nil, label: nil)
      @c.request("GET", "/v1/volumes", query: { kind: kind, owner: owner, label: label })
    end

    # A volume by its id, named or not: its disks and its snapshots, newest first.
    def get_by_id(volume:)
      @c.request("GET", "/v1/volumes/#{seg(volume)}")
    end

    # Refused (409) for a sync point or a running worktree's base; deleting a detached volume's
    # last snapshot deletes the volume.
    def delete_snapshot(volume:, snapshot:)
      @c.request("DELETE", "/v1/volumes/#{seg(volume)}/snapshots/#{seg(snapshot)}")
    end

    # Takes a DETACHED volume with all its snapshots; refused while a working copy remains.
    def delete_by_id(volume:)
      @c.request("DELETE", "/v1/volumes/#{seg(volume)}")
    end

    # One named volume; +owner+ is your handle or a team slug. It carries +description+,
    # +labels+ and +tags+ (each tag with the number of the snapshot it is on).
    def get(owner:, name:)
      @c.request("GET", named(owner, name))
    end

    # Set or clear the description and the labels; nil leaves a field as it is, "" removes the
    # description and [] the labels. Answers the volume.
    def describe(owner:, name:, description: nil, labels: nil)
      @c.request("PATCH", named(owner, name),
                 body: { description: description, labels: labels }.compact)
    end

    # Put +tag+ on a snapshot, or move it there: give +version+ (the snapshot number) or
    # +snapshot+ (a snapshot id), not both. Answers the volume.
    def set_tag(owner:, name:, tag:, version: nil, snapshot: nil)
      @c.request("PUT", named(owner, name, "/tags/#{seg(tag)}"),
                 body: { version: version, snapshot: snapshot }.compact)
    end

    # Remove a tag (204); its snapshot stays.
    def delete_tag(owner:, name:, tag:)
      @c.request("DELETE", named(owner, name, "/tags/#{seg(tag)}"))
    end

    # The storage commits of a named volume, newest first; each row carries the +tags+ on it.
    def versions(owner:, name:)
      @c.request("GET", named(owner, name, "/versions"))
    end

    # Delete a named volume and every snapshot on it (204); the name is free again.
    def delete(owner:, name:)
      @c.request("DELETE", named(owner, name))
    end

    # Delete storage commit +n+ (204); deleting the last one deletes the volume. A tagged
    # snapshot is refused (409).
    def delete_version(owner:, name:, n:)
      @c.request("DELETE", named(owner, name, "/versions/#{Integer(n)}"))
    end

    private

    def named(owner, name, tail = "")
      "/v1/volumes/#{seg(owner)}/#{seg(name)}#{tail}"
    end
  end

  # Throwaway, isolated machines that run ONE command, over /v1/capsules. A capsule starts from
  # an image, from one of your workspaces (+from_workspace+) or from a pushed snapshot
  # (+from_snapshot+), runs +cmd+, and ends when it exits or after +timeout_s+ (server default
  # 300). Every call answers a Capsule handle.
  #
  #   sb = kl.capsules.create(cmd: ["python3", "-c", "print(6 * 7)"], packages: ["python3"])
  #   code = sb.wait
  #   puts code, sb.logs
  class Capsules
    include Names

    # The POST /v1/capsules body; refuses a missing +cmd+ before anything is sent. Shared with
    # Netgroups#create_capsule — not public surface.
    def self.body(cmd:, image: nil, packages: nil, from_workspace: nil, from_snapshot: nil, team: nil,
                  tty: nil, stdin: nil, timeout_s: nil, network: nil, env: nil, cpu: nil,
                  memory_gb: nil, disk_gb: nil)
      unless cmd.is_a?(Array) && !cmd.empty? && cmd.all?(String)
        raise ArgumentError, "cmd is required: the program and its arguments as a non-empty list of strings"
      end

      { cmd: cmd, image: image, packages: packages, from_workspace: from_workspace,
        from_snapshot: from_snapshot, team: team, tty: tty, stdin: stdin, timeout_secs: timeout_s,
        network: network, env: env, cpu: cpu, memory_gb: memory_gb, disk_gb: disk_gb }.compact
    end

    def initialize(client)
      @c = client
    end

    # Ask for a capsule and return at once (202); it is usually still "pending". +cmd+ (required)
    # is the program then its arguments. +tty+ runs it on a pty; +stdin+ keeps input open for
    # attach. +timeout_s+ is 10..=86400. +from_workspace+ is an id, "name" or "team/name";
    # +from_snapshot+ a volume name, "name@N" or snapshot id (exclusive with it). +network+ is
    # "internet" or "none"; +cpu+ 1..=8, +memory_gb+ 1..=32. A netgroup's capsule is made with
    # Netgroups#create_capsule. Unset keywords are omitted, so the server's defaults apply.
    def create(cmd:, **options)
      Capsule.new(@c, @c.request("POST", "/v1/capsules", body: Capsules.body(cmd: cmd, **options)))
    end

    # One capsule by id (a name does not resolve).
    def get(capsule:)
      Capsule.new(@c, @c.request("GET", "/v1/capsules/#{seg(capsule)}"))
    end

    # ONE page of the caller's capsules, newest first (+limit+ 1..=200, default 50); +team+
    # scopes to that team. +list_page+ also answers the next cursor.
    def list(team: nil, limit: nil, cursor: nil)
      list_page(team: team, limit: limit, cursor: cursor).first
    end

    # [capsules, next_cursor]: a page, and the X-Next-Cursor to pass as +cursor+ for the next
    # one (nil on the last page).
    def list_page(team: nil, limit: nil, cursor: nil)
      resp = @c.__send__(:perform, "GET", "/v1/capsules", nil,
                         { team: team, limit: limit, cursor: cursor }, "application/json", 30)
      docs = resp.body.to_s.empty? ? [] : JSON.parse(resp.body)
      [(docs || []).map { |d| Capsule.new(@c, d) }, resp["X-Next-Cursor"]]
    end

    # One command in a fresh capsule: create, wait for it to exit, read the output, and
    # terminate — ALWAYS, also when anything before it raised. Answers
    # {"exit_code", "stdout", "stderr", "capsule"}: the capsule keeps one stream, so "stdout"
    # holds the output and error output together and "stderr" is "". +timeout_s+ bounds the wait
    # (TimeoutError; nil waits as long as it takes) and, when given, sizes the capsule's own
    # lifetime to cover it plus a minute. +options+ are the other keywords of +create+.
    def run(cmd:, timeout_s: nil, **options)
      options[:timeout_s] = (timeout_s.ceil + 60).clamp(10, 86_400) if timeout_s && !options.key?(:timeout_s)
      sb = create(cmd: cmd, **options)
      begin
        code = sb.wait(timeout_s: timeout_s)
        out = sb.logs
      rescue Exception # rubocop:disable Lint/RescueException -- terminate on any failure, then re-raise it
        begin
          sb.terminate
        rescue StandardError
          # never mask the failure that got us here
        end
        raise
      end
      sb.terminate
      { "exit_code" => code, "stdout" => out, "stderr" => "", "capsule" => sb.id }
    end
  end

  # A handle on one capsule: id, phase ("pending", "starting", "running", "terminated"), reason
  # once terminated, exit_code, and the whole server doc as of the last answer — +refresh+
  # re-reads it. Fields read as sb["phase"] or through the named readers.
  class Capsule
    include Names

    attr_reader :doc

    def initialize(client, doc)
      @c = client
      @doc = doc || {}
    end

    def id = @doc["id"]
    def phase = @doc["phase"]
    def reason = @doc["reason"]
    def exit_code = @doc["exit_code"]
    def message = @doc["message"]

    def [](field)
      @doc[field.to_s]
    end

    # Re-read the doc; returns self.
    def refresh
      @doc = @c.request("GET", base)
      self
    end

    # Poll (0.5 s backing off to 2 s) until running. A capsule that terminates first raises
    # CapsuleTerminated naming the reason; +timeout_s+ passing raises TimeoutError.
    def wait_running(timeout_s: 120)
      poll_until(timeout_s, "running") do
        raise CapsuleTerminated.new(id, reason, message) if phase == "terminated"
        phase == "running"
      end
    end

    # The main process's output (stdout and stderr together) as text: the live output while it
    # runs, the last 256 KiB after. +follow+ holds until the process ends. 409 while the capsule
    # has no output yet (still starting).
    def logs(follow: false)
      @c.__send__(:perform, "GET", "#{base}/logs", nil, { follow: follow ? "true" : nil },
                  "text/plain", follow ? nil : 30).body.to_s.dup.force_encoding(Encoding::UTF_8).scrub
    end

    # Not in this SDK: GET /v1/capsules/{id}/attach is a WebSocket and this client uses only
    # the standard library.
    def attach(cols: nil, rows: nil)
      raise NotImplementedError, "capsule attach is a WebSocket and is not in the Ruby SDK"
    end

    # Stop it for good (202, or 200 if already ended); the record stays until +delete+. Returns
    # self with the answered doc.
    def terminate
      @doc = @c.request("POST", "#{base}/terminate") || @doc
      self
    end

    # Block until it has ended and answer its exit code (nil when it ended some other way than
    # the command exiting; +reason+ says how). Waits in steps of at most 20 s, the most the api
    # holds one open; TimeoutError past +timeout_s+.
    def wait(timeout_s: nil)
      deadline = timeout_s && (Capsule.now + timeout_s)
      loop do
        left_ms = deadline ? ((deadline - Capsule.now) * 1000).to_i : 20_000
        raise TimeoutError, "capsule #{id} still #{phase} after #{timeout_s} s" if left_ms <= 0

        out = @c.request("POST", "#{base}/wait", body: { timeout_ms: [left_ms, 20_000].min }) || {}
        @doc = @doc.merge(out.slice("phase", "reason", "exit_code", "message"))
        return exit_code if phase == "terminated"
      end
    end

    # Delete the record (204); a capsule still running dies with it.
    def delete
      @c.request("DELETE", base)
      nil
    end

    def inspect
      "#<Kloudlite::Capsule #{id} #{phase}#{reason ? " #{reason}" : ''}>"
    end

    private

    def base
      "/v1/capsules/#{seg(id)}"
    end

    def poll_until(timeout_s, what)
      deadline = timeout_s && (Capsule.now + timeout_s)
      delay = 0.5
      loop do
        refresh
        return self if yield
        left = deadline && (deadline - Capsule.now)
        raise TimeoutError, "capsule #{id} was not #{what} within #{timeout_s}s (phase #{phase})" if left && left <= 0
        sleep(left ? [delay, left].min : delay)
        delay = [delay * 2, 2.0].min
      end
    end

    # ::Process — a bare name would be ambiguous with nothing here, but keep it explicit.
    def self.now
      ::Process.clock_gettime(::Process::CLOCK_MONOTONIC)
    end
  end

  # Pipelines, over /v1/pipelines: a JSON definition stored as numbered versions; a run executes
  # one version, each job in its own capsule. +run+, +runs+ and +get_run+ answer Run handles.
  #
  #   kl.pipelines.create(owner: "acme", definition: definition)
  #   run = kl.pipelines.run(owner: "acme", pipeline: "test", inputs: { "target" => "staging" })
  #   run.follow(job: "test") { |chunk| print chunk }
  #   run.wait   # => "success"
  class Pipelines
    include Names

    def initialize(client)
      @c = client
    end

    # Save +definition+ (its "name" is the pipeline's) as version 1. A webhook trigger's URL is
    # in the answer's "webhookUrl", this once. 409 if the name exists.
    def create(owner:, definition:)
      @c.request("POST", "/v1/pipelines/#{seg(owner)}", body: definition)
    end

    # Replace the definition: a changed one is the next version, an equal one saves nothing. To
    # roll back, send an old definition. A concurrent save is an ApiError 409 ("changed; retry").
    def update(owner:, name:, definition:)
      @c.request("PUT", "/v1/pipelines/#{seg(owner)}/#{seg(name)}", body: definition)
    end

    # +owner+'s pipelines by name: "name", "latestVersion", "updatedAtMs", "triggers".
    def list(owner:)
      @c.request("GET", "/v1/pipelines/#{seg(owner)}")
    end

    # The pipeline document of +version+ (default the latest), "definition" included.
    def get(owner:, name:, version: nil)
      @c.request("GET", "/v1/pipelines/#{seg(owner)}/#{seg(name)}", query: { version: version })
    end

    # The versions, oldest first: "version", "createdBy", "createdAtMs", "definitionSha256".
    def versions(owner:, name:)
      @c.request("GET", "/v1/pipelines/#{seg(owner)}/#{seg(name)}/versions")
    end

    # Delete the pipeline and its versions; finished runs stay. 409 while a run is queued or running.
    def delete(owner:, name:)
      @c.request("DELETE", "/v1/pipelines/#{seg(owner)}/#{seg(name)}")
      nil
    end

    # Delete one version; 409 for the latest or one a queued or running run uses.
    def delete_version(owner:, name:, version:)
      @c.request("DELETE", "/v1/pipelines/#{seg(owner)}/#{seg(name)}/versions/#{Integer(version)}")
      nil
    end

    # A new webhook secret; the old URL stops at once. {"webhookUrl"}, shown only here.
    def rotate_webhook(owner:, name:)
      @c.request("POST", "/v1/pipelines/#{seg(owner)}/#{seg(name)}/webhook/rotate")
    end

    # Start +pipeline+ by hand and answer the Run at once (202), queued. +version+ defaults to the
    # newest; +inputs+ are string values of the inputs it declares. +environment+ runs every job
    # that names none in that environment; +clone+ instead in a per-run copy of it — one or the
    # other. A version that cannot run is an ApiError 422 whose message lists every reason, and
    # nothing is recorded.
    def run(owner:, pipeline:, version: nil, inputs: nil, environment: nil, clone: nil)
      raise ArgumentError, "pass environment: or clone:, not both" if environment && clone

      body = { version: version, inputs: inputs,
               environment: clone ? { clone: clone } : environment }.compact
      Run.new(@c, @c.request("POST", "/v1/pipelines/#{seg(owner)}/#{seg(pipeline)}/runs", body: body))
    end

    # The pipeline's runs, newest first (+limit+ default 50, at most 200).
    def runs(owner:, pipeline:, limit: nil)
      docs = @c.request("GET", "/v1/pipelines/#{seg(owner)}/#{seg(pipeline)}/runs", query: { limit: limit }) || []
      docs.map { |doc| Run.new(@c, doc) }
    end

    # One run by its id ("1760400000000-0a1b2c").
    def get_run(owner:, pipeline:, run:)
      Run.new(@c, @c.request("GET", "/v1/pipelines/#{seg(owner)}/#{seg(pipeline)}/runs/#{seg(run)}"))
    end
  end

  # One pipeline run: the doc the server last answered (camelCase, as the wire spells it), plus
  # the verbs. Fields read as run["state"] or through the named readers; +state+ is queued,
  # running, success, failure or cancelled. Each of +jobs+ is a Hash with "key", "job", "matrix",
  # "needs", "state" (pending, running, success, failure, skipped, cancelled), "capsule",
  # "startedAtMs", "finishedAtMs", "exitCode", "failedStep" and "detail"; +logs+ and +follow+
  # name one by its index or its "key".
  class Run
    include Names

    TERMINAL = %w[success failure cancelled].freeze

    attr_reader :doc

    def initialize(client, doc)
      @c = client
      @doc = doc || {}
    end

    def id = @doc["id"]
    def number = @doc["number"]
    def pipeline = @doc["pipeline"]
    def owner = @doc["owner"]
    def pipeline_version = @doc["pipelineVersion"]
    def definition_sha256 = @doc["definitionSha256"]
    def event = @doc["event"]
    def inputs = @doc["inputs"] || {}
    def environment = @doc["environment"]
    def requested_by = @doc["requestedBy"]
    def requested_at_ms = @doc["requestedAtMs"]
    def state = @doc["state"]
    def cancel_requested? = @doc["cancelRequested"] == true
    def started_at_ms = @doc["startedAtMs"]
    def finished_at_ms = @doc["finishedAtMs"]
    def detail = @doc["detail"]
    def jobs = @doc["jobs"] || []

    def [](field)
      @doc[field.to_s]
    end

    # Re-read the doc; returns self.
    def refresh
      @doc = @c.request("GET", base)
      self
    end

    # Ask it to stop: a queued run is cancelled at once, a running one once its worker has ended
    # its capsules — +wait+ sees it reach cancelled. Returns self with the answered doc.
    def cancel
      @doc = @c.request("POST", "#{base}/cancel") || @doc
      self
    end

    # Poll every +poll_s+ until the run has ended and answer its final state; +timeout_s+ nil
    # waits as long as it takes, else TimeoutError once it passes.
    def wait(timeout_s: nil, poll_s: 5)
      deadline = timeout_s && (Run.now + timeout_s)
      until TERMINAL.include?(state)
        refresh
        break if TERMINAL.include?(state)

        left = deadline && (deadline - Run.now)
        raise TimeoutError, "run #{id} still #{state} after #{timeout_s}s" if left && left <= 0

        sleep(left ? [poll_s, left].min : poll_s)
      end
      state
    end

    # The job's whole log so far (combined stdout and stderr), every page of it. +job+ is its
    # index in +jobs+ or its "key" ("test (postgres16)").
    def logs(job:)
      index = job_index(job)
      offset = 0
      text = +""
      loop do
        page = log_page(index, offset)
        text << page["data"].to_s
        nxt = page["next"].to_i
        return text if page["complete"] || nxt <= offset

        offset = nxt
      end
    end

    # Yield the job's log in chunks as it is written — from the first byte, polling every
    # +poll_s+ while nothing new has landed — until the job has ended and every byte was
    # yielded. No block answers an Enumerator.
    def follow(job:, poll_s: 5)
      return enum_for(:follow, job: job, poll_s: poll_s) unless block_given?

      index = job_index(job)
      offset = 0
      loop do
        page = log_page(index, offset)
        data = page["data"].to_s
        yield data unless data.empty?
        return self if page["complete"]

        nxt = page["next"].to_i
        sleep(poll_s) if nxt <= offset
        offset = [offset, nxt].max
      end
    end

    def inspect
      "#<Kloudlite::Run #{owner}/#{pipeline}##{number} #{state}>"
    end

    def self.now
      ::Process.clock_gettime(::Process::CLOCK_MONOTONIC)
    end

    private

    def base
      "/v1/pipelines/#{seg(owner)}/#{seg(pipeline)}/runs/#{seg(id)}"
    end

    # {"data", "next", "complete", "state"}: at most a page of the log from byte +offset+.
    def log_page(index, offset)
      @c.request("GET", "#{base}/jobs/#{index}/logs", query: { offset: offset })
    end

    def job_index(job)
      keys = jobs.map { |j| j["key"] }
      if job.is_a?(Integer)
        raise ArgumentError, "run #{id} has #{keys.size} jobs, no job #{job}" unless job >= 0 && job < keys.size

        return job
      end
      keys.index(job.to_s) or raise ArgumentError, "run #{id} has no job #{job.inspect}; its jobs are #{keys.inspect}"
    end
  end
end
