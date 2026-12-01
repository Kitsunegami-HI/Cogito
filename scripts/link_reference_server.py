#!/usr/bin/env python3
"""Cogito link reference server: the agent side of docs/link-protocol.md (link v1).

Cogito, the Minecraft mod, dials out to a WebSocket server like this one. This server checks the
token before the upgrade, runs the handshake, prints and acknowledges the mod's events (keeping
track of what it processed across restarts, deduplicated by (epoch, seq) per instance) and calls
the mod's tools from a console. It also reconciles goal outcomes as §5.5 asks: one outcome can
arrive as a goal_end event, as a row of summary.ended and in a get_goal answer, so each is handled
once, by goal_id, and remembered across restarts. Handling an outcome saves it together with a
pending wake for the session that set the goal; a separate task runs the wakes, off the read and
handshake paths, and marks each done only once it has run, so neither a failed wake nor a restart
loses one. Use it to test the link without an agent framework, or as a template for an adapter.
The JSON-RPC is written by hand on purpose; MCP SDK types would work as well.

    pip install "websockets>=15"                       # Python 3.9+
    python link_reference_server.py --token <secret>   # serves ws://127.0.0.1:6230/cogito
    python link_reference_server.py --token <secret> --cert cert.pem --key key.pem   # wss://

Enter the same URL and token in Cogito's link settings (COGITO_LINK_TOKEN can replace --token).
Console commands go to the newest connection, or to the one named by @<instance-id> <command>:
    list                      tools/list
    call <tool> [json-args]   tools/call, e.g.  call get_goal {"ref": "t-1"}
    goal <ref> <text...>      set_goal (sending the same ref again is a safe retry)
    amend <ref> <text...>     amend_goal
    cancel [ref]              cancel that goal, or every goal the player did not set
    status                    get_status
    shot [max_edge] [format]  get_screenshot; the image is saved in --state-dir
    notify <text...>          cogito/notify, a local hint line in the game (needs the goals scope)
    blueprint <name> <file> [overwrite]
                              put_blueprint: reads the .nbt/.litematic/.schem/.schematic/.txt file
                              here and sends it base64-encoded (needs the blueprints scope)
    instances, help, quit
--script FILE runs the commands in FILE once the first instance is ready, then exits 0, or 1 on
a bad line or a failed expect. Scripts may also use `wait <seconds>` and `expect <kind>
[timeout]`, which waits (default 30 s) for an event of that kind after the previous match.
"""
import argparse
import asyncio
import base64
import hashlib
import hmac
import json
import logging
import os
import re
import ssl
import sys
import threading
import time
from pathlib import Path

from websockets.asyncio.server import ServerConnection, serve
from websockets.exceptions import ConnectionClosed

SUBPROTOCOL, MCP_VERSION = "cogito.v1", "2025-06-18"
MAX_MESSAGE = 8 * 1024 * 1024  # our receive limit, declared to the mod as max_frame_bytes (§2.3)
INSTANCE_ID = re.compile(r"ci-[a-z0-9]{10}")  # §2.2; checking it also keeps file names safe
SEEN_WINDOW = 4096  # recent (epoch, seq) pairs kept for dedupe; the mod retains at most 256 + 1024 events
INIT_TIMEOUT = 30  # s; while the game is busy, Cogito's initialize result can take some 20 s (§3)
WAKE_RETRY = 30  # s before a wake that failed is tried again
KEY_FIELDS = {  # data fields printed per event kind (§5.2); other kinds print all of data
    "goal_start": "ref text horizon source resumed", "goal_state": "ref state",
    "goal_end": "ref status by result spent_usd steps_done", "plan": "ref summary",
    "step_end": "ref index total status summary", "control": "control human_locked reason",
    "death": "cause message dimension pos", "world": "state key kind",
    "status": "control human_locked phase queued", "damage": "amount health from",
    "chat": "text", "guard": "text", "gap": "from_seq to_seq count kinds reason"}
OUTCOMES_WINDOW = 4096  # goal ids whose outcome was handled, kept so that repeats are skipped


def log(text):
    print(time.strftime("%H:%M:%S"), text)


def dig(value, *keys):
    """Nested dict lookup that yields None instead of raising on missing keys or wrong types."""
    for key in keys:
        value = value.get(key) if isinstance(value, dict) else None
    return value


def short(value, limit=120):
    text = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)
    return text if len(text) <= limit else text[:limit - 3] + "..."


