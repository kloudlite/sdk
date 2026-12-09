"""Kloudlite SDK for Python — stdlib only. Needs Python 3.9 or later.

Auth is a Bearer token (a CLI token). Every module hangs off the one client::

    from kloudlite import Kloudlite

    kl = Kloudlite()   # the login of `kode`; see "Discovery" below
    workspaces = kl.workspaces.list()

Discovery: the API origin and the token each come from the first source that has one:
1. the arguments ``base_url=`` / ``token=``; 2. the environment ``KODE_URL`` / ``KODE_TOKEN``
(``KLOUDLITE_URL`` / ``KLOUDLITE_TOKEN`` still work); 3. ``api`` / ``token`` in the ``kode`` login,
``config.json`` in ``KODE_CONFIG_DIR`` (``KLOUDLITE_CONFIG_DIR`` still works), else
``$XDG_CONFIG_HOME/kode``, else ``~/.config/kode``. ``/v1`` is added to the origin. With no token, or
an expired login, the constructor raises ``RuntimeError`` carrying the sentence
``no Kode login: pass token=, set KODE_TOKEN, or run kode login``.

Every public call takes its inputs BY NAME (keyword-only), so no caller ever has to remember
argument order.
"""

from __future__ import annotations

import sys

if sys.version_info < (3, 9):  # asyncio.to_thread; annotations stay lazy, so this runs first
    raise ImportError("kloudlite.py needs Python 3.9 or later, found %d.%d" % sys.version_info[:2])

import asyncio
import base64
import contextlib
import datetime
import functools
import json
import math
import os
import shutil
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

__all__ = ["Kloudlite", "ApiError", "CapsuleTerminated", "ERROR_HINTS"]

VERSION = "0.9.0"
USER_AGENT = f"kloudlite-sdk-python/{VERSION}"
NO_LOGIN = "no Kode login: pass token=, set KODE_TOKEN, or run kode login"
EXPIRED = "the Kode login has expired: run kode login"
# The CLI moved its api here; a saved login against the old host is read as the new one (kode config.rs MOVED).
MOVED_API = {"https://dev.kloudlite.io": "https://dev.kodespace.io"}
FILES_PUT_MAX = 64 * 1024 * 1024  # one PUT body at most; a larger file goes up in chunks
FILES_CHUNK = 16 * 1024 * 1024


# What to do about each error code, when the server sends no ``hint`` of its own.
ERROR_HINTS = {
    "STOPPED": "start the box, then repeat the action; nothing starts one implicitly",
    "RUNNING_LIMIT": "stop another running box first, or create this one with running=False",
    "NO_CAPACITY": "no capacity right now; retry in a little while",
    "QUEUE_FULL": "the box has 16 actions waiting; wait for some to finish, then retry",
    "HUMAN_IN_CONTROL": "a person holds control; wait until they hand back, then retry (read-only actions still run)",
    "NOT_CONTROLLER": "another agent controls this box; ask its owner to hand it off (handoff), or open a view door",
    "VIEW_ONLY": "a view door cannot write; open a control door",
    "BAD_INPUT": "check the input against the action's schema (describe, or kinds)",
    "NO_SUCH_ACTION": "list the kind's actions with describe or kinds",
    "ACTION_TIMEOUT": "the action ran past its timeout; split the work into smaller actions",
    "ENGINE_RESTARTED": "the engine died and was restarted with the scene replayed; retry the action",
    "TOO_LARGE": "ask for less: read with offset and length, or write a smaller file",
    "BAD_PATH": "use a relative path under files/ with one of the kind's extensions, no .. and no symlink out",
    "ENGINE_ERROR": "the engine refused the input; fix it from the message (nothing was journaled)",
    "JOURNAL_FULL": "the engine journal is full: tx reset, then rebuild the scene from a script in files/",
    "ENGINE_MISMATCH": "the box's engine would not start or lacks a tool; upgrade the box",
    "KIND_MISMATCH": "the box's disk was made for another kind version; upgrade the box",
    "AMBIGUOUS": "add nth (0-based) or exact=True, or use a ref from a snapshot",
    "DIALOG_OPEN": "answer it with dialog (accept True or False, prompt_text for a prompt), then retry",
    "HUMAN_NEEDED": "call ask_human with a reason and wait until the person hands back; never try to solve or get around it",
}


class ApiError(Exception):
    """A non-2xx answer. ``status`` is the HTTP code, ``message`` the server's text; ``code`` and
    ``hint`` are set when the server answered ``{code, message, hint?}`` (the hint falls back to
    ``ERROR_HINTS``)."""

    def __init__(self, status: int, message: str, code: str | None = None, hint: str | None = None):
        super().__init__(f"{status}: {message}" + (f" [{code}]" if code else ""))
        self.status = status
        self.message = message
        self.code = code
        self.hint = hint


def _config_dir() -> str:
    """The CLI's rule (``bins/kode/src/config.rs``): ``KODE_CONFIG_DIR``, else ``$XDG_CONFIG_HOME/kode``, else ``~/.config/kode``."""
    env = os.environ
    d = env.get("KODE_CONFIG_DIR") or env.get("KLOUDLITE_CONFIG_DIR")
    if d:
        return d
    if env.get("XDG_CONFIG_HOME"):
        return os.path.join(env["XDG_CONFIG_HOME"], "kode")
    return os.path.join(os.path.expanduser("~"), ".config", "kode")


def _login() -> dict:
    """``config.json`` of the ``kode`` login; {} when it is absent or unreadable. An expired login raises."""
    try:
        with open(os.path.join(_config_dir(), "config.json")) as f:
            doc = json.load(f)
    except (OSError, ValueError):
        return {}
    if not isinstance(doc, dict):
        return {}
    exp = doc.get("expires_at")
    if doc.get("token") and isinstance(exp, str) and exp:
        try:
            if datetime.datetime.fromisoformat(exp.replace("Z", "+00:00")) <= datetime.datetime.now(datetime.timezone.utc):
                raise RuntimeError(EXPIRED)
        except ValueError:
            pass
    doc["api"] = MOVED_API.get(str(doc.get("api", "")).rstrip("/"), doc.get("api"))
    return doc


class Kloudlite:
    def __init__(self, *, base_url: str | None = None, token: str | None = None,
                 timeout: float = 30.0):
        env, cfg = os.environ, None
        base_url = base_url or env.get("KODE_URL") or env.get("KLOUDLITE_URL")
        token = token or env.get("KODE_TOKEN") or env.get("KLOUDLITE_TOKEN")
        if not base_url or not token:
            cfg = _login()
            base_url = base_url or cfg.get("api")
            token = token or cfg.get("token")
        if not token:
            raise RuntimeError(NO_LOGIN)
        if not base_url:
            raise RuntimeError("no Kode API URL: pass base_url=, set KODE_URL, or run kode login")
        base_url = base_url.rstrip("/")
        self.base_url = base_url[:-3] if base_url.endswith("/v1") else base_url  # paths carry /v1
        self._token = token
        self._timeout = timeout
        self.workspaces = Workspaces(self)
        self.environments = Environments(self)
        self.netgroups = Netgroups(self)
        self.volumes = Volumes(self)
        self.secrets = Secrets(self)
        self.connectors = Connectors(self)
        self.capsules = Capsules(self)
        self.pipelines = Pipelines(self)
        self.boxes = Boxes(self)
        self.mcp_servers = McpServers(self)
        self.browser_sandboxes = BrowserSandboxes(self)
        self.tool_boxes = ToolBoxes(self)

    def quota(self, *, owner: str | None = None):
        """The ceiling and what is against it; ``owner`` defaults to the caller's own."""
        return self.request("GET", "/v1/quota", query={"owner": owner})

    # ── request core ──────────────────────────────────────────────────────

    def request(self, method: str, path: str, *, body=None, query: dict | None = None):
        """One HTTP round trip. Returns parsed JSON (or None on an empty body);
        raises :class:`ApiError` on any non-2xx status."""
        return self._request(method, path, body, query)[0]

    def _request(self, method: str, path: str, body=None, query: dict | None = None,
                 *, text: bool = False, timeout="default"):
        """(decoded body, response headers). ``text`` returns the body as a str, not JSON."""
        req = self._prepare(self.base_url, method, path, body, query,
                            "text/plain" if text else "application/json")
        try:
            with urllib.request.urlopen(req, timeout=self._timeout if timeout == "default" else timeout) as resp:
                raw, headers = resp.read(), resp.headers
        except urllib.error.HTTPError as e:
            raise _api_error(e.code, e.read()) from None
        if text:
            return raw.decode(errors="replace"), headers
        return (json.loads(raw) if raw else None), headers

    def _prepare(self, base: str, method: str, path: str, body, query: dict | None, accept: str):
        url = base + path
        if query:
            q = {k: v for k, v in query.items() if v is not None}
            if q:
                url += "?" + urllib.parse.urlencode(q)
        data = None
        headers = {"User-Agent": USER_AGENT, "Accept": accept}
        if self._token:
            headers["Authorization"] = f"Bearer {self._token}"
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        return urllib.request.Request(url, data=data, headers=headers, method=method)


def _seg(s: str) -> str:
    return urllib.parse.quote(str(s), safe="")


def _drop(d: dict) -> dict:
    """The body without its ``None`` values: an unset input is the server's default."""
    return {k: v for k, v in d.items() if v is not None}


def _snapshot_body(message, volume, description, labels, tag, ttl_secs, never) -> dict:
    """The body of a workspace or environment push."""
    return _drop({"message": message, "volume": volume, "description": description,
                  "labels": labels, "tag": tag, "ttl_secs": ttl_secs, "never": never})


class Workspaces:
    """Btrfs-backed dev workspaces, over ``/v1/workspaces``. A workspace is named like an
    environment — ``"name"`` for the caller's own, ``"team/name"`` for one in a team — or by its
    id; pushes cut snapshots, kept on the workspace's VOLUME — see :class:`Volumes` for history,
    restore targets and deletion."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def create(self, *, workspace: str, quota_gb: int, image: str | None = None,
               packages: list | None = None, ttl_secs: int | None = None,
               env: dict | None = None):
        """``workspace`` is ``"name"`` or ``"team/name"``. ``env`` maps variable names to literal
        values or ``"${{ secrets.NAME }}"`` references to the owner's secrets. ``ttl_secs``
        (600..=2592000) deletes it after that long unused; absent, never. ``packages`` are
        nixpkgs attributes, optionally pinned (``attr@version``). 202."""
        team, name = _owned(workspace)
        return self._c.request("POST", "/v1/workspaces", body=_drop({
            "name": name, "quota_gb": quota_gb, "team": team, "image": image,
            "packages": packages, "ttl_secs": ttl_secs, "env": env}))

    def list(self, *, team: str | None = None):
        """The caller's workspaces; ``team`` scopes to their workspaces in that team."""
        return self._c.request("GET", "/v1/workspaces", query={"team": team})

    def get(self, *, workspace: str):
        return self._at("GET", workspace)

    def delete(self, *, workspace: str):
        """Runs the worktree finalizer: the volume survives while a pushed snapshot references it."""
        return self._at("DELETE", workspace)

    def start(self, *, workspace: str):
        return self._at("POST", workspace, "/start")

    def stop(self, *, workspace: str):
        """A stop cuts a sync point and tears the workspace down — seconds, never waiting on a replica."""
        return self._at("POST", workspace, "/stop")

    def restart(self, *, workspace: str):
        """Restart a running workspace so it gets the current env (202); 409 when not running."""
        return self._at("POST", workspace, "/restart")

    def take_snapshot(self, *, workspace: str, message: str | None = None, volume: str | None = None,
                      description: str | None = None, labels: list | None = None,
                      tag: str | None = None, ttl_secs: int | None = None,
                      never: bool | None = None):
        """Push a SNAPSHOT of the working copy — the one durable, restorable state, a storage
        commit of the volume (202). ``volume`` names the volume and is required on its first push;
        ``ttl_secs`` (3600..=31536000) or ``never=True`` set its expiry. ``description`` and
        ``labels`` describe the volume (a given one replaces the stored one). ``tag`` puts that
        tag on the new snapshot, moving it from wherever it was; without it the snapshot is
        untagged (a volume's first is tagged ``base``). The answer carries ``tag``. ``push`` is the
        old name."""
        return self._at("POST", workspace, "/snapshots", body=_snapshot_body(
            message, volume, description, labels, tag, ttl_secs, never))

    push = take_snapshot

    def clone(self, *, workspace: str, to: str, task: str | None = None):
        """A new workspace ``to`` from this one's state, cut at the moment of the request; the
        answer's ``based_on`` names exactly what it grafted onto."""
        return self._at("POST", workspace, "/clone", body={"name": to, "task": task})

    def restore(self, *, snapshot: str, to: str, team: str | None = None, image: str | None = None,
                packages: list | None = None, quota_gb: int | None = None):
        """A new workspace ``to`` grafted onto a PUSHED ``snapshot`` (a volume name — its snapshot
        tagged ``base``, else its newest — ``name@N``, ``name@<tag>`` or a snapshot id)
        — also one whose workspace is long gone. ``team`` (or ``to="team/name"``)
        is required for a team's volume. Absent overrides mean "whatever the snapshot froze"."""
        owner, name = _owned(to)
        return self._c.request("POST", "/v1/workspaces/restore", body=_drop({
            "name": name, "snapshot_id": snapshot, "team": team or owner,
            "image": image, "packages": packages, "quota_gb": quota_gb}))

    def set_packages(self, *, workspace: str, packages: list):
        """Replace the package list; pinned entries are locked before anything is written."""
        return self._at("PATCH", workspace, body={"packages": packages})

    def set_ttl(self, *, workspace: str, ttl_secs: int | None):
        """Seconds unused before the workspace is deleted (600..=2592000); ``None`` clears it. Not
        for a capsule or a bench."""
        return self._at("PUT", workspace, "/ttl", body={"ttl_secs": ttl_secs})

    def set_env(self, *, workspace: str, env: dict, restart_on_env_change: bool | None = None):
        """Replace the whole env: literals or ``"${{ secrets.NAME }}"`` references. Takes effect on the
        next start; a running workspace is only marked ``restart_required`` unless
        ``restart_on_env_change=True``."""
        return self._at("PUT", workspace, "/env", body=_drop(
            {"env": env, "restartOnEnvChange": restart_on_env_change}))

    def update_packages(self, *, workspace: str):
        """Re-resolve every pinned package — the only call that moves existing locks."""
        return self._at("POST", workspace, "/packages/update")

    def tools(self, *, workspace: str):
        """The workspace's tool-server address and token — answered to the owner alone."""
        return self._at("GET", workspace, "/tools")

    def ide(self, *, workspace: str) -> "Ide":
        """An :class:`Ide` bound to this workspace's tool server. The address is a private IP:
        reachable from inside Kloudlite (a bench); from a laptop, tunnel with
        ``kl-connect ws ide`` and use ``Ide(url="http://127.0.0.1:7788", token=…)`` instead."""
        doc = self.tools(workspace=workspace)
        return Ide(url=f"http://{doc['address']}", token=doc.get("token"))

    def _at(self, method: str, workspace: str, tail: str = "", body=None):
        team, name = _owned(workspace)
        return self._c.request(method, f"/v1/workspaces/{_seg(name)}{tail}", body=body,
                               query={"owner": team})