class CallFailed(Exception):
    """A JSON-RPC error reply, or the connection closed before one came (§4.2).

    An error does not always mean the call did not run. Cogito's own codes carry error.data.kind:
    not_initialized and busy did not run, too_large ran but only read, deadline either never
    started or was a read that got stopped. After -32603, a dropped connection or our own timeout,
    a call that changes goals may have taken effect: resend set_goal only with the same ref, and
    ask get_goal before resending cancel or amend_goal (amend_goal is not idempotent).
    """

    def __init__(self, text, code=None, kind=None):
        super().__init__(text)
        self.code, self.kind = code, kind


class CommandError(Exception):
    """A malformed console or script line, or a failed `expect`."""


class Link:
    """One WebSocket connection from one Cogito instance."""

    def __init__(self, hub, ws, iid):
        self.hub, self.ws, self.iid, self.state = hub, ws, iid, hub.state(iid)
        self.next_id, self.pending = 0, {}  # pending: request id -> Future for its reply
        self.closed = self.ready = False
        self.info = {}  # capabilities.experimental["cogito.link"] of the initialize result
        self.acked = self.state["ack_seq"]  # what the mod knows we processed (§3.1 ack_seq)

    async def send(self, message):
        try:
            await self.ws.send(json.dumps(message, ensure_ascii=False))
        except ConnectionClosed:
            pass  # the read loop notices too, and fails the pending requests

    async def notify(self, method, params=None):
        await self.send({"jsonrpc": "2.0", "method": method, "params": params or {}})

    async def request(self, method, params, timeout):
        """Return the result; raise CallFailed, or asyncio.TimeoutError after `timeout` s."""
        if self.closed:
            raise CallFailed(f"{self.iid} is disconnected")
        self.next_id += 1
        rid, reply = self.next_id, asyncio.get_running_loop().create_future()
        self.pending[rid] = reply  # register before writing: the reply may beat send() back
        try:
            await self.send({"jsonrpc": "2.0", "id": rid, "method": method, "params": params})
            return await asyncio.wait_for(reply, timeout)
        except asyncio.TimeoutError:
            if method != "initialize":  # as in MCP, ask the mod to stop (never for initialize)
                await self.notify("notifications/cancelled", {"requestId": rid, "reason": "timeout"})
            raise
        finally:
            self.pending.pop(rid, None)

    async def read_loop(self):
        acker = asyncio.create_task(self.ack_loop())
        try:
            async for frame in self.ws:  # one frame at a time, in order (§9)
                try:
                    await self.on_frame(frame)
                except Exception:  # a frame nobody foresaw must not take the link down
                    logging.exception("%s: failed to handle a frame", self.iid)
        except ConnectionClosed:
            pass
        finally:
            self.closed = True
            acker.cancel()
            for reply in self.pending.values():  # fail waiting requests now, not at their timeout
                if not reply.done():
                    reply.set_exception(CallFailed(f"{self.iid} disconnected"))

    async def on_frame(self, frame):
        try:
            msg = json.loads(frame) if isinstance(frame, str) else None  # v1 has no binary frames
        except ValueError:
            msg = None
        method, rid, error = dig(msg, "method"), dig(msg, "id"), dig(msg, "error")
        if not isinstance(msg, dict):
            log(f"! {self.iid}: ignored a frame that is not a JSON object: {short(str(frame))}")
        elif isinstance(method, str) and "id" in msg:  # Cogito never sends requests (§1)
            log(f"! {self.iid}: unexpected request {short(method, 40)!r} from the mod")
            answer = {"result": {}} if method == "ping" else {
                "error": {"code": -32601, "message": "Method not found"}}
            await self.send({"jsonrpc": "2.0", "id": rid, **answer})
        elif method == "cogito/event" and isinstance(msg.get("params"), dict):
            await self.on_event(msg["params"])
        elif method is not None:
            log(f"! {self.iid}: ignored notification {short(frame)}")
        elif type(rid) in (int, str) and rid in self.pending and ("result" in msg or "error" in msg):
            reply = self.pending.pop(rid)
            if reply.done():  # it timed out a moment ago
                pass
            elif "error" in msg:  # branch on error.data.kind, not on the number alone
                code, kind = dig(error, "code"), dig(error, "data", "kind")
                label = f"error {code}" + (f" ({kind})" if isinstance(kind, str) else "")
                reply.set_exception(CallFailed(f"{label}: {dig(error, 'message')}", code, kind))
            else:
                reply.set_result(msg["result"])
        else:
            log(f"! {self.iid}: ignored a stray reply or a malformed message: {short(frame)}")

    async def on_event(self, event):
        seq, kind, epoch = event.get("seq"), event.get("kind"), event.get("epoch")
        if type(seq) is not int or not isinstance(kind, str):
            return log(f"! {self.iid}: ignored an event without int seq and str kind: {short(event)}")
        # Dedupe by (instance_id, epoch, seq): re-sends keep both epoch and seq (§5.4), while a seq
        # used again after Cogito lost or rolled back its link state comes with another epoch.
        if self.hub.seen(self.iid, epoch, seq):
            log(f"[{seq}] {kind}: duplicate of an event already processed, skipped")
        else:
            self.hub.show_event(self.iid, seq, kind, event)
            if kind == "goal_end":  # the outcome may have come already, through summary.ended or get_goal
                self.hub.outcome(self.iid, dig(event, "data"), "goal_end")
            self.hub.record(self.iid, event)  # processed = printed and logged
        if event.get("durable") is True:  # durable events are acked at once, others by ack_loop
            await self.send_ack()

    async def ack_loop(self):
        while True:  # volatile events are acked at most once a second
            await asyncio.sleep(1)
            await self.send_ack()

    async def send_ack(self):
        """cogito/ack is cumulative (§5.3): it names the highest seq processed so far."""
        if self.state["ack_seq"] != self.acked:
            self.acked = self.state["ack_seq"]
            await self.notify("cogito/ack", {"seq": self.acked})

    async def handshake(self):
        """§3: the server speaks first; Cogito closes with 4008 after 10 s without initialize.

        The reply can take a while: describing the game waits on its client thread, up to some
        20 s when the game is busy (saving a world, say), hence the generous timeout."""
        caps = {"v": 1, "ack_seq": self.acked, "max_frame_bytes": MAX_MESSAGE}
        if self.hub.events is not None:  # leaving it out subscribes to every kind (§3.1)
            caps["events"] = self.hub.events
        try:
            result = await self.request("initialize", {
                "protocolVersion": MCP_VERSION, "capabilities": {"experimental": {"cogito.link": caps}},
                "clientInfo": {"name": "cogito-link-reference-server", "version": "1.0"}}, INIT_TIMEOUT)
        except (CallFailed, asyncio.TimeoutError) as exc:
            log(f"! {self.iid}: initialize failed: {str(exc) or f'no reply within {INIT_TIMEOUT} s'}")
            return await self.ws.close(1002, "initialize failed")
        info = dig(result, "capabilities", "experimental", "cogito.link")
        if not isinstance(info, dict) or info.get("v") != 1:
            log(f"! {self.iid}: no cogito.link v1 in the initialize result: {short(result)}")
            return await self.ws.close(4010, "link protocol v1 required")
        self.info = info
        self.hub.show_summary(self)
        # Reconcile (§5.5) before the replay: outcomes listed here are recorded now, with their
        # wakes queued for the wake task, so a goal_end replayed next is skipped as a repeat. This
        # only saves and queues; nothing slow runs before notifications/initialized. A real adapter
        # also asks get_goal about the refs it still waits on that appear nowhere in the summary
        # (or all of them when summary.unavailable is true): their outcome is unknown.
        self.hub.reconcile(self.iid, dig(info, "summary", "ended"))
        await self.notify("notifications/initialized")
        self.ready = True
        self.hub.ready.set()


class Hub:
    """Server-wide state: settings, persisted state per instance, the registry, the console."""

    def __init__(self, args):
        self.args, self.token, self.root = args, args.token.encode(), Path(args.state_dir)
        self.allow = {s.strip() for s in args.allow.split(",")} if args.allow else None
        self.events = [s.strip() for s in args.events.split(",") if s.strip()] if args.events else None
        self.root.mkdir(parents=True, exist_ok=True)
        self.states, self.links = {}, {}  # by instance id; links are in connection order
        self.ready = asyncio.Event()  # set once the first instance finishes the handshake
        self.kinds, self.cursor, self.new_event = [], 0, asyncio.Event()  # for `expect`
        self.wakes = asyncio.Queue()  # (instance id, goal id) of pending wakes, for wake_loop
        for path in sorted(self.root.glob("state-*.json")):  # wakes a restart interrupted run again
            iid = path.name[len("state-"):-len(".json")]
            if INSTANCE_ID.fullmatch(iid):
                for gid in self.state(iid)["wakes"]:
                    self.wakes.put_nowait((iid, gid))

    # Persistence: state-<id>.json keeps the highest processed seq (sent as ack_seq next time),
    # recent (epoch, seq) pairs for dedupe, the goal ids whose outcome was handled and the wakes
    # not yet done; events-<id>.jsonl logs every processed event.
    def state(self, iid):
        if iid not in self.states:
            path = self.root / f"state-{iid}.json"
            saved = json.loads(path.read_text("utf-8")) if path.exists() else {}
            seen = set()
            for item in saved.get("seen", []):  # [epoch, seq] pairs; a bare seq from older files
                if type(item) is int:  # matches that seq in any epoch, as the older dedupe did
                    seen.add((None, item))
                elif isinstance(item, list) and len(item) == 2 and type(item[1]) is int:
                    seen.add((item[0] if isinstance(item[0], str) else None, item[1]))
            wakes = saved.get("wakes") if isinstance(saved.get("wakes"), dict) else {}
            self.states[iid] = {"ack_seq": saved.get("ack_seq"), "seen": seen,
                                "outcomes": dict.fromkeys(saved.get("outcomes", [])),  # an ordered set
                                "wakes": wakes}  # goal id -> {"goal", "source", "quiet"}
        return self.states[iid]

    def save(self, iid):
        st = self.state(iid)
        tmp = self.root / f"state-{iid}.json.tmp"
        tmp.write_text(json.dumps({"ack_seq": st["ack_seq"],
                                   "seen": [list(key) for key in sorted(st["seen"], key=lambda k: k[1])],
                                   "outcomes": list(st["outcomes"]), "wakes": st["wakes"]},
                                  ensure_ascii=False), "utf-8", errors="replace")
        os.replace(tmp, self.root / f"state-{iid}.json")  # atomic: old or new, never half

    def seen(self, iid, epoch, seq):
        """Whether this event was processed before: same epoch and seq (§5.4)."""
        seen = self.state(iid)["seen"]
        return (epoch if isinstance(epoch, str) else None, seq) in seen or (None, seq) in seen

    def record(self, iid, event):
        """Persist a processed event, its log line first and then its seq; acks come after."""
        with open(self.root / f"events-{iid}.jsonl", "a", encoding="utf-8", errors="replace") as out:
            out.write(json.dumps(event, ensure_ascii=False) + "\n")
            if event.get("durable") is True:  # once acked, the mod deletes it: be sure it is on disk
                out.flush()
                os.fsync(out.fileno())
        st, seq, epoch = self.state(iid), event["seq"], event.get("epoch")
        st["seen"].add((epoch if isinstance(epoch, str) else None, seq))
        if len(st["seen"]) > SEEN_WINDOW:  # keep the newest by seq
            st["seen"] = set(sorted(st["seen"], key=lambda k: k[1])[-SEEN_WINDOW:])
        st["ack_seq"] = seq if st["ack_seq"] is None else max(st["ack_seq"], seq)
        self.save(iid)
        self.kinds.append(event["kind"])
        self.new_event.set()

    def outcome(self, iid, goal, source, quiet=False):
        """Handle a goal's outcome once, by goal_id (§5.5); True if it was new. Saved before any ack.

        goal_end, a row of summary.ended and an ended get_goal or set_goal answer can all carry the
        same outcome, for example a goal that ended while the link was down: it is listed in
        summary.ended at the handshake and then replayed as goal_end. The outcome and its wake are
        saved in one step and the wake is queued; wake_loop runs it. quiet only shortens the log."""
        gid = dig(goal, "goal_id") or dig(goal, "id")
        if not isinstance(gid, str):
            return False
        st = self.state(iid)
        outcomes = st["outcomes"]
        if gid in outcomes:
            log(f"goal {gid}: duplicate outcome (from {source}), skipped")
            return False
        outcomes[gid] = None
        while len(outcomes) > OUTCOMES_WINDOW:
            outcomes.pop(next(iter(outcomes)))
        st["wakes"][gid] = {"goal": goal, "source": source, "quiet": quiet}
        self.save(iid)
        self.wakes.put_nowait((iid, gid))
        if not quiet:
            log(f"goal {gid} ref={dig(goal, 'ref')} ended: {dig(goal, 'status')} (from {source})")
        return True

    async def wake_loop(self):
        """Runs the pending wakes one by one, away from the read loop and the handshake, and marks
        each done only after it ran; one that fails is tried again later."""
        while True:
            iid, gid = await self.wakes.get()
            st = self.state(iid)
            pending = st["wakes"].get(gid)
            if pending is None:  # done already (queued twice)
                continue
            try:
                await self.wake(iid, gid, pending)
            except Exception:
                logging.exception("%s: the wake for goal %s failed; trying again in %d s", iid, gid, WAKE_RETRY)
                asyncio.get_running_loop().call_later(WAKE_RETRY, self.wakes.put_nowait, (iid, gid))
                continue
            st["wakes"].pop(gid, None)
            self.save(iid)

    async def wake(self, iid, gid, pending):
        """A real adapter wakes the session that set the goal here (found by its ref, keyed by
        (instance_id, ref)) and returns once that is done; raising leaves the wake pending."""
        if not pending.get("quiet"):
            log(f"  goal {gid}: woke the session for ref={dig(pending, 'goal', 'ref')}")

    def reconcile(self, iid, ended):
        """summary.ended at the handshake: new outcomes are handled, repeats skipped in one line.
        Every new one gets its wake; only the log lines stop after the fifth."""
        rows = [row for row in ended if isinstance(row, dict)] if isinstance(ended, list) else []
        known = self.state(iid)["outcomes"]
        repeats = sum(1 for row in rows if row.get("id") in known)
        fresh = [row for row in rows if row.get("id") not in known]
        for number, row in enumerate(fresh):
            self.outcome(iid, row, "summary.ended", quiet=number >= 5)
        if len(fresh) > 5:
            log(f"... and {len(fresh) - 5} more outcomes from summary.ended, woken without a line each")
        if repeats:
            log(f"summary.ended: {repeats} outcome(s) handled before: duplicate outcome, skipped")

    def process_request(self, conn, request):
        """Authenticate before the 101 (§2.2); returning a response rejects the upgrade."""
        def header(name):  # a missing or repeated header counts as absent
            values = request.headers.get_all(name)
            return values[0] if len(values) == 1 else ""

        scheme, _, token = header("Authorization").partition(" ")
        token, iid = token.strip().encode("utf-8", "surrogateescape"), header("X-Cogito-Instance")
        if request.path.split("?", 1)[0] != self.args.path:
            status, why = 404, "no such path"
        elif scheme.lower() != "bearer" or not hmac.compare_digest(token, self.token):
            status, why = 401, "wrong or missing token"
        elif not INSTANCE_ID.fullmatch(iid):
            status, why = 400, "missing or malformed X-Cogito-Instance"
        elif self.allow is not None and iid not in self.allow:
            status, why = 403, f"instance {iid} is not allowed"
        else:  # websockets then selects cogito.v1, or answers 400 if the client did not offer it
            return None
        # A server on the internet should also answer repeated failures with 429 + Retry-After.
        log(f"! {conn.remote_address[0]}: upgrade rejected with {status}, {why}")
        response = conn.respond(status, why + "\n")
        if status == 401:
            response.headers["WWW-Authenticate"] = "Bearer"
        return response

    async def handler(self, ws: ServerConnection):
        iid = ws.request.headers["X-Cogito-Instance"]  # already validated by process_request
        link, old = Link(self, ws, iid), self.links.pop(iid, None)
        self.links[iid] = link  # (re)inserted last: the newest connection is the default target
        agent = ", ".join(ws.request.headers.get_all("User-Agent")) or "no User-Agent"
        log(f"{iid} connected from {ws.remote_address[0]} ({agent})")
        if old is not None:  # one link per instance: the newcomer wins, the old one gets 4003 (§9)
            log(f"{iid}: closing its previous connection with 4003")
            # Not awaited: a dead peer would stall us for close_timeout. (`old` keeps the task alive.)
            old.closing = asyncio.create_task(old.ws.close(4003, "replaced by a newer connection"))
        reader = asyncio.create_task(link.read_loop())
        try:
            await link.handshake()
            await reader
        finally:
            reader.cancel()
            if self.links.get(iid) is link:  # unless a newer connection has taken the slot
                del self.links[iid]
            log(f"{iid} disconnected, close code {ws.close_code} {ws.close_reason or ''}".rstrip())

    def show_event(self, iid, seq, kind, event):
        data = event.get("data") if isinstance(event.get("data"), dict) else {}
        head = f"{iid} [{seq}]" if len(self.links) > 1 else f"[{seq}]"
        if kind == "gap":  # the mod dropped durable events unsent: reconcile goals (§5.5), tell the user
            count, kinds, first = data.get("count"), data.get("kinds"), data.get("from_seq")
            what = f"{count} durable events" if type(count) is int else "durable events (how many is unknown)"
            if isinstance(kinds, dict) and kinds:
                what += " (" + ", ".join(f"{k} {v}" for k, v in kinds.items()) + ")"
            span = f"in {first}..{data.get('to_seq')}" if first is not None else f"up to {data.get('to_seq')}"
            return log(f"{'!' * 72}\n{head} GAP: {what} {span} were lost ({data.get('reason')})\n{'!' * 72}")
        names = KEY_FIELDS[kind].split() if kind in KEY_FIELDS else list(data)
        fields = {k: short(v, 80) if isinstance(v, str) else v for k, v in data.items() if k in names}
        line, untrusted = f"{head} {kind} {short(fields, 240)}", event.get("untrusted")
        if isinstance(untrusted, list) and untrusted:  # JSON Pointers at third-party text (§5.1)
            line += f" (untrusted: {', '.join(map(str, untrusted))})"
        log(line)

    def show_summary(self, link):
        info, s = link.info, link.info.get("summary")
        s = s if isinstance(s, dict) else {}
        log(f"{link.iid} ready: {info.get('name') or '(no name)'}, Cogito {info.get('mod_version')}, "
            f"Minecraft {info.get('minecraft')}, epoch {info.get('epoch')}, scopes {info.get('scopes')}")
        log(f"  resume {short(info.get('resume'))}, our ack_seq {json.dumps(link.acked)}; "
            f"control {s.get('control')}, phase {s.get('phase')!r}")
        if s.get("unavailable") is True:  # a placeholder: empty lists mean unknown, not nothing (§3.2)
            log("  the game could not describe itself just now: goals and outcomes unknown; ask get_goal")
        for title in ("goals", "ended"):
            items = s.get(title) if isinstance(s.get(title), list) else []
            log(f"  summary.{title}: {len(items) or 'none'}")
            for g in items[:5]:
                log(f"    {dig(g, 'id')} ref={dig(g, 'ref')} {dig(g, 'state') or dig(g, 'status')} "
                    f"{short(dig(g, 'text') or dig(g, 'ended_at') or '', 60)}")
            if len(items) > 5:
                log(f"    ... and {len(items) - 5} more")

    async def expect(self, kind, timeout):
        """True once an event of `kind` is processed after the previous match; False on timeout."""
        deadline = time.monotonic() + timeout
        while kind not in self.kinds[self.cursor:]:
            self.new_event.clear()
            try:
                await asyncio.wait_for(self.new_event.wait(), deadline - time.monotonic())
            except asyncio.TimeoutError:
                return False
        self.cursor += self.kinds[self.cursor:].index(kind) + 1
        return True

    async def command(self, line):
        """Run one console or script line; return False on quit. Raises CommandError."""
        target, line = None, line.strip()
        if line.startswith("@"):
            target, _, line = line[1:].partition(" ")
        cmd, _, rest = line.strip().partition(" ")
        word, _, tail = rest.strip().partition(" ")
        rest, tail = rest.strip(), tail.strip()
        link = self.links.get(target) if target else next(reversed(self.links.values()), None)
        try:
            if cmd == "quit":
                return False
            if cmd == "help":
                print(__doc__)
            elif cmd == "instances":
                for iid, each in self.links.items():
                    mark = "*" if each is link else " "
                    log(f"{mark} {iid} {each.info.get('name') or '-'} ready={each.ready}")
                if not self.links:
                    log("no instance is connected")
            elif cmd == "wait":
                await asyncio.sleep(float(rest))
            elif cmd == "expect":
                timeout = float(tail or 30)
                if not word:
                    raise CommandError("usage: expect <kind> [timeout]")
                if not await self.expect(word, timeout):
                    raise CommandError(f"expect {word}: nothing arrived within {timeout:g} s")
                log(f"expect {word}: ok")
            elif cmd not in ("list", "call", "goal", "amend", "cancel", "status", "shot", "notify", "blueprint"):
                if cmd and not cmd.startswith("#"):
                    raise CommandError(f"unknown command {cmd!r}; try help")
            elif link is None or not link.ready:
                log(f"! no ready connection{' for ' + target if target else ''}")
            else:
                await self.tool_command(link, cmd, rest, word, tail)
        except ValueError as exc:  # float(), int() or json.loads() on the arguments
            raise CommandError(f"{cmd}: bad arguments ({exc})") from None
        except CallFailed as exc:
            log(f"! {exc}")
        except asyncio.TimeoutError:
            log("! no reply in time; sent notifications/cancelled")
        return True

    async def tool_command(self, link, cmd, rest, word, tail):
        if cmd == "list":
            cursor = None
            while True:  # follow MCP pagination, should the list ever be paged
                result = await link.request("tools/list", {"cursor": cursor} if cursor else {}, 10)
                tools = dig(result, "tools")
                for tool in tools if isinstance(tools, list) else []:
                    print(f"  {dig(tool, 'name')}: {short(dig(tool, 'description') or '', 90)}")
                if not isinstance(cursor := dig(result, "nextCursor"), str):
                    return
        if cmd == "notify":
            if not 0 < len(rest.encode("utf-16-le")) // 2 <= 500:  # the mod shows at most 500 UTF-16 code units (§8)
                raise CommandError("usage: notify <text of 1 to 500 characters>")
            return await link.notify("cogito/notify", {"text": rest})
        if cmd == "call":
            name, args = word, json.loads(tail or "{}")
        elif cmd == "blueprint":
            # The adapter reads the file and encodes it: a blueprint's bytes never pass through a model.
            path_text, _, flag = tail.rpartition(" ") if tail.endswith(" overwrite") else (tail, "", "")
            path = Path(path_text.strip().strip('"'))
            fmt = path.suffix.lower().lstrip(".")
            if not word or not path.is_file() or fmt not in ("nbt", "litematic", "schem", "schematic", "txt"):
                raise CommandError("usage: blueprint <name> <file .nbt|.litematic|.schem|.schematic|.txt> [overwrite]")
            name, args = "put_blueprint", {"name": word, "format": fmt,
                                           "data": base64.b64encode(path.read_bytes()).decode("ascii")}
            if flag == "overwrite":
                args["overwrite"] = True
        elif cmd in ("goal", "amend"):
            name, args = "set_goal" if cmd == "goal" else "amend_goal", {"ref": word, "text": tail}
        elif cmd == "cancel":
            name, args = "cancel", {"ref": rest} if rest else {}
        elif cmd == "status":
            name, args = "get_status", {}
        else:  # shot [max_edge] [format]
            name, parts = "get_screenshot", rest.split()
            args = {"max_edge": int(parts[0])} if parts else {}
            if len(parts) > 1:
                args["format"] = parts[1]
        if not name or not isinstance(args, dict) or (cmd in ("goal", "amend") and not tail):
            raise CommandError(f"{cmd}: missing or bad arguments; try help")
        # _meta.deadline_ms counts from when Cogito receives the call. Past it, a call still queued
        # never runs and a read is stopped, both answered -31004 (data.kind "deadline"); set_goal,
        # amend_goal and cancel run to their end once started. Our own timeout, a little longer,
        # only catches a mod that never answers at all.
        params = {"name": name, "arguments": args, "_meta": {"deadline_ms": 30000}}
        result = await link.request("tools/call", params, 35)
        if dig(result, "isError") is True:
            log(f"{name}: isError, so the call ran but the game refused or failed it:")
        elif name in ("get_goal", "set_goal") and dig(result, "structuredContent", "state") == "ended":
            self.outcome(link.iid, result["structuredContent"], name)
        content = dig(result, "content")
        for block in content if isinstance(content, list) else []:
            if dig(block, "type") == "text":
                print(block.get("text"))
            elif dig(block, "type") != "image":
                print(f"({short(block, 80)})")
            else:  # an image: save it, under a file name that never comes from the peer
                try:
                    data = base64.b64decode(block["data"], validate=True)
                except (KeyError, TypeError, ValueError):
                    log("! ignored an image block without valid base64 data")
                    continue
                ext = {"image/jpeg": "jpg", "image/png": "png"}.get(str(block.get("mimeType")), "bin")
                path = self.root / f"shot-{link.iid}-{int(time.time() * 1000)}.{ext}"
                path.write_bytes(data)
                print(f"image {block.get('mimeType')}: {path.resolve()} ({len(data):,} bytes)")
        if not content and dig(result, "structuredContent") is not None:
            print(short(result["structuredContent"], 4000))