class Ide:
    """A workspace's tool server (``kl ide serve``): the full tool set over plain HTTP —
    ``GET /tools`` lists every tool with its schema, ``POST /tools/{name}`` runs one. The typed
    methods below cover them all; :meth:`call` takes anything the listing names. ``None``
    arguments are dropped, so every optional means "the tool's own default"."""

    def __init__(self, *, url: str, token: str | None = None, timeout: float = 630.0):
        self.url = url.rstrip("/")
        self._token = token
        self._timeout = timeout

    def list(self):
        """Every tool, with its JSON schema — the authority on arguments."""
        return self._http("GET", "/tools")

    def call(self, *, tool: str, **args):
        """Run ``tool``; every other keyword is that tool's own argument."""
        return self._http("POST", f"/tools/{_seg(tool)}", {k: v for k, v in args.items() if v is not None})

    # ── files ─────────────────────────────────────────────────────────────
    def read(self, *, path: str | None = None, paths: list | None = None,
             offset: int | None = None, limit: int | None = None):
        return self.call(tool="read", path=path, paths=paths, offset=offset, limit=limit)

    def write(self, *, path: str, content: str):
        return self.call(tool="write", path=path, content=content)

    def edit(self, *, path: str | None = None, edits: list | None = None, files: list | None = None):
        """One file as ``path=, edits=``, several as ``files=[{path, edits}]``; each edit is
        ``{"old", "new", "replace_all"?}`` and the whole call is atomic."""
        return self.call(tool="edit", path=path, edits=edits, files=files)

    def patch(self, *, diff: str, cwd: str | None = None):
        return self.call(tool="patch", diff=diff, cwd=cwd)

    def glob(self, *, pattern: str, cwd: str | None = None):
        return self.call(tool="glob", pattern=pattern, cwd=cwd)

    def grep(self, *, pattern: str, cwd: str | None = None, glob: str | None = None,
             mode: str | None = None, context: int | None = None,
             ignore_case: bool | None = None, max: int | None = None):
        return self.call(tool="grep", pattern=pattern, cwd=cwd, glob=glob, mode=mode,
                         context=context, ignore_case=ignore_case, max=max)

    # ── commands and processes ────────────────────────────────────────────
    def exec(self, *, cmd, cwd: str | None = None, env: dict | None = None,
             timeout_ms: int | None = None, head: int | None = None, tail: int | None = None,
             quiet: bool | None = None, background: bool | None = None,
             detach: bool | None = None):
        """``cmd`` is a shell string or an argv list. ``background=True`` answers ``{id}`` and the
        command becomes a process for the ``process_*`` calls (pass that id as ``process``).
        ``detach`` is the old name of ``background`` and is sent as it."""
        return self.call(tool="exec", cmd=cmd, cwd=cwd, env=env, timeout_ms=timeout_ms,
                         head=head, tail=tail, quiet=quiet,
                         background=background if background is not None else detach)

    def process_list(self):
        return self.call(tool="process_list")

    def process_output(self, *, process: str, since: int | None = None, since_err: int | None = None):
        return self.call(tool="process_output", id=process, since=since, since_err=since_err)

    def process_write(self, *, process: str, data: str):
        return self.call(tool="process_write", id=process, data=data)

    def process_kill(self, *, process: str, signal: str | None = None):
        return self.call(tool="process_kill", id=process, signal=signal)

    # ── watches ───────────────────────────────────────────────────────────
    def watch(self, *, paths: list | None = None, cmd=None, pattern: str | None = None,
              once: bool | None = None):
        return self.call(tool="watch", paths=paths, cmd=cmd, pattern=pattern, once=once)

    def watch_poll(self, *, watch: str, since: int | None = None):
        return self.call(tool="watch_poll", id=watch, since=since)

    def watch_stop(self, *, watch: str):
        return self.call(tool="watch_stop", id=watch)

    # ── containers (the hidden per-owner builder) ─────────────────────────
    def container_build(self, *, tags: list, context: str | None = None, file: str | None = None,
                        build_args: list | None = None, platform: str | None = None,
                        no_cache: bool | None = None, timeout_ms: int | None = None,
                        head: int | None = None, tail: int | None = None):
        return self.call(tool="container_build", tags=tags, context=context, file=file,
                         build_args=build_args, platform=platform, no_cache=no_cache,
                         timeout_ms=timeout_ms, head=head, tail=tail)

    def container_push(self, *, src: str, dst: list):
        return self.call(tool="container_push", src=src, dst=dst)

    def _http(self, method: str, path: str, body=None):
        headers = {"User-Agent": USER_AGENT, "Accept": "application/json"}
        if self._token:
            headers["Authorization"] = f"Bearer {self._token}"
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(self.url + path, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self._timeout) as resp:
                raw = resp.read()
        except urllib.error.HTTPError as e:
            raise _api_error(e.code, e.read()) from None
        return json.loads(raw) if raw else None