async def console(hub):
    """Interactive mode. A thread reads stdin, as asyncio cannot read the Windows console."""
    loop, lines = asyncio.get_running_loop(), asyncio.Queue()

    def read_stdin():
        for line in iter(sys.stdin.readline, ""):
            loop.call_soon_threadsafe(lines.put_nowait, line)
            if line.strip() == "quit":
                return
        loop.call_soon_threadsafe(lines.put_nowait, None)  # end of input

    threading.Thread(target=read_stdin, daemon=True).start()
    log("type help for the commands")
    while (line := await lines.get()) is not None:
        try:
            if not await hub.command(line):
                return 0
        except CommandError as exc:
            log(f"! {exc}")
        except Exception:
            logging.exception("command failed")
    log("stdin is closed; serving until Ctrl+C")
    await asyncio.Event().wait()


async def run_script(hub, lines):
    log("script: waiting for the first instance to finish the handshake")
    await hub.ready.wait()
    for number, line in enumerate(lines, 1):
        if line.strip() and not line.strip().startswith("#"):
            log(f"script:{number}> {line.strip()}")
            try:
                if not await hub.command(line):
                    break
            except CommandError as exc:
                log(f"! script line {number}: {exc}")
                return 1
    return 0


# TLS pinning (§6.3). Cogito also connects with ws:// beyond this machine, unencrypted, if the
# player chooses to; wss:// keeps the token and the messages private. For a
# self-signed certificate the player pastes the fingerprint printed at startup into the link
# settings; in the TLS handshake the mod hashes the certificate the server presents, SHA-256 over
# its DER bytes (in Java, MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())),
# and goes on only on a match. With a pin set no other certificate is accepted, CA-signed or not,
# so a renewed certificate must be pinned again. To make one for testing:
#   openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 825 -subj /CN=agent
#     -keyout key.pem -out cert.pem -addext subjectAltName=DNS:agent.example.com
def fingerprint(cert_file):
    """SHA-256 of the first (leaf) certificate's DER bytes, as lowercase hex without colons."""
    pem = Path(cert_file).read_text("ascii", "replace")
    block = re.search(r"-----BEGIN CERTIFICATE-----.+?-----END CERTIFICATE-----", pem, re.S)
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(block.group(0))).hexdigest() if block else "?"


def one_line_handshake_errors(record):
    """websockets logs a traceback when a client fails the handshake, e.g. without cogito.v1.
    That is the client's mistake, not a crash, so keep it to one line."""
    if record.exc_info and record.getMessage() == "opening handshake failed":
        record.msg, record.args = f"opening handshake failed: {record.exc_info[1]}", ()
        record.exc_info = record.exc_text = None
    return True


def parse_args():
    p = argparse.ArgumentParser(description="Cogito link reference server; see the module docstring.")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=6230)
    p.add_argument("--path", default="/cogito")
    p.add_argument("--token", default=os.environ.get("COGITO_LINK_TOKEN"),
                   help="shared secret; default $COGITO_LINK_TOKEN, which keeps it out of process lists")
    p.add_argument("--allow", help="comma-separated instance ids; any other instance gets 403")
    p.add_argument("--state-dir", default="link_state", help="acks, dedupe state, event log, images")
    p.add_argument("--script", help="run the commands in this file instead of stdin, then exit")
    p.add_argument("--events", help="comma-separated event kinds to subscribe to (default: all)")
    p.add_argument("--cert", help="PEM certificate (chain) to serve wss://, with --key")
    p.add_argument("--key", help="PEM private key for --cert")
    args = p.parse_args()
    args.token = (args.token or "").strip()
    if not args.token or bool(args.cert) != bool(args.key):
        p.error("needs a token (--token or COGITO_LINK_TOKEN), and --cert and --key together")
    return args