class Environments:
    """Multi-service environments, over ``/v1/environments``: a set of containers sharing one
    disk. An environment is named by ONE string — ``"name"`` for the caller's own, ``"team/name"``
    for a team's — or by its id (``env-…``). Each service is a dict: ``name`` and ``image``, plus
    optional ``ports``, ``env``, ``command`` and ``mounts`` (``[{"folder", "path"}]``, a folder of
    the environment's disk)."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def create(self, *, environment: str, services: list | None = None,
               quota_gb: int | None = None, snapshot: str | None = None,
               ttl_secs: int | None = None):
        """``snapshot`` grows it from a pushed snapshot — also one of a deleted environment —
        and then ``services`` default to the ones that snapshot froze. ``ttl_secs``
        (600..=2592000) deletes it after that long unused; absent, never."""
        owner, name = _owned(environment)
        return self._c.request("POST", "/v1/environments", body=_drop({
            "name": name, "owner": owner, "services": _services(services) if services else None,
            "quota_gb": quota_gb, "snapshot_id": snapshot, "ttl_secs": ttl_secs}))

    def list(self, *, owner: str | None = None):
        """The caller's environments and their teams'; ``owner`` narrows to one handle or team."""
        return self._c.request("GET", "/v1/environments", query={"owner": owner})

    def get(self, *, environment: str):
        return self._at("GET", environment)

    def set_services(self, *, environment: str, services: list,
                     restart_on_env_change: bool | None = None):
        """Replace the WHOLE service list. A removed service keeps its folders on the disk, so
        adding it back finds its data. A changed ``env`` only marks a running service
        ``restartRequired`` unless ``restart_on_env_change=True``."""
        return self._at("PATCH", environment, body=_drop(
            {"services": _services(services), "restartOnEnvChange": restart_on_env_change}))

    def start(self, *, environment: str):
        return self._at("POST", environment, "/start")

    def stop(self, *, environment: str):
        return self._at("POST", environment, "/stop")

    def restart(self, *, environment: str, service: str):
        """Restart one service so it gets the current env (202); 409 when the environment is not running."""
        return self._at("POST", environment, f"/services/{_seg(service)}/restart")

    def set_ttl(self, *, environment: str, ttl_secs: int | None):
        """Seconds the environment may sit unused before it is deleted (600..=2592000); None clears."""
        return self._at("PUT", environment, "/ttl", body={"ttl_secs": ttl_secs})

    def delete(self, *, environment: str):
        """The volume survives while a pushed snapshot references it."""
        return self._at("DELETE", environment)

    def take_snapshot(self, *, environment: str, message: str | None = None,
                      volume: str | None = None, description: str | None = None,
                      labels: list | None = None, tag: str | None = None,
                      ttl_secs: int | None = None, never: bool | None = None):
        """Push a SNAPSHOT of every service's data and the service list, a storage commit (202).
        ``volume`` names the volume and is required on its first push; ``description``,
        ``labels`` and ``tag`` are as in :meth:`Workspaces.take_snapshot`. ``push`` is the old
        name."""
        return self._at("POST", environment, "/snapshots", body=_snapshot_body(
            message, volume, description, labels, tag, ttl_secs, never))

    push = take_snapshot

    def clone(self, *, environment: str, to: str, snapshot: str | None = None,
              services: list | None = None, quota_gb: int | None = None,
              ttl_secs: int | None = None):
        """A new environment ``to`` (``"name"``; ``"team/name"`` only with ``snapshot``): a copy of
        the live disk, or with ``snapshot`` of one of this environment's snapshots. ``services``
        and ``quota_gb`` apply only with ``snapshot``."""
        owner, name = _owned(to)
        return self._at("POST", environment, "/clone", body=_drop({
            "name": name, "owner": owner, "snapshot_id": snapshot,
            "services": _services(services) if services else None, "quota_gb": quota_gb,
            "ttl_secs": ttl_secs}))

    def restore(self, *, environment: str, snapshot: str, discard: list | None = None):
        """Put THIS environment back to one of its own snapshots, services and data (202). A
        persistent service the snapshot lacks is a 409 naming it; list it in ``discard`` to
        accept losing its data."""
        return self._at("POST", environment, "/restore",
                        body=_drop({"snapshot_id": snapshot, "discard": discard}))

    def _at(self, method: str, environment: str, tail: str = "", body=None):
        owner, name = _owned(environment)
        return self._c.request(method, f"/v1/environments/{_seg(name)}{tail}", body=body,
                               query={"owner": owner})


def _owned(s: str) -> tuple[str | None, str]:
    """``"name"`` → (None, name); ``"team/name"`` → (team, name)."""
    owner, sep, name = s.rpartition("/")
    if sep and (not owner or not name or "/" in owner):
        raise ValueError(f"expected name or team/name, got {s!r}")
    return (owner or None), name


def _services(services: list | None) -> list:
    """The server requires every field; fill the ones a caller leaves out."""
    return [{"command": [], "env": {}, "mounts": [], "ports": [], **sv} for sv in services or []]


class Netgroups:
    """Netgroups, over ``/v1/netgroups``: some of YOUR workspaces in one team, joined to one
    environment, with one idle clock. Many people's netgroups connect to the same environment
    and collaborate through it; an intercept a netgroup takes is environment-wide, and the
    netgroup owns it — only it can release it, and a member leaving or the netgroup ending
    releases it.

    A netgroup is named like an environment — ``"name"`` (personal) or ``"team/name"`` — or by
    its id; a workspace by its id, name or ``"team/name"``, sent verbatim."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def create(self, *, netgroup: str, environment: str | None = None, ttl_secs: int | None = None,
               idle_secs: int | None = None):
        """``environment``, when given, must be the netgroup's team's: an id, a name or
        ``"team/name"``; without one it connects to nothing until ``connect``. ``ttl_secs``
        (600..=2592000) deletes it after that long unused; ``idle_secs`` (60..=1800) idle-stops
        its members after that long unused, in place of the region's window."""
        team, name = _owned(netgroup)
        return self._c.request("POST", "/v1/netgroups", body=_drop({
            "name": name, "team": team, "environment": environment, "ttl_secs": ttl_secs,
            "idle_secs": idle_secs}))

    def set_ttl(self, *, netgroup: str, ttl_secs: int | None):
        """Seconds unused before the netgroup is deleted (600..=2592000); ``None`` clears it."""
        return self._at("PUT", netgroup, "/ttl", body={"ttl_secs": ttl_secs})

    def set_idle(self, *, netgroup: str, secs: int | None):
        """Seconds unused before its members idle-stop (60..=1800); ``None`` follows the region's
        window again."""
        return self._at("PUT", netgroup, "/idle", body={"idle_secs": secs})

    def list(self, *, team: str | None = None):
        return self._c.request("GET", "/v1/netgroups", query={"team": team})

    def get(self, *, netgroup: str):
        """The netgroup with its ``workspaces`` and the ``intercepts`` it holds."""
        return self._at("GET", netgroup)

    def delete(self, *, netgroup: str):
        """Releases its intercepts, deletes the workspaces made in it and lets the joined ones go."""
        return self._at("DELETE", netgroup)

    def connect(self, *, netgroup: str, environment: str | None):
        """Sets, switches or (``None``) clears the netgroup's environment. Its intercepts in the
        old environment are released first."""
        return self._at("PUT", netgroup, "/environment", body={"environment": environment})

    def stop(self, *, netgroup: str):
        """Stop every workspace in the netgroup (202, ``{"stopped": [ids]}``)."""
        return self._at("POST", netgroup, "/stop")

    def start(self, *, netgroup: str):
        """Start the netgroup's environment and every workspace in it."""
        return self._at("POST", netgroup, "/start")

    def create_workspace(self, *, netgroup: str, workspace: str, image: str | None = None,
                         packages: list | None = None, ttl_secs: int | None = None,
                         env: dict | None = None, cpu: int | None = None,
                         memory_gb: int | None = None):
        """Create a workspace ``workspace`` (a bare name) in the netgroup, in its team (201); it
        is deleted with the netgroup. ``cpu`` (1..=8) and ``memory_gb`` (1..=32) size it."""
        return self._at("POST", netgroup, "/workspaces", body=_drop({
            "name": workspace, "image": image, "packages": packages, "ttl_secs": ttl_secs,
            "env": env, "cpu": cpu, "memory_gb": memory_gb}))

    def join(self, *, netgroup: str, workspace: str):
        """A standalone workspace of yours (a device one too) joins the netgroup: it follows its
        idle clock and reaches its environment."""
        return self._at("POST", netgroup, "/workspaces", body={"workspace": workspace})

    def leave(self, *, netgroup: str, workspace: str, delete: bool = False):
        """The workspace leaves and is standalone again, its intercepts released; ``delete``
        deletes it instead (a capsule, or a workspace made in the netgroup)."""
        team, name = _owned(netgroup)
        return self._c.request("DELETE", f"/v1/netgroups/{_seg(name)}/workspaces/{_seg(workspace)}",
                               query={"owner": team, "delete": "true" if delete else None})

    def create_capsule(self, *, netgroup: str, cmd: list, **options) -> "Capsule":
        """Create a capsule in the netgroup (202), in its team and reaching its environment.
        Same inputs as :meth:`Capsules.create` (``team`` must be the netgroup's)."""
        doc = self._at("POST", netgroup, "/capsules", body=_capsule_body(cmd=cmd, **options))
        return Capsule(self._c, doc)

    def intercept(self, *, netgroup: str, service: str, workspace: str, ports: dict | None = None):
        """Send everything that calls ``service`` in the environment to ``workspace`` (a member),
        ``ports`` mapping each service port to the workspace port that answers it
        (``{8080: 3000}``); an unmapped port answers on the same number."""
        return self._at("POST", netgroup, "/intercepts", body={
            "service": service, "workspace": workspace,
            "ports": [{"service": int(k), "workspace": int(v)} for k, v in (ports or {}).items()],
        })

    def release(self, *, netgroup: str, service: str):
        return self._at("DELETE", netgroup, f"/intercepts/{_seg(service)}")

    def _at(self, method: str, netgroup: str, tail: str = "", body=None):
        team, name = _owned(netgroup)
        return self._c.request(method, f"/v1/netgroups/{_seg(name)}{tail}", body=body,
                               query={"owner": team})


class Secrets:
    """An owner's named secrets, over ``/v1/secrets``. A value goes in and never comes back:
    ``list`` returns names with who and when. Reference one from a workspace env as
    ``"${{ secrets.NAME }}"``."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def set(self, *, owner: str, name: str, value: str, scope: str = "mine") -> None:
        """Store ``name``. ``scope`` ``"mine"`` (default) is your own secret in the team ``owner``
        (``PUT /v1/secrets/{owner}/mine/{name}``; for your own handle, your personal one);
        ``"team"`` is the team's shared secret and needs an admin."""
        self._c.request("PUT", self._path(owner, scope, name), body={"value": value})

    def list(self, *, owner: str, scope: str = "mine"):
        """Names with ``updated_at`` and ``updated_by``, never values."""
        return self._c.request("GET", self._path(owner, scope))

    def delete(self, *, owner: str, name: str, scope: str = "mine") -> None:
        """409 while a workspace or environment still references it; the body names them."""
        self._c.request("DELETE", self._path(owner, scope, name))

    @staticmethod
    def _path(owner: str, scope: str, name: str | None = None) -> str:
        if scope not in ("mine", "team"):
            raise ValueError(f"scope is 'mine' or 'team', got {scope!r}")
        p = f"/v1/secrets/{_seg(owner)}" + ("/mine" if scope == "mine" else "")
        return p + (f"/{_seg(name)}" if name is not None else "")


class Connectors:
    """The provider accounts linked to an owner, over ``/v1/connectors``."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def list(self, *, owner: str | None = None):
        """Connectors by name; ``owner`` is a handle or team slug, default your own."""
        return self._c.request("GET", "/v1/connectors", query={"owner": owner})

    def delete(self, *, name: str) -> None:
        """Remove a connector (204); a team's needs an admin."""
        self._c.request("DELETE", f"/v1/connectors/{_seg(name)}")


class Volumes:
    """The btrfs volumes behind workspaces and environments: their snapshots, restore targets,
    and the two deletes — over ``/v1/volumes``."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def list(self, *, kind: str | None = None, owner: str | None = None, label: str | None = None):
        """``kind`` is ``workspace`` or ``environment``; ``owner`` a handle or team slug; ``label``
        keeps the volumes that carry it."""
        return self._c.request("GET", "/v1/volumes",
                               query={"kind": kind, "owner": owner, "label": label})

    def get_by_id(self, *, volume: str):
        """A volume by its id, named or not: its disks and its snapshots, newest first."""
        return self._c.request("GET", f"/v1/volumes/{_seg(volume)}")

    def delete_snapshot(self, *, volume: str, snapshot: str):
        """Refused (409) for a sync point or a running worktree's base; deleting a detached
        volume's last snapshot deletes the volume."""
        return self._c.request("DELETE", f"/v1/volumes/{_seg(volume)}/snapshots/{_seg(snapshot)}")

    def delete_by_id(self, *, volume: str):
        """Takes a DETACHED volume with all its snapshots; refused while a working copy remains."""
        return self._c.request("DELETE", f"/v1/volumes/{_seg(volume)}")

    def get(self, *, owner: str, name: str):
        """One named volume; ``owner`` is your handle or a team slug. It carries ``description``,
        ``labels`` and ``tags`` (each tag with the number of the snapshot it is on)."""
        return self._c.request("GET", self._named(owner, name))

    def describe(self, *, owner: str, name: str, description: str | None = None,
                 labels: list | None = None):
        """Set or clear the description and the labels; ``None`` leaves a field as it is, ``""``
        removes the description and ``[]`` the labels. Answers the volume."""
        return self._c.request("PATCH", self._named(owner, name),
                               body=_drop({"description": description, "labels": labels}))

    def set_tag(self, *, owner: str, name: str, tag: str, version: int | None = None,
                snapshot: str | None = None):
        """Put ``tag`` on a snapshot, or move it there: give ``version`` (the snapshot number) or
        ``snapshot`` (a snapshot id), not both. Answers the volume."""
        return self._c.request("PUT", self._named(owner, name, f"/tags/{_seg(tag)}"),
                               body=_drop({"version": version, "snapshot": snapshot}))

    def delete_tag(self, *, owner: str, name: str, tag: str):
        """Remove a tag (204); its snapshot stays."""
        return self._c.request("DELETE", self._named(owner, name, f"/tags/{_seg(tag)}"))

    def versions(self, *, owner: str, name: str):
        """The storage commits of a named volume, newest first; each row carries the
        ``tags`` on it."""
        return self._c.request("GET", self._named(owner, name, "/versions"))

    def delete(self, *, owner: str, name: str):
        """Delete a named volume and every snapshot on it (204); the name is free again."""
        return self._c.request("DELETE", self._named(owner, name))

    def delete_version(self, *, owner: str, name: str, n: int):
        """Delete storage commit ``n`` (204); deleting the last one deletes the volume. A
        tagged snapshot is refused (409)."""
        return self._c.request("DELETE", self._named(owner, name, f"/versions/{int(n)}"))

    @staticmethod
    def _named(owner: str, name: str, tail: str = "") -> str:
        return f"/v1/volumes/{_seg(owner)}/{_seg(name)}{tail}"