async def main(args):
    script = Path(args.script).read_text("utf-8-sig").splitlines() if args.script else None
    hub, tls = Hub(args), None
    waker = asyncio.create_task(hub.wake_loop())
    if args.cert:
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(args.cert, args.key)
    # compression=None: the mod's JDK client does not negotiate permessage-deflate (§2.2).
    # ping_interval and ping_timeout keep websockets' 20 s defaults, as §7 suggests.
    async with serve(hub.handler, args.host, args.port, process_request=hub.process_request,
                     subprotocols=[SUBPROTOCOL], max_size=MAX_MESSAGE, compression=None, ssl=tls):
        log(f"listening on {'wss' if tls else 'ws'}://{args.host}:{args.port}{args.path}, "
            f"state in {hub.root.resolve()}")
        if tls:
            log(f"certificate SHA-256 fingerprint, to pin in Cogito: {fingerprint(args.cert)}")
        code = await (run_script(hub, script) if script is not None else console(hub))
        log("shutting down; open links are closed with 1001")
    waker.cancel()  # wakes still pending stay saved and run at the next start
    return code


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):  # never die on a character the console cannot show
        sys.stdout.reconfigure(errors="backslashreplace", line_buffering=True)
    logging.basicConfig(stream=sys.stdout, format="%(asctime)s ! %(name)s: %(message)s",
                        datefmt="%H:%M:%S")
    logging.getLogger().handlers[0].addFilter(one_line_handshake_errors)
    try:
        sys.exit(asyncio.run(main(parse_args())))
    except KeyboardInterrupt:
        sys.exit(130)