class Boxes:
    """Boxes, over ``/v1/boxes``: a folder of files on a volume of its own size cap, with no VM.
    With its ``code`` capability on it also runs JavaScript cells over the files, and the names
    a cell saves outlive it. A box is named ``"name"`` (your own), ``"team/name"`` (a team's) or by
    its id. An MCP attachment is ``{"server": id, "as": alias, "vars": {...}, "tools": [...]}``,
    all but ``server`` optional."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def create(self, *, box: str, size_gb: int, capabilities: list | None = None,
               code: dict | None = None):
        """201 with the box. ``capabilities`` (``["code"]``) turns on what it does beyond holding
        files; ``code`` is the settings of :meth:`enable` (``{"limits", "mcp", "attachKode"}``)."""
        team, name = _owned(box)
        return self._c.request("POST", "/v1/boxes", body=_drop({
            "name": name, "team": team, "size_gb": size_gb, "capabilities": capabilities,
            "code": code}))

    def list(self, *, team: str | None = None, shared: bool = False):
        """Your boxes (or ``team``'s); ``shared`` adds those shared with you."""
        return self._c.request("GET", "/v1/boxes",
                               query={"team": team, "shared": "1" if shared else None})

    def get(self, *, box: str):
        return self._at("GET", box)

    def delete(self, *, box: str):
        """202; its files and saved state go with it."""
        return self._at("DELETE", box)

    def resize(self, *, box: str, size_gb: int):
        """Grow while the quota has room; a shrink below the bytes it holds is a 409."""
        return self._at("PUT", box, "/size", body={"size_gb": size_gb})

    def share(self, *, box: str, team: str, mode: str = "read"):
        """Share it with ``team``, ``mode`` ``"read"`` or ``"write"``; again changes the mode."""
        return self._at("PUT", box, "/shares", body={"team": team, "mode": mode})

    def unshare(self, *, box: str, team: str):
        return self._at("DELETE", box, "/shares", body={"team": team})

    def capabilities(self, *, box: str):
        """All fourteen capabilities as ``[{name, on, available, sensitive}]``."""
        return self._at("GET", box, "/capabilities")

    def enable(self, *, box: str, capability: str = "code", memory_mb: int | None = None,
               cell_timeout_ms: int | None = None, mcp: list | None = None,
               attach_kode: bool | None = None, settings: dict | None = None):
        """Turn ``capability`` on; the settings given replace the kept ones. ``settings`` is the
        capability's own body (``mail``: ``{"name", "allow"}``, ``publish``: ``{"path"}``,
        ``browser``: ``{"locale", "viewport", ...}``); ``code`` also has the keywords:
        ``attach_kode`` (server default true) attaches Kode's own tools as ``kode``."""
        limits = _drop({"memoryMb": memory_mb, "cellTimeoutMs": cell_timeout_ms})
        body = _drop({"limits": limits or None, "mcp": mcp, "attachKode": attach_kode})
        return self._at("PUT", box, f"/capabilities/{_seg(capability)}", body={**body, **(settings or {})} or None)

    def disable(self, *, box: str, capability: str = "code"):
        """Turn any ``capability`` off; its settings and files stay."""
        return self._at("DELETE", box, f"/capabilities/{_seg(capability)}")

    def run(self, *, box: str, code: str, timeout_ms: int | None = None,
            request_id: str | None = None):
        """Run one cell: a door from ``POST /door``, then ``POST {url}/cells``. A retry with the
        same ``request_id`` (a fresh one by default) answers the first run's answer."""
        door = self._at("POST", box, "/door")
        return Ide(url=door["url"], token=door["token"])._http("POST", "/cells", _drop({
            "code": code, "timeoutMs": timeout_ms, "requestId": request_id or str(uuid.uuid4())}))

    def set_mcp(self, *, box: str, attachments: list):
        """Replace the box's MCP attachments with ``attachments``."""
        return self._at("PUT", box, "/mcp", body=attachments)

    def update_mcp(self, *, box: str, alias: str, vars: dict | None = None, tools: list | None = None):
        """Change one attachment's var overrides or tools; each given replaces."""
        return self._at("PATCH", box, f"/mcp/{_seg(alias)}", body=_drop({"vars": vars, "tools": tools}))

    def detach_mcp(self, *, box: str, alias: str):
        return self._at("DELETE", box, f"/mcp/{_seg(alias)}")

    def check_mcp(self, *, box: str, alias: str):
        """Check one attachment with its effective vars."""
        return self._at("POST", box, f"/mcp/{_seg(alias)}/check")

    def state(self, *, box: str, name: str | None = None):
        """The saved names with kind and size; with ``name``, that one's value."""
        return self._at("GET", box, "/state", query={"name": name})

    def ledger(self, *, box: str, since: int | None = None):
        """The ledger entries after cell ``since`` (default 0)."""
        return self._at("GET", box, "/ledger", query={"since": since})

    def checkpoint(self, *, box: str):
        return self._at("POST", box, "/checkpoint")

    # ── capabilities: ``<cap>_<verb>``; each posts a door (``POST /files``) and calls it ─────
    # ``mode`` is the door the route needs: read, or write when it changes the box.

    def grep(self, *, box: str, pattern: str, path: str | None = None, limit: int | None = None):
        """``{matches: [{path, line, text}], truncated}``."""
        return self._work(box, "read", "GET", "/grep", query={"pattern": pattern, "path": path, "limit": limit}, svc="files")

    def diff(self, *, box: str, path: str, to: str):
        return self._work(box, "read", "GET", "/diff", query={"path": path, "to": to}, svc="files")

    def pack(self, *, box: str, path: str, to: str):
        """Archive ``path`` into ``to`` (``.zip``, ``.tar``, ``.tar.gz``, ``.tar.zst``)."""
        return self._work(box, "write", "POST", "/pack", {"path": path, "to": to}, svc="files")

    def unpack(self, *, box: str, path: str, to: str):
        return self._work(box, "write", "POST", "/unpack", {"path": path, "to": to}, svc="files")

    # ── files: the box's own folder, through the files door (``/list``, ``/content``, ...) ──────

    def ls(self, *, box: str, path: str = "/"):
        """``{entries: [{name, type, size, ...}], next_cursor}``; every page is followed, so ``next_cursor`` is None."""
        entries, cursor = [], None
        while True:
            r = self._work(box, "read", "GET", "/list", query={"path": path, "cursor": cursor}, svc="files")
            entries += r.get("entries") or []
            cursor = r.get("next_cursor")
            if not cursor:
                return {"entries": entries, "next_cursor": None}

    def stat(self, *, box: str, path: str):
        return self._work(box, "read", "GET", "/stat", query={"path": path}, svc="files")

    def read(self, *, box: str, path: str) -> bytes:
        with self._file(box, "read", "GET", "/content", {"path": path}) as r:
            return r.read()

    def read_text(self, *, box: str, path: str, encoding: str = "utf-8") -> str:
        return self.read(box=box, path=path).decode(encoding)

    def write(self, *, box: str, path: str, data, make_parents: bool = False):
        """Create or replace a file from ``bytes`` or ``str``; up to 64 MiB (use :meth:`upload` for more).
        ``{path, size, etag}``."""
        if isinstance(data, str):
            data = data.encode()
        if len(data) > FILES_PUT_MAX:
            raise ValueError("write takes at most 64 MiB; use upload for a larger file")
        with self._file(box, "write", "PUT", "/content", {"path": path, "mkdirs": "true" if make_parents else None},
                        data=data) as r:
            return json.loads(r.read() or "null")

    def mkdir(self, *, box: str, path: str, parents: bool = False):
        return self._work(box, "write", "POST", "/mkdir", {"path": path, "parents": parents}, svc="files")

    def move(self, *, box: str, src: str, dst: str, overwrite: bool = False):
        return self._work(box, "write", "POST", "/move", {"from": src, "to": dst, "overwrite": overwrite}, svc="files")

    def rm(self, *, box: str, path: str, recursive: bool = False):
        with self._file(box, "write", "DELETE", "/content",
                        {"path": path, "recursive": "true" if recursive else None}):
            return None

    def download(self, *, box: str, path: str, local_path: str):
        """Stream a file to ``local_path``; returns the byte count."""
        with self._file(box, "read", "GET", "/content", {"path": path}) as r, open(local_path, "wb") as f:
            return shutil.copyfileobj(r, f, 1 << 20) or f.tell()

    def upload(self, *, box: str, local_path: str, path: str, make_parents: bool = True):
        """Stream ``local_path`` up. Up to 64 MiB is one PUT; a larger file goes up in 16 MiB chunks
        (``POST /uploads``, ``PUT /uploads/{id}?offset=``, ``POST /uploads/{id}/commit``)."""
        size = os.path.getsize(local_path)
        with open(local_path, "rb") as f:
            if size <= FILES_PUT_MAX:
                with self._file(box, "write", "PUT", "/content",
                                {"path": path, "mkdirs": "true" if make_parents else None}, data=f, length=size) as r:
                    return json.loads(r.read() or "null")
            up = self._work(box, "write", "POST", "/uploads?" + urllib.parse.urlencode({"path": path, "size": size}),
                            {}, svc="files")["upload"]
            off = 0
            while off < size:
                chunk = f.read(FILES_CHUNK)
                with self._file(box, "write", "PUT", f"/uploads/{up}", {"offset": off}, data=chunk):
                    pass
                off += len(chunk)
            return self._work(box, "write", "POST", f"/uploads/{up}/commit", {}, svc="files")

    def _file(self, box: str, mode: str, method: str, path: str, query: dict, data=None, length: int | None = None):
        """An open response of the files door for a raw body (bytes or a file object); ApiError on non-2xx."""
        d = self._at("POST", box, "/files", body={"mode": mode})
        q = urllib.parse.urlencode({k: v for k, v in query.items() if v is not None})
        headers = {"User-Agent": USER_AGENT, "Authorization": f"Bearer {d['token']}"}
        if data is not None:
            headers["Content-Type"] = "application/octet-stream"
            headers["Content-Length"] = str(len(data) if length is None else length)
        req = urllib.request.Request(d["url"] + path + (f"?{q}" if q else ""), data=data, headers=headers, method=method)
        try:
            return urllib.request.urlopen(req, timeout=self._c._timeout)
        except urllib.error.HTTPError as e:
            raise _api_error(e.code, e.read()) from None

    def browser_start(self, *, box: str):
        return self._at("POST", box, "/browser/start")

    def browser_stop(self, *, box: str):
        return self._at("POST", box, "/browser/stop")

    def browser_action(self, *, box: str, action: str, **args):
        """One action of the ``browser`` tool, as :meth:`BrowserSandboxes.act`."""
        return self._at("POST", box, "/browser/actions", body=_drop({"action": action, **args}))

    def authenticator_add(self, *, box: str, uri: str, name: str | None = None):
        """Keep the TOTP secret of an ``otpauth://totp/`` URI; it never comes back out."""
        return self._at("POST", box, "/authenticator", body=_drop({"uri": uri, "name": name}))

    def authenticator_list(self, *, box: str):
        return self._at("GET", box, "/authenticator")

    def authenticator_code(self, *, box: str, name: str):
        return self._at("POST", box, f"/authenticator/{_seg(name)}/code")

    def authenticator_rm(self, *, box: str, name: str):
        return self._at("DELETE", box, f"/authenticator/{_seg(name)}")

    def data_query(self, *, box: str, sql: str, to: str | None = None):
        """SQL over the box's files and tables (a write door); ``to`` writes the rows to a file."""
        return self._work(box, "write", "POST", "/data/query", _drop({"sql": sql, "to": to}))

    def data_tables(self, *, box: str):
        return self._work(box, "read", "GET", "/data/tables")

    def data_describe(self, *, box: str, name: str | None = None, path: str | None = None):
        return self._work(box, "read", "GET", "/data/describe", query={"name": name, "path": path})

    def _doc(self, box: str, verb: str, write: bool, **body):
        return self._work(box, "write" if write else "read", "POST", f"/documents/{verb}", _drop(body))

    def documents_text(self, *, box: str, doc: str):
        return self._doc(box, "text", False, doc=doc)

    def documents_info(self, *, box: str, doc: str):
        return self._doc(box, "info", False, doc=doc)

    def documents_convert(self, *, box: str, doc: str, out: str, sheet: str | None = None):
        return self._doc(box, "convert", True, doc=doc, out=out, sheet=sheet)

    def documents_render(self, *, box: str, doc: str, out: str, pages: str | None = None, dpi: int | None = None):
        return self._doc(box, "render", True, doc=doc, out=out, pages=pages, dpi=dpi)

    def documents_ocr(self, *, box: str, doc: str, pages: str | None = None):
        return self._doc(box, "ocr", False, doc=doc, pages=pages)

    def documents_pdf(self, *, box: str, op: str, out: str, doc: str | None = None,
                      docs: list | None = None, pages: str | None = None):
        """``op`` is ``merge`` (``docs``), ``split`` (``doc``) or ``pages`` (keep ``pages`` of ``doc``)."""
        return self._doc(box, "pdf", True, op=op, out=out, doc=doc, docs=docs, pages=pages)

    def documents_write(self, *, box: str, out: str, blocks: list | None = None, sheets: list | None = None,
                        template: str | None = None, replace: dict | None = None):
        return self._doc(box, "write", True, out=out, blocks=blocks, sheets=sheets, template=template, replace=replace)

    def media_probe(self, *, box: str, path: str):
        return self._work(box, "read", "GET", "/media/probe", query={"path": path})

    def _media(self, op: str, box: str, **body):
        return self._work(box, "write", "POST", f"/media/{op}", _drop(body))

    def media_convert(self, *, box: str, path: str, to: str, height: int | None = None):
        return self._media("convert", box, path=path, to=to, height=height)

    def media_trim(self, *, box: str, path: str, to: str, end_s: float, start_s: float | None = None,
                   height: int | None = None):
        return self._media("trim", box, path=path, to=to, start_s=start_s, end_s=end_s, height=height)

    def media_thumbnail(self, *, box: str, path: str, to: str, at_s: float | None = None, height: int | None = None):
        return self._media("thumbnail", box, path=path, to=to, at_s=at_s, height=height)

    def media_frames(self, *, box: str, path: str, to: str, every_s: float | None = None,
                     max_frames: int | None = None, height: int | None = None):
        return self._media("frames", box, path=path, to=to, every_s=every_s, max_frames=max_frames, height=height)

    def media_transcribe(self, *, box: str, path: str, to: str | None = None, transcript: str | None = None,
                         language: str | None = None):
        return self._media("transcribe", box, path=path, to=to, transcript=transcript, language=language)

    def media_job(self, *, box: str, job_id: str):
        """A long media call answers ``running`` with its id; poll it here."""
        return self._work(box, "read", "GET", "/media/job", query={"id": job_id})

    def git_clone(self, *, box: str, url: str, repo: str | None = None, branch: str | None = None,
                  depth: int | None = None, token: str | None = None, git_user: str | None = None):
        return self._work(box, "write", "POST", "/git/clone", _drop({
            "url": url, "repo": repo, "branch": branch, "depth": depth, "token": token, "user": git_user}))

    def git_status(self, *, box: str, repo: str):
        return self._work(box, "read", "GET", "/git/status", query={"repo": repo})

    def git_log(self, *, box: str, repo: str, rev: str | None = None, count: int | None = None):
        return self._work(box, "read", "GET", "/git/log", query={"repo": repo, "rev": rev, "limit": count})

    def git_diff(self, *, box: str, repo: str, rev: str | None = None, against: str | None = None,
                 staged: bool | None = None, file: str | None = None):
        return self._work(box, "read", "GET", "/git/diff", query={
            "repo": repo, "from": rev, "to": against, "staged": staged or None, "path": file})

    def git_show(self, *, box: str, repo: str, rev: str | None = None, file: str | None = None):
        return self._work(box, "read", "GET", "/git/show", query={"repo": repo, "rev": rev, "path": file})

    def git_branch(self, *, box: str, repo: str, op: str | None = None, branch: str | None = None,
                   rev: str | None = None):
        """``op`` ``list`` (default, a read door), ``create`` or ``switch`` (a write door)."""
        return self._work(box, "write" if op not in (None, "list") else "read", "POST", "/git/branch",
                          _drop({"repo": repo, "op": op, "name": branch, "from": rev}))

    def git_add(self, *, box: str, repo: str, paths: list):
        return self._work(box, "write", "POST", "/git/add", {"repo": repo, "paths": paths})

    def git_commit(self, *, box: str, repo: str, message: str):
        return self._work(box, "write", "POST", "/git/commit", {"repo": repo, "message": message})

    def git_pull(self, *, box: str, repo: str, token: str | None = None, git_user: str | None = None):
        return self._work(box, "write", "POST", "/git/pull", _drop({"repo": repo, "token": token, "user": git_user}))

    def git_push(self, *, box: str, repo: str, branch: str | None = None, token: str | None = None,
                 git_user: str | None = None):
        return self._work(box, "write", "POST", "/git/push", _drop({
            "repo": repo, "branch": branch, "token": token, "user": git_user}))

    def ask_question(self, *, box: str, kind: str, question: str, options: list | None = None):
        """Ask the person a question; ``kind`` is ``approve``, ``choice``, ``text`` or ``secret``.
        Answering is the console's alone. 201 with the question's ``id``."""
        return self._at("POST", box, "/ask", body=_drop({"kind": kind, "question": question, "options": options}))

    def ask_list(self, *, box: str):
        return self._at("GET", box, "/ask")

    def ask_wait(self, *, box: str, question_id: str, wait: int | None = None):
        """One long-poll; ``answer`` is null until answered, so call again."""
        return self._at("GET", box, f"/ask/{_seg(question_id)}", query={"wait": wait})

    def ask_cancel(self, *, box: str, question_id: str):
        return self._at("DELETE", box, f"/ask/{_seg(question_id)}")

    def mail_address(self, *, box: str):
        return self._work(box, "read", "GET", "/mail/address", svc="files")

    def mail_list(self, *, box: str, limit: int | None = None):
        """The inbox, newest first."""
        return self._work(box, "read", "GET", "/mail/list", query={"limit": limit}, svc="files")

    def mail_read(self, *, box: str, message: str, save_to: str | None = None):
        """One inbox message by its path; ``save_to`` also saves its attachments there (a write door)."""
        return self._work(box, "write" if save_to else "read", "POST" if save_to else "GET", "/mail/read",
                          query={"path": message, "to": save_to}, svc="files")

    def mail_send(self, *, box: str, recipients: list, subject: str, text: str | None = None,
                  html: str | None = None, attachments: list | None = None, reply_to: str | None = None):
        return self._work(box, "write", "POST", "/mail/send", _drop({
            "to": recipients, "subject": subject, "text": text, "html": html,
            "attachments": attachments, "reply_to": reply_to}))

    def mail_sent(self, *, box: str, limit: int | None = None):
        return self._work(box, "read", "GET", "/mail/sent", query={"limit": limit})

    def sheet_list(self, *, box: str):
        return self._work(box, "read", "GET", "/sheet/list")

    def sheet_create(self, *, box: str, workbook: str):
        return self._work(box, "write", "POST", "/sheet/create", {"workbook": workbook})

    def sheet_read(self, *, box: str, workbook: str, sheet: str | None = None, range: str | None = None):
        return self._work(box, "read", "GET", "/sheet/read",
                          query={"workbook": workbook, "sheet": sheet, "range": range})

    def sheet_write(self, *, box: str, workbook: str, cells: dict | list, sheet: str | None = None):
        return self._work(box, "write", "POST", "/sheet/write", _drop({"workbook": workbook, "sheet": sheet, "cells": cells}))

    def sheet_import(self, *, box: str, workbook: str, xlsx: str):
        return self._work(box, "write", "POST", "/sheet/import", {"workbook": workbook, "xlsx": xlsx})

    def sheet_export(self, *, box: str, workbook: str, xlsx: str):
        return self._work(box, "write", "POST", "/sheet/export", {"workbook": workbook, "xlsx": xlsx})

    def sheet_delete(self, *, box: str, workbook: str):
        return self._work(box, "write", "POST", "/sheet/delete", {"workbook": workbook})

    def board_note(self, *, box: str, note: str):
        return self._work(box, "write", "POST", "/board/notes", {"note": note})

    def board_notes(self, *, box: str, after: int | None = None):
        return self._work(box, "read", "GET", "/board/notes", query={"after": after})

    def board_get(self, *, box: str, key: str):
        return self._work(box, "read", "GET", "/board/kv", query={"key": key})

    def board_set(self, *, box: str, key: str, value, version: int | None = None):
        """Set a key; with ``version`` only if it is still that version (compare-and-swap)."""
        return self._work(box, "write", "PUT", "/board/kv", _drop({"key": key, "value": value, "version": version}))

    def board_delete(self, *, box: str, key: str, version: int | None = None):
        return self._work(box, "write", "DELETE", "/board/kv", query={"key": key, "version": version})

    def board_keys(self, *, box: str, prefix: str | None = None):
        return self._work(box, "read", "GET", "/board/keys", query={"prefix": prefix})

    def board_lock(self, *, box: str, lock: str, ttl_secs: int | None = None):
        """A lease lock; the answer's fence token goes to :meth:`board_renew` and :meth:`board_unlock`."""
        return self._work(box, "write", "POST", "/board/lock", _drop({"lock": lock, "ttl_secs": ttl_secs}))

    def board_renew(self, *, box: str, lock: str, fence: int, ttl_secs: int | None = None):
        return self._work(box, "write", "POST", "/board/renew", _drop({"lock": lock, "fence": fence, "ttl_secs": ttl_secs}))

    def board_unlock(self, *, box: str, lock: str, fence: int):
        return self._work(box, "write", "POST", "/board/unlock", {"lock": lock, "fence": fence})

    def board_publish(self, *, box: str, event):
        return self._work(box, "write", "POST", "/board/events", {"event": event})

    def board_events(self, *, box: str, after: int | None = None, wait_secs: int | None = None):
        return self._work(box, "read", "GET", "/board/events", query={"after": after, "wait_secs": wait_secs})

    def search_query(self, *, box: str, query: str, path: str | None = None, file_type: str | None = None,
                    limit: int | None = None):
        return self._work(box, "read", "POST", "/search/query", body=_drop({
            "query": query, "path": path, "type": file_type, "limit": limit}))

    def search_index(self, *, box: str):
        return self._work(box, "read", "POST", "/search/index", {})

    def search_status(self, *, box: str):
        return self._work(box, "read", "GET", "/search/status")

    def search_reset(self, *, box: str):
        """Delete the index (a write door)."""
        return self._work(box, "write", "POST", "/search/reset", {})

    def _work(self, box: str, mode: str, method: str, path: str, body=None, query: dict | None = None,
              cap: str | None = None, svc: str = "boxwork"):
        """Call a box's files door: ``POST /files`` for ``mode``, then ``path`` under its url, moved to
        ``/boxwork/`` for the work service (``svc="files"`` keeps ``kode-files``)."""
        d = self._at("POST", box, "/files", body={"mode": mode})
        url = d["url"].replace("/files/", f"/{svc}/", 1) if svc != "files" else d["url"]
        q = urllib.parse.urlencode({k: "true" if v is True else v for k, v in (query or {}).items() if v is not None})
        return Ide(url=url, token=d["token"])._http(method, path + (f"?{q}" if q else ""), body)

    def _at(self, method: str, box: str, tail: str = "", body=None, query: dict | None = None):
        team, name = _owned(box)
        return self._c.request(method, f"/v1/boxes/{_seg(name)}{tail}", body=body,
                               query={"owner": team, **(query or {})})


class McpServers:
    """MCP servers that boxes attach, over ``/v1/mcp-servers``. A server is named
    ``"name"``, ``"team/name"`` or by its id. A var is ``{"name", "default"?, "secret"?,
    "description"?}``; ``${NAME}`` in ``url`` or ``headers`` is filled from it."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def create(self, *, server: str, url: str, description: str | None = None,
               headers: dict | None = None, vars: list | None = None, tools: list | None = None,
               protocol_version: str | None = None):
        """201 ``{id, status}``; the first check runs before the answer."""
        team, name = _owned(server)
        return self._c.request("POST", "/v1/mcp-servers", body=_drop({
            "name": name, "team": team, "url": url, "description": description,
            "headers": headers, "vars": vars, "tools": tools, "protocolVersion": protocol_version}))

    def list(self, *, team: str | None = None):
        """Your servers (or ``team``'s) and the built-in ``kode``."""
        return self._c.request("GET", "/v1/mcp-servers", query={"team": team})

    def get(self, *, server: str):
        return self._at("GET", server)

    def update(self, *, server: str, url: str | None = None, description: str | None = None,
               headers: dict | None = None, vars: list | None = None, tools: list | None = None,
               protocol_version: str | None = None):
        """Change the given fields, then re-check."""
        return self._at("PATCH", server, body=_drop({
            "url": url, "description": description, "headers": headers, "vars": vars,
            "tools": tools, "protocolVersion": protocol_version}))

    def delete(self, *, server: str):
        """204, or 409 ``IN_USE`` naming the boxes that attach it."""
        return self._at("DELETE", server)

    def check(self, *, server: str):
        """Check it now with the defaults."""
        return self._at("POST", server, "/check")

    def tools(self, *, server: str, via: str | None = None):
        """Its tools with input schemas, fetched live; ``via`` (``box/alias``) uses that attachment's vars."""
        return self._at("GET", server, "/tools", query={"via": via})

    def _at(self, method: str, server: str, tail: str = "", body=None, query: dict | None = None):
        team, name = _owned(server)
        return self._c.request(method, f"/v1/mcp-servers/{_seg(name)}{tail}", body=body,
                               query={"owner": team, **(query or {})})


# One ask_human call is held up to 50 s by the service; the client waits past that.
ASK_HUMAN_CALL_S = 70.0


class BrowserSandboxes:
    """Cloud Chromium browsers that keep cookies, storage, tabs and downloads, over
    ``/v1/browser-sandboxes``. A sandbox is named ``"name"``, ``"team/name"`` or by its id."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def create(self, *, sandbox: str, size_gb: int, locale: str | None = None,
               timezone: str | None = None, viewport: dict | None = None, tabs: int | None = None,
               memory_mb: int | None = None, running: bool | None = None,
               idle_stop_minutes: int | None = None):
        """201; it starts running unless ``running`` is false. ``viewport`` is ``{"width", "height"}``."""
        team, name = _owned(sandbox)
        limits = _drop({"tabs": tabs, "memoryMb": memory_mb})
        return self._c.request("POST", "/v1/browser-sandboxes", body=_drop({
            "name": name, "team": team, "sizeGb": size_gb, "locale": locale, "timezone": timezone,
            "viewport": viewport, "limits": limits or None, "running": running,
            "idleStopMinutes": idle_stop_minutes}))

    def list(self, *, team: str | None = None):
        return self._c.request("GET", "/v1/browser-sandboxes", query={"team": team})

    def get(self, *, sandbox: str):
        return self._at("GET", sandbox)

    def delete(self, *, sandbox: str):
        """202; its state, downloads and snapshots go with it."""
        return self._at("DELETE", sandbox)

    def resize(self, *, sandbox: str, size_gb: int):
        return self._at("PUT", sandbox, "/size", body={"sizeGb": size_gb})

    def set_idle(self, *, sandbox: str, minutes: int):
        """Minutes unused before a running browser stops itself (0..=1440, 0 never); from the next start."""
        return self._at("PATCH", sandbox, body={"idleStopMinutes": minutes})

    def start(self, *, sandbox: str):
        """409 ``RUNNING_LIMIT`` past 3 running; 503 ``NO_CAPACITY`` means try again."""
        return self._at("POST", sandbox, "/start")

    def stop(self, *, sandbox: str):
        """Saves the state and closes the browser."""
        return self._at("POST", sandbox, "/stop")

    def act(self, *, sandbox: str, action: str, **args):
        """One action of the ``browser`` tool, e.g. ``act(sandbox=s, action="navigate", url=u)``;
        every other keyword is that action's own argument."""
        return self._at("POST", sandbox, "/actions", body=_drop({"action": action, **args}))

    # ── typed helpers over act ─────────────────────────────────────────────
    # A ``target`` is a dict: {"ref"} | {"text", "nth"?, "exact"?} | {"x", "y"}, plus an optional "tab";
    # it is flattened into the action's arguments.

    def snapshot(self, *, sandbox: str, tab: str | None = None, scope: str | None = None,
                 max_chars: int | None = None, interactive_only: bool | None = None,
                 offset: int | None = None):
        """The page as an accessibility tree with refs: ``{tab, url, title, tree, refs, truncated,
        next_offset?, challenge?, hint?}``. ``scope`` (a ref or text) narrows it; ``offset`` (lines)
        pages on from ``next_offset``; ``challenge`` means a captcha: see :meth:`ask_human`."""
        return self.act(sandbox=sandbox, action="snapshot", tab=tab, scope=scope, max_chars=max_chars,
                        interactive_only=interactive_only, offset=offset)

    def click(self, *, sandbox: str, target: dict, button: str | None = None,
              count: int | None = None, modifiers: list | None = None):
        """``{url?, navigated?, opened_tab?, dialog?, message?}``: what the click changed."""
        return self.act(sandbox=sandbox, action="click", **target, button=button, count=count,
                        modifiers=modifiers)

    def dblclick(self, *, sandbox: str, target: dict, button: str | None = None,
                 modifiers: list | None = None):
        return self.act(sandbox=sandbox, action="dblclick", **target, button=button, modifiers=modifiers)

    def drag(self, *, sandbox: str, target: dict, to: dict | None = None,
             to_x: int | None = None, to_y: int | None = None):
        """Drag ``target`` onto ``to`` (a target) or the point ``to_x``/``to_y``."""
        return self.act(sandbox=sandbox, action="drag", **target, to=to, to_x=to_x, to_y=to_y)

    def hover(self, *, sandbox: str, target: dict):
        return self.act(sandbox=sandbox, action="hover", **target)

    def focus(self, *, sandbox: str, target: dict):
        return self.act(sandbox=sandbox, action="focus", **target)

    def type(self, *, sandbox: str, target: dict, value: str, submit: bool | None = None):
        """Type ``value`` into ``target``; ``submit`` presses Enter after."""
        return self.act(sandbox=sandbox, action="type", **target, value=value, submit=submit)

    def select(self, *, sandbox: str, target: dict, value: str):
        return self.act(sandbox=sandbox, action="select", **target, value=value)

    def upload(self, *, sandbox: str, target: dict, path: str | None = None,
               name: str | None = None, content_b64: str | None = None):
        """Put a file into a file input: ``path`` in the sandbox's files area, or ``name`` with ``content_b64``."""
        return self.act(sandbox=sandbox, action="upload", **target, path=path, name=name,
                        content_b64=content_b64)

    def scroll(self, *, sandbox: str, target: dict | None = None, direction: str | None = None,
               amount: int | None = None):
        """No target: the page; a target alone: into view; ``direction`` with ``amount`` (CSS px) wheels."""
        return self.act(sandbox=sandbox, action="scroll", **(target or {}), direction=direction,
                        amount=amount)

    def read_text(self, *, sandbox: str, target: dict | None = None, max_chars: int | None = None,
                  file: str | None = None):
        """``{text, chars, truncated}``: ``innerText`` of ``target``, the page, or a downloaded ``file``."""
        return self.act(sandbox=sandbox, action="read_text", **(target or {}), max_chars=max_chars,
                        file=file)

    def wait_for(self, *, sandbox: str, text: str | None = None, selector: str | None = None,
                 url: str | None = None, ref: str | None = None, idle: bool | None = None,
                 gone: bool | None = None, timeout_ms: int | None = None, tab: str | None = None):
        """Wait for one of ``text``, ``selector``, ``url`` (contains), ``ref`` or ``idle``; ``gone`` waits for it to go away."""
        return self.act(sandbox=sandbox, action="wait_for", text=text, selector=selector, url=url,
                        ref=ref, idle=idle, gone=gone, timeout_ms=timeout_ms, tab=tab)

    def dialog(self, *, sandbox: str, accept: bool, prompt_text: str | None = None,
               tab: str | None = None):
        """Answer the tab's open JS dialog."""
        return self.act(sandbox=sandbox, action="dialog", accept=accept, prompt_text=prompt_text, tab=tab)

    def switch_tab(self, *, sandbox: str, tab: str):
        return self.act(sandbox=sandbox, action="switch_tab", tab=tab)

    def media(self, *, sandbox: str, target: dict, op: str, time: float | None = None):
        """``op``: play, pause, seek (to ``time`` seconds), mute or unmute a video or audio element."""
        return self.act(sandbox=sandbox, action="media", **target, op=op, time=time)

    def downloads(self, *, sandbox: str):
        """``{files, in_progress}``: finished downloads and those still running."""
        return self.act(sandbox=sandbox, action="downloads")

    def ask_human(self, *, sandbox: str, reason: str, wait_secs: int | None = None):
        """Ask a person to take over (a captcha, a login) and wait until they hand back or
        ``wait_secs`` runs out: ``{state, handedBack, controller, remaining_secs?, hint?}``. The
        service holds each call up to 50 s and answers ``waiting``; this calls again until the
        state is not ``waiting``."""
        team, name = _owned(sandbox)
        while True:
            r = self._c._request("POST", f"/v1/browser-sandboxes/{_seg(name)}/actions",
                                 _drop({"action": "ask_human", "reason": reason, "wait_secs": wait_secs}),
                                 {"owner": team}, timeout=ASK_HUMAN_CALL_S)[0]
            if r.get("state") != "waiting":
                return r

    def control(self, *, sandbox: str, action: str):
        """``"take"``: a person takes control from the agent; ``"release"`` hands it back."""
        return self._at("POST", sandbox, "/control", body={"action": action})

    def _at(self, method: str, sandbox: str, tail: str = "", body=None):
        team, name = _owned(sandbox)
        return self._c.request(method, f"/v1/browser-sandboxes/{_seg(name)}{tail}", body=body,
                               query={"owner": team})


# The most one ``read`` answers; ``download`` reads in chunks of it. Above the longest action timeout (30 min).
TOOLBOX_READ_MAX = 1024 * 1024
TOOLBOX_ACT_S = 1830.0


class ToolBoxes:
    """Tool boxes, over ``/v1/tool-boxes``: one engine of a KIND (phase 1: ``forma``, 3D modeling)
    in a VM of its own, with state that outlives stop and start. A box is named ``"name"``,
    ``"team/name"`` or by its id (``tb-…``). Actions go through the box's door: ``POST /door``, then
    ``POST {url}/act/{action}``. A writing action needs a ``control`` door, which only the box's one
    agent gets (403 ``NOT_CONTROLLER`` for anyone else). ``mode`` is ``"control"`` or ``"view"``."""

    def __init__(self, client: Kloudlite):
        self._c = client

    def kinds(self):
        """The catalog: each kind's id, classes and whole manifest (actions with input schemas)."""
        return self._c.request("GET", "/v1/tool-kinds")

    def create(self, *, box: str, kind: str, class_: str | None = None, size_gb: int | None = None,
               running: bool | None = None, idle_stop_minutes: int | None = None,
               from_box: str | None = None, from_snapshot: str | int | None = None):
        """201 with the box; it starts running unless ``running`` is false. ``from_box`` (with
        ``from_snapshot``, else its newest) clones."""
        team, name = _owned(box)
        return self._c.request("POST", "/v1/tool-boxes", body=_drop({
            "name": name, "kind": kind, "team": team, "class": class_, "sizeGb": size_gb,
            "running": running, "idleStopMinutes": idle_stop_minutes,
            "from": _drop({"box": from_box, "snapshot": from_snapshot}) if from_box else None}))

    def list(self, *, team: str | None = None, kind: str | None = None):
        return self._c.request("GET", "/v1/tool-boxes", query={"team": team, "kind": kind})

    def get(self, *, box: str):
        return self._at("GET", box)

    def delete(self, *, box: str):
        """202; its disk and snapshots go with it. The owner or a team admin only."""
        return self._at("DELETE", box)

    def start(self, *, box: str):
        """409 ``RUNNING_LIMIT`` past 2 running per owner."""
        return self._at("POST", box, "/start")

    def stop(self, *, box: str):
        return self._at("POST", box, "/stop")

    def patch(self, *, box: str, idle_stop_minutes: int | None = None, class_: str | None = None,
              size_gb: int | None = None):
        """A class or size applies at the next start; a size only grows."""
        return self._at("PATCH", box, body=_drop({
            "idleStopMinutes": idle_stop_minutes, "class": class_, "sizeGb": size_gb}))

    def handoff(self, *, box: str, agent: str | None):
        """Give control to ``agent`` (``token:<id16>`` or ``netgroup:<name>``); ``None`` frees it for
        the next agent that opens a control door."""
        return self._at("POST", box, "/handoff", body={"agent": agent})

    def control(self, *, box: str, action: str):
        """``"take"``: a person takes control of the box; ``"release"`` hands it back."""
        return self._at("POST", box, "/control", body={"action": action})

    def upgrade(self, *, box: str):
        """Move a stopped box to its kind's newest version (empties the journal)."""
        return self._at("POST", box, "/upgrade")

    def door(self, *, box: str, mode: str):
        """``{url, token, expires_at, mode, embed_url?}``: the box's service at ``url``, ``token`` its bearer."""
        return self._at("POST", box, "/door", body={"mode": mode})

    def embed_url(self, *, box: str, mode: str = "view", ttl_secs: int | None = None) -> str:
        """An iframe-able live viewer of the box at the gateway (the token is in the URL fragment).
        It posts ``{type: "kode:toolbox:ready"}`` and then ``{type: "kode:toolbox:event", seq,
        action, ok, summary}`` per action to the parent page."""
        d = self._at("POST", box, "/door", body=_drop({"mode": mode, "embed": True, "ttlSecs": ttl_secs}))
        if not d.get("embed_url"):
            raise RuntimeError("the door answer carried no embed_url")
        return d["embed_url"]

    def act(self, *, box: str, action: str, input: dict | None = None):
        """Run one action of the box's kind (or a built-in) through a control door:
        ``{text, images: [{path, bytes, png?}]}``; ``input`` is checked against its schema."""
        return self._through(box, "control", "POST", f"/act/{_seg(action)}", input or {})

    def eval(self, *, box: str, code: str, strict: bool | None = None, out: list | None = None,
             part: str | None = None, scene: bool | None = None, size: int | None = None,
             view: str | None = None):
        """Forma: run Forma code against the scene; ``out`` paths are built, rendered and exported in the same call."""
        return self.act(box=box, action="eval", input=_drop({
            "code": code, "strict": strict, "out": out, "part": part, "scene": scene, "size": size,
            "view": view}))

    def inspect(self, *, box: str, topic: str | None = None, part: str | None = None,
                lint: bool | None = None):
        """Forma: read the scene (invariants), one ``part``, ``lint``, or a language ``topic``; writes nothing."""
        return self.act(box=box, action="inspect", input=_drop({"topic": topic, "part": part, "lint": lint}))

    def tx(self, *, box: str, action: str, tag: str | None = None):
        """Forma: scene checkpoints: ``checkpoint``/``rollback`` a ``tag``, ``undo``, or ``reset`` (also empties the journal)."""
        return self.act(box=box, action="tx", input=_drop({"action": action, "tag": tag}))

    def export(self, *, box: str, path: str | None = None, paths: list | None = None,
               part: str | None = None, scene: bool | None = None, size: int | None = None,
               view: str | None = None):
        """Forma: write the scene (or one ``part``) to ``path`` or ``paths`` (.glb .step .stl .3mf
        .obj .svg .png). The answer is the action's, plus ``paths`` written."""
        r = self.act(box=box, action="export", input=_drop({
            "path": path, "paths": paths, "part": part, "scene": scene, "size": size, "view": view}))
        return {**r, "paths": paths or ([path] if path else [])}

    def files(self, *, box: str, path: str | None = None):
        """The entries of a directory under ``files/`` (the root by default): ``{files: [{name, dir, size}]}``."""
        return self._through(box, "view", "POST", "/act/files", _drop({"path": path}))

    def read(self, *, box: str, path: str, offset: int | None = None, length: int | None = None):
        """At most ``length`` (up to 1 MiB) bytes of a file from ``offset``: ``text`` when UTF-8, else ``base64``."""
        return self._through(box, "view", "POST", "/act/read",
                             _drop({"path": path, "offset": offset, "length": length}))

    def write(self, *, box: str, path: str, content: str):
        """Write text (at most 1 MiB) to a file under ``files/``."""
        return self._through(box, "control", "POST", "/act/write", {"path": path, "content": content})

    def describe(self, *, box: str):
        """The kind's manifest, the engine's own descriptions and the built-ins."""
        return self._through(box, "view", "GET", "/describe")

    def download(self, *, box: str, path: str) -> bytes:
        """A whole file's bytes, read through ``read`` 1 MiB at a time over one view door."""
        d = self.door(box=box, mode="view")
        ide = Ide(url=d["url"], token=d["token"])
        out = bytearray()
        while True:
            r = ide._http("POST", "/act/read", {"path": path, "offset": len(out), "length": TOOLBOX_READ_MAX})
            b = base64.b64decode(r["base64"]) if r.get("base64") is not None else (r.get("text") or "").encode()
            out += b
            if len(b) < TOOLBOX_READ_MAX:
                return bytes(out)

    def history(self, *, box: str):
        """The box's recent actions (the last 200), read through the api."""
        return self._at("GET", box, "/history")

    def snapshots(self, *, box: str):
        """Newest first."""
        return self._at("GET", box, "/snapshots")

    def take_snapshot(self, *, box: str, message: str | None = None):
        """202 ``{snapshot, version}``; a running box is 409: stop it first."""
        return self._at("POST", box, "/snapshots", body=_drop({"message": message}))

    def restore(self, *, box: str, snapshot: str | int):
        """A stopped box's disk goes back to ``snapshot`` (a version or an id) before its next start."""
        return self._at("POST", box, "/restore", body={"from": snapshot})

    def _through(self, box: str, mode: str, method: str, path: str, body=None):
        d = self.door(box=box, mode=mode)
        return Ide(url=d["url"], token=d["token"], timeout=TOOLBOX_ACT_S)._http(method, path, body)

    def _at(self, method: str, box: str, tail: str = "", body=None):
        team, name = _owned(box)
        return self._c.request(method, f"/v1/tool-boxes/{_seg(name)}{tail}", body=body,
                               query={"owner": team})


class CapsuleTerminated(ApiError):
    """A call needed the capsule ``running`` and it is ``terminated``. ``reason`` is the server's
    (``Timeout``, ``Idle``, ``Exited``, ``Failed``, ``Unplaceable``, ``SourceGone``, ``Lost``,
    ``EnvironmentGone`` or ``Terminated``); ``status`` is 409, as the tool route answers a capsule that is not running."""

    def __init__(self, capsule: str, reason: str | None, message: str | None = None):
        text = f"capsule {capsule} terminated: {reason or 'unknown reason'}"
        super().__init__(409, f"{text} ({message})" if message else text)
        self.capsule = capsule
        self.reason = reason


class _aio:
    """``obj.call(...)`` blocks; ``await obj.call.aio(...)`` runs the very same call on a worker
    thread (:func:`asyncio.to_thread`) — one implementation per call, so the async spelling can
    never drift from the blocking one."""

    def __init__(self, fn):
        self._fn = fn
        functools.update_wrapper(self, fn)

    def __call__(self, *args, **kwargs):  # Class.method(obj, ...) still works
        return self._fn(*args, **kwargs)

    def __get__(self, obj, owner=None):
        if obj is None:
            return self
        fn = self._fn

        @functools.wraps(fn)
        def call(*args, **kwargs):
            return fn(obj, *args, **kwargs)

        async def aio(*args, **kwargs):
            return await asyncio.to_thread(fn, obj, *args, **kwargs)

        call.aio = aio
        return call


def _backoff(timeout_s: float | None, what: str):
    """Sleep 0.5 s growing to 2 s between polls; TimeoutError naming ``what`` past ``timeout_s``."""
    deadline = None if timeout_s is None else time.monotonic() + timeout_s
    delay = 0.5
    while True:
        yield
        if deadline is not None and time.monotonic() + delay > deadline:
            raise TimeoutError(f"{what} after {timeout_s} s")
        time.sleep(delay)
        delay = min(delay * 1.5, 2.0)


def _capsule_body(*, cmd, image: str | None = None, packages: list | None = None,
                  from_workspace: str | None = None, from_snapshot: str | None = None,
                  team: str | None = None, tty: bool | None = None, stdin: bool | None = None,
                  timeout_s: int | None = None, network: str | None = None,
                  env: dict | None = None, cpu: int | None = None, memory_gb: int | None = None,
                  disk_gb: int | None = None) -> dict:
    """The ``POST /v1/capsules`` body; refuses a missing ``cmd`` before anything is sent."""
    if isinstance(cmd, (list, tuple)) and cmd and all(isinstance(a, str) for a in cmd):
        cmd = list(cmd)
    else:
        raise ValueError("cmd is required: the program and its arguments as a non-empty list of strings")
    return _drop({"cmd": cmd, "image": image, "packages": packages,
                  "from_workspace": from_workspace, "from_snapshot": from_snapshot, "team": team,
                  "tty": tty, "stdin": stdin, "timeout_secs": timeout_s, "network": network,
                  "env": env, "cpu": cpu, "memory_gb": memory_gb, "disk_gb": disk_gb})


class Capsules:
    """Throwaway, isolated machines that run ONE command, over ``/v1/capsules``. A capsule starts
    from an image, from one of your workspaces (``from_workspace``) or from a pushed snapshot
    (``from_snapshot``), runs ``cmd``, and ends when it exits or after ``timeout_s`` (server
    default 300). Every call answers a :class:`Capsule` handle, and every call here and on the
    handles also has an async twin, ``.aio``::

        sb = kl.capsules.create(cmd=["python3", "-c", "print(6 * 7)"], packages=["python3"])
        code = sb.wait()
        print(code, sb.logs())
    """

    def __init__(self, client: Kloudlite):
        self._c = client

    @_aio
    def create(self, *, cmd: list, image: str | None = None, packages: list | None = None,
               from_workspace: str | None = None, from_snapshot: str | None = None,
               team: str | None = None, tty: bool | None = None, stdin: bool | None = None,
               timeout_s: int | None = None, network: str | None = None, env: dict | None = None,
               cpu: int | None = None, memory_gb: int | None = None,
               disk_gb: int | None = None) -> "Capsule":
        """Ask for a capsule and return at once (202); it is usually still ``pending``.
        ``cmd`` (required) is the program then its arguments. ``tty`` runs it on a pty; ``stdin``
        keeps input open for ``attach``. ``timeout_s`` is 10..=86400. ``from_workspace`` is an id,
        ``"name"`` or ``"team/name"``; ``from_snapshot`` a volume name, ``name@N`` or snapshot id
        (exclusive with it). ``network`` is ``internet`` or ``none``; ``cpu`` 1..=8, ``memory_gb``
        1..=32. A netgroup's capsule is made with :meth:`Netgroups.create_capsule`. Unset inputs are
        left to the server's defaults."""
        body = _capsule_body(cmd=cmd, image=image, packages=packages, from_workspace=from_workspace,
                             from_snapshot=from_snapshot, team=team, tty=tty, stdin=stdin,
                             timeout_s=timeout_s, network=network, env=env, cpu=cpu,
                             memory_gb=memory_gb, disk_gb=disk_gb)
        return Capsule(self._c, self._c.request("POST", "/v1/capsules", body=body))

    @_aio
    def get(self, *, capsule: str) -> "Capsule":
        """One capsule by id (a name does not resolve)."""
        return Capsule(self._c, self._c.request("GET", f"/v1/capsules/{_seg(capsule)}"))

    @_aio
    def list(self, *, team: str | None = None, limit: int | None = None,
             cursor: str | None = None) -> list:
        """ONE page of the caller's capsules, newest first (``limit`` 1..=200, default 50);
        ``team`` scopes to that team. :meth:`list_page` also answers the next cursor."""
        return self.list_page(team=team, limit=limit, cursor=cursor)[0]

    @_aio
    def list_page(self, *, team: str | None = None, limit: int | None = None,
                  cursor: str | None = None) -> tuple:
        """``(capsules, next_cursor)``: a page, and the ``X-Next-Cursor`` to pass as ``cursor`` for
        the next one (``None`` on the last page)."""
        docs, headers = self._c._request("GET", "/v1/capsules",
                                         query={"team": team, "limit": limit, "cursor": cursor})
        return [Capsule(self._c, d) for d in docs or []], headers.get("X-Next-Cursor")

    @_aio
    def run(self, *, cmd: list, timeout_s: float | None = None, **options) -> dict:
        """One command in a fresh capsule: create, wait for it to exit, read the output, and
        terminate — ALWAYS, also when anything before it raised. Answers
        ``{"exit_code", "stdout", "stderr", "capsule"}``: the capsule keeps one stream, so
        ``stdout`` holds the output and error output together and ``stderr`` is ``""``.
        ``timeout_s`` bounds the wait (TimeoutError; None waits as long as it takes) and, when
        given, sizes the capsule's own lifetime to cover it plus a minute. ``options`` are the
        other inputs of :meth:`create` (``image``, ``packages``, ``env``, …)."""
        if timeout_s is not None and "timeout_s" not in options:
            options["timeout_s"] = min(86_400, max(10, math.ceil(timeout_s) + 60))
        sb = self.create(cmd=cmd, **options)
        try:
            code = sb.wait(timeout_s=timeout_s)
            out = sb.logs()
        except BaseException:
            with contextlib.suppress(Exception):  # never mask the failure that got us here
                sb.terminate()
            raise
        sb.terminate()
        return {"exit_code": code, "stdout": out, "stderr": "", "capsule": sb.id}


class Capsule:
    """A handle on one capsule: ``id``, ``phase`` (``pending``, ``starting``, ``running``,
    ``terminated``), ``reason`` once terminated, ``exit_code``, and the whole server ``doc`` as of
    the last answer — :meth:`refresh` re-reads it."""

    def __init__(self, client: Kloudlite, doc: dict):
        self._c = client
        self.doc = doc

    id = property(lambda self: self.doc["id"])
    phase = property(lambda self: self.doc.get("phase"))
    reason = property(lambda self: self.doc.get("reason"))
    exit_code = property(lambda self: self.doc.get("exit_code"))

    def __repr__(self):
        return f"<Capsule {self.id} {self.phase}{' ' + self.reason if self.reason else ''}>"

    @_aio
    def refresh(self) -> "Capsule":
        self.doc = self._c.request("GET", self._path())
        return self

    @_aio
    def wait_running(self, *, timeout_s: float = 120) -> "Capsule":
        """Poll until ``running``; :class:`CapsuleTerminated` naming the reason if it terminates
        instead (an image that does not pull, a quota, a node that cannot place it, or a command
        that already exited)."""
        for _ in _backoff(timeout_s, f"capsule {self.id} not running"):
            self.refresh()
            if self.phase == "running":
                return self
            if self.phase == "terminated":
                raise CapsuleTerminated(self.id, self.reason, self.doc.get("message"))

    @_aio
    def logs(self, *, follow: bool = False) -> str:
        """The main process's output (stdout and stderr together) as text: the live output while it
        runs, the last 256 KiB after. ``follow=True`` holds until the process ends. 409 while the
        capsule has no output yet (still starting)."""
        return self._c._request("GET", self._path("/logs"), query={"follow": "true" if follow else None},
                                text=True, timeout=None if follow else "default")[0]

    def attach(self, *, cols: int | None = None, rows: int | None = None):
        """Not in this SDK: ``GET /v1/capsules/{id}/attach`` is a WebSocket and this client uses
        only the standard library."""
        raise NotImplementedError("capsule attach is a WebSocket and is not in the Python SDK")

    @_aio
    def terminate(self) -> "Capsule":
        """Stop it for good (202, or 200 if already ended); the record stays until :meth:`delete`."""
        self.doc = self._c.request("POST", self._path("/terminate")) or self.doc
        return self

    @_aio
    def wait(self, *, timeout_s: float | None = None) -> int | None:
        """Block until it has ended and answer its exit code (``None`` when it ended some other way
        than the command exiting; ``reason`` says how). Waits in steps of at most 20 s, the most the
        api holds one open; TimeoutError past ``timeout_s``."""
        deadline = None if timeout_s is None else time.monotonic() + timeout_s
        while True:
            left_ms = 20_000 if deadline is None else int((deadline - time.monotonic()) * 1000)
            if left_ms <= 0:
                raise TimeoutError(f"capsule {self.id} still {self.phase} after {timeout_s} s")
            out = self._c.request("POST", self._path("/wait"), body={"timeout_ms": min(left_ms, 20_000)})
            self.doc = {**self.doc, **{k: v for k, v in (out or {}).items() if k in
                                       ("phase", "reason", "exit_code", "message")}}
            if self.phase == "terminated":
                return self.exit_code

    @_aio
    def delete(self):
        """Delete the record (204); a capsule still running dies with it."""
        return self._c.request("DELETE", self._path())

    def _path(self, tail: str = "") -> str:
        return f"/v1/capsules/{_seg(self.id)}{tail}"


_RUN_TERMINAL = ("success", "failure", "cancelled")


class Pipelines:
    """Pipelines, over ``/v1/pipelines``: a pipeline is a JSON definition stored as numbered
    versions; a run belongs to a pipeline and executes one version, each job in its own capsule.
    :meth:`run`, :meth:`runs` and :meth:`get_run` answer :class:`Run` handles, and every call here
    and on a handle also has an async twin, ``.aio``::

        kl.pipelines.create(owner="acme", definition=definition)
        run = kl.pipelines.run(owner="acme", pipeline="test", inputs={"target": "staging"})
        for chunk in run.follow(job="test"):
            print(chunk, end="")
        assert run.wait() == "success"
    """

    def __init__(self, client: Kloudlite):
        self._c = client

    @_aio
    def create(self, *, owner: str, definition: dict) -> dict:
        """Save ``definition`` (its ``name`` is the pipeline's) as version 1 (201). A webhook
        trigger's secret URL is in the answer's ``webhookUrl``, this once. 409 if the name exists."""
        return self._c.request("POST", f"/v1/pipelines/{_seg(owner)}", body=definition)

    @_aio
    def update(self, *, owner: str, name: str, definition: dict) -> dict:
        """Replace the definition: a changed one is the next version, an equal one saves nothing
        and answers the latest. To roll back, send an old definition. A concurrent save is an
        :class:`ApiError` 409 (``changed; retry``)."""
        return self._c.request("PUT", f"/v1/pipelines/{_seg(owner)}/{_seg(name)}", body=definition)

    @_aio
    def list(self, *, owner: str) -> list:
        """``owner``'s pipelines by name: ``name``, ``latestVersion``, ``updatedAtMs``, ``triggers``."""
        return self._c.request("GET", f"/v1/pipelines/{_seg(owner)}")

    @_aio
    def get(self, *, owner: str, name: str, version: int | None = None) -> dict:
        """The pipeline document of ``version`` (default the latest), ``definition`` included."""
        return self._c.request("GET", f"/v1/pipelines/{_seg(owner)}/{_seg(name)}",
                               query={"version": version})

    @_aio
    def versions(self, *, owner: str, name: str) -> list:
        """The versions, oldest first: ``version``, ``createdBy``, ``createdAtMs``, ``definitionSha256``."""
        return self._c.request("GET", f"/v1/pipelines/{_seg(owner)}/{_seg(name)}/versions")

    @_aio
    def delete(self, *, owner: str, name: str) -> None:
        """Delete the pipeline and its versions; finished runs stay. 409 while a run is queued or running."""
        self._c.request("DELETE", f"/v1/pipelines/{_seg(owner)}/{_seg(name)}")

    @_aio
    def delete_version(self, *, owner: str, name: str, version: int) -> None:
        """Delete one version; 409 for the latest or one a queued or running run uses."""
        self._c.request("DELETE", f"/v1/pipelines/{_seg(owner)}/{_seg(name)}/versions/{int(version)}")

    @_aio
    def rotate_webhook(self, *, owner: str, name: str) -> dict:
        """Make a new webhook secret; the old URL stops at once. ``{"webhookUrl"}``, shown only here."""
        return self._c.request("POST", f"/v1/pipelines/{_seg(owner)}/{_seg(name)}/webhook/rotate")

    @_aio
    def run(self, *, owner: str, pipeline: str, version: int | None = None,
            inputs: dict | None = None, environment: str | None = None,
            clone: str | None = None) -> "Run":
        """Start ``pipeline`` by hand and answer the :class:`Run` at once (202), ``queued``.
        ``version`` defaults to the newest; ``inputs`` are string values of the inputs it declares.
        ``environment`` runs every job that names none in that environment; ``clone`` instead in a
        per-run copy of it — one or the other. A version that cannot run is an :class:`ApiError`
        422 whose message lists every reason, and nothing is recorded."""
        body = {"version": version, "inputs": inputs,
                "environment": _run_environment(environment, clone)}
        doc = self._c.request("POST", f"/v1/pipelines/{_seg(owner)}/{_seg(pipeline)}/runs",
                              body={k: v for k, v in body.items() if v is not None})
        return Run(self._c, doc)

    @_aio
    def runs(self, *, owner: str, pipeline: str, limit: int | None = None) -> list:
        """The pipeline's runs, newest first (``limit`` default 50, at most 200)."""
        docs = self._c.request("GET", f"/v1/pipelines/{_seg(owner)}/{_seg(pipeline)}/runs",
                               query={"limit": limit})
        return [Run(self._c, d) for d in docs or []]

    @_aio
    def get_run(self, *, owner: str, pipeline: str, run: str) -> "Run":
        """One run by its id (``1760400000000-0a1b2c``), ``definition`` set while its version exists."""
        return Run(self._c, self._c.request(
            "GET", f"/v1/pipelines/{_seg(owner)}/{_seg(pipeline)}/runs/{_seg(run)}"))


def _run_environment(environment: str | None, clone: str | None):
    """The wire's one ``environment`` field: a name, or ``{"clone": name}``."""
    if environment is not None and clone is not None:
        raise ValueError("pass environment or clone, not both")
    return {"clone": clone} if clone is not None else environment


class Run:
    """A handle on one pipeline run: its fields as of the last answer (``id``, ``number``,
    ``state`` — ``queued``, ``running``, ``success``, ``failure`` or ``cancelled`` — ``jobs`` and
    the rest; ``doc`` is the whole server answer, camelCase as the wire spells it) and the calls
    on it. :meth:`refresh` re-reads it. Each job in ``jobs`` is a dict with ``key``, ``job``,
    ``matrix``, ``needs``, ``state`` (``pending``, ``running``, ``success``, ``failure``,
    ``skipped``, ``cancelled``), ``capsule``, ``startedAtMs``, ``finishedAtMs``, ``exitCode``,
    ``failedStep`` and ``detail``; :meth:`logs` and :meth:`follow` name one by its index or its
    ``key``."""

    def __init__(self, client: Kloudlite, doc: dict):
        self._c = client
        self.doc = doc

    id = property(lambda self: self.doc["id"])
    number = property(lambda self: self.doc.get("number"))
    pipeline = property(lambda self: self.doc.get("pipeline"))
    owner = property(lambda self: self.doc.get("owner"))
    pipeline_version = property(lambda self: self.doc.get("pipelineVersion"))
    definition_sha256 = property(lambda self: self.doc.get("definitionSha256"))
    event = property(lambda self: self.doc.get("event"))
    inputs = property(lambda self: self.doc.get("inputs") or {})
    environment = property(lambda self: self.doc.get("environment"))
    requested_by = property(lambda self: self.doc.get("requestedBy"))
    requested_at_ms = property(lambda self: self.doc.get("requestedAtMs"))
    state = property(lambda self: self.doc.get("state"))
    cancel_requested = property(lambda self: bool(self.doc.get("cancelRequested")))
    started_at_ms = property(lambda self: self.doc.get("startedAtMs"))
    finished_at_ms = property(lambda self: self.doc.get("finishedAtMs"))
    detail = property(lambda self: self.doc.get("detail"))
    jobs = property(lambda self: self.doc.get("jobs") or [])

    def __repr__(self):
        return f"<Run {self.owner}/{self.pipeline}#{self.number} {self.state}>"

    @_aio
    def refresh(self) -> "Run":
        self.doc = self._c.request("GET", self._path())
        return self

    @_aio
    def cancel(self) -> "Run":
        """Ask it to stop: a queued run is cancelled at once, a running one once its worker has
        ended its capsules — :meth:`wait` sees it reach ``cancelled``."""
        self.doc = self._c.request("POST", self._path("/cancel")) or self.doc
        return self

    @_aio
    def wait(self, *, timeout_s: float | None = None, poll_s: float = 5) -> str:
        """Poll every ``poll_s`` until the run has ended and answer its final ``state``;
        TimeoutError past ``timeout_s`` (None waits as long as it takes)."""
        deadline = None if timeout_s is None else time.monotonic() + timeout_s
        while self.state not in _RUN_TERMINAL:
            self.refresh()
            if self.state in _RUN_TERMINAL:
                break
            left = None if deadline is None else deadline - time.monotonic()
            if left is not None and left <= 0:
                raise TimeoutError(f"run {self.id} still {self.state} after {timeout_s} s")
            time.sleep(poll_s if left is None else min(poll_s, left))
        return self.state

    @_aio
    def logs(self, *, job: int | str) -> str:
        """The job's whole log so far (combined stdout and stderr), every page of it. ``job`` is
        its index in ``jobs`` or its ``key`` (``"test (postgres16)"``)."""
        index, offset, out = self._job_index(job), 0, []
        while True:
            page = self._page(index, offset)
            out.append(page.get("data") or "")
            nxt = int(page.get("next") or offset)
            if page.get("complete") or nxt <= offset:
                return "".join(out)
            offset = nxt

    def follow(self, *, job: int | str, poll_s: float = 5):
        """Yield the job's log in chunks as it is written — from the first byte, polling every
        ``poll_s`` while nothing new has landed — and stop once the job has ended and every byte
        was yielded. :meth:`aio_follow` is the same for ``async for``."""
        index, offset = self._job_index(job), 0
        while True:
            page = self._page(index, offset)
            if page.get("data"):
                yield page["data"]
            if page.get("complete"):
                return
            nxt = int(page.get("next") or offset)
            if nxt <= offset:
                time.sleep(poll_s)
            offset = max(offset, nxt)

    async def aio_follow(self, *, job: int | str, poll_s: float = 5):
        """``async for chunk in run.aio_follow(job=…)``: :meth:`follow` with each page read on a
        worker thread and the waits on the event loop."""
        index, offset = self._job_index(job), 0
        while True:
            page = await asyncio.to_thread(self._page, index, offset)
            if page.get("data"):
                yield page["data"]
            if page.get("complete"):
                return
            nxt = int(page.get("next") or offset)
            if nxt <= offset:
                await asyncio.sleep(poll_s)
            offset = max(offset, nxt)

    def _path(self, tail: str = "") -> str:
        return f"/v1/pipelines/{_seg(self.owner)}/{_seg(self.pipeline)}/runs/{_seg(self.id)}{tail}"

    def _page(self, index: int, offset: int) -> dict:
        """``{data, next, complete, state}``: at most a page of the log from byte ``offset``."""
        return self._c.request("GET", self._path(f"/jobs/{index}/logs"), query={"offset": offset})

    def _job_index(self, job: int | str) -> int:
        keys = [j.get("key") for j in self.jobs]
        if isinstance(job, int) and not isinstance(job, bool):
            if not 0 <= job < len(keys):
                raise ValueError(f"run {self.id} has {len(keys)} jobs, no job {job}")
            return job
        if job in keys:
            return keys.index(job)
        raise ValueError(f"run {self.id} has no job {job!r}; its jobs are {keys}")


def _api_error(status: int, raw: bytes) -> ApiError:
    """The error of a non-2xx answer: ``{code, message|error, hint?}``, ``{error}``, or plain text."""
    text = raw.decode(errors="replace").strip()
    try:
        p = json.loads(text)
    except ValueError:
        p = None
    if isinstance(p, dict) and ("error" in p or "code" in p or "message" in p):
        code = p["code"] if isinstance(p.get("code"), str) else None
        hint = p["hint"] if isinstance(p.get("hint"), str) else ERROR_HINTS.get(code) if code else None
        return ApiError(status, str(p.get("message") or p.get("error") or code), code, hint)
    return ApiError(status, text or "request failed")
