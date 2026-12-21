#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""A debug console for a phone that cannot be reached from outside.

The phone's channel app dials this process and holds the connection open; commands come in on a
local unix socket (rsh.py "cmd"), go out on that connection, and the answer comes back the same
way. Nothing on the phone has to be reachable: a phone on a head unit's hotspot, on a group with
no upstream, or on a car's Wi-Fi still answers.

Usage:
    server.py [--port 18080] [--token TOKEN]

The token and the port are what the channel app is configured with; both are printed at start.
"""
import argparse
import json
import os
import select
import socket
import struct
import sys
import threading
import time
import urllib.parse

LOCK = threading.Lock()
# One entry per phone, keyed by the address its channel dialled in from. A phone that reconnects
# replaces its own entry and leaves the others alone; a bare command goes to the one that
# connected last, which is what a single-phone setup has always meant.
PHONES = {}
LAST_IP = None
TOKEN = ""


def log(text):
    print(time.strftime("%H:%M:%S"), text, flush=True)


def parse_hello(line):
    """Split the greeting into its token and the fields describing the handset.

    IDROID-REMOTE <token> [model=..;device=..;android=..;sdk=..;id=..]

    The trailing fields are optional: a channel app built before they existed sends the token
    alone, and that has to keep working - an unrecognised greeting would lock out the phones
    already in the field.
    """
    parts = line.split(" ", 2)
    token = parts[1].strip() if len(parts) > 1 else ""
    fields = {}
    if len(parts) > 2:
        for pair in parts[2].strip().split(";"):
            if "=" in pair:
                name, value = pair.split("=", 1)
                fields[name.strip()] = urllib.parse.unquote(value.strip())
    return token, fields


def who(info, fallback="未知机型"):
    """One phrase naming a phone: what it is, and which one when several are alike."""
    model = info.get("model") or fallback
    version = info.get("android")
    text = model + ("  Android " + version if version else "")
    # The serial number is what a person reads off the handset; the per-install id is the fallback
    # for an app that could not reach its shell, and only its first bytes are worth printing.
    ident = info.get("sn") or (info.get("id") or "")[:8]
    return text + ("  " + ident if ident else "")


def read_line(sock, limit=4096):
    data = b""
    while len(data) < limit:
        ch = sock.recv(1)
        if not ch:
            return None
        if ch == b"\n":
            return data.decode("utf-8", "replace")
        data += ch
    raise IOError("line too long")


def read_exact(sock, count):
    data = b""
    while len(data) < count:
        chunk = sock.recv(count - len(data))
        if not chunk:
            raise IOError("closed")
        data += chunk
    return data


def describe_locked():
    """The connected phones, as a list a person can pick a number from."""
    if not PHONES:
        return "没有已连接的手机\n"
    now = time.time()
    lines = []
    for index, ip in enumerate(sorted(PHONES)):
        entry = PHONES[ip]
        lines.append("%d  %-15s  %-42s 已连接 %4.0f 秒%s"
                     % (index, ip, who(entry.get("info") or {}), now - entry["since"],
                        "  (默认)" if ip == LAST_IP else ""))
    return "\n".join(lines) + "\n"


def pick_locked(target):
    """Resolve a target to one channel: an address, a list index, or a unique prefix.

    None means the one that dialled in last, so a single phone keeps answering without naming it.
    Returns (entry, complaint)."""
    if not PHONES:
        return None, "[channel] 手机未连接\n"
    if target is None or target == "":
        entry = PHONES.get(LAST_IP)
        if entry is None:
            entry = PHONES[sorted(PHONES)[-1]]
        return entry, None
    if target in PHONES:
        return PHONES[target], None
    keys = sorted(PHONES)
    if target.isdigit() and int(target) < len(keys):
        return PHONES[keys[int(target)]], None
    matches = [key for key in keys if key.startswith(target)]
    if len(matches) == 1:
        return PHONES[matches[0]], None
    return None, describe_locked() + "没有匹配 %s 的手机\n" % target


def run_on_phone(command, target=None, timeout=200.0):
    """Send one command and wait for its output. Serialised: a channel runs one at a time."""
    with LOCK:
        entry, complaint = pick_locked(target)
        if entry is None:
            return complaint
        phone = entry["conn"]
        try:
            phone.settimeout(timeout)
            payload = command.encode("utf-8")
            phone.sendall(("CMD %x\n" % len(payload)).encode("ascii"))
            phone.sendall(payload)
            header = read_line(phone)
            if header is None:
                raise IOError("channel closed")
            parts = header.split()
            if len(parts) != 3 or parts[0] != "OUT":
                raise IOError("unexpected answer: %r" % header)
            size = int(parts[2], 16)
            return read_exact(phone, size).decode("utf-8", "replace")
        except Exception as failed:
            log("command failed (%s): %s" % (entry["ip"], failed))
            try:
                phone.close()
            except Exception:
                pass
            PHONES.pop(entry["ip"], None)
            return "[channel] 连接中断 (%s): %s\n" % (entry["ip"], failed)
        finally:
            # Hand the socket back the way the keep-alive loop expects it. That loop decides the
            # link is gone when its peek fails, and a timeout left behind here makes the peek fail
            # on a link that is perfectly healthy - the link then closes seconds after a command
            # that worked, which looks exactly like the phone dropping a good connection.
            try:
                phone.settimeout(None)
            except Exception:
                pass


def serve_phone(conn, addr):
    """One channel app. Only the app holding the token is accepted."""
    global LAST_IP
    ip = addr[0]
    # A phone that is not on this LAN arrives over IPv6. When it reaches a dual-stack listener as
    # an IPv4-mapped address, callers still name it the way --list prints it (-d 192.168.31.5), so
    # the prefix is dropped rather than carried into every comparison.
    if ip.startswith("::ffff:") and "." in ip:
        ip = ip[7:]
    conn.settimeout(30)
    try:
        hello = read_line(conn)
        if hello is None or not hello.startswith("IDROID-REMOTE "):
            conn.close()
            return
        token, identity = parse_hello(hello)
        if TOKEN and token != TOKEN:
            log("rejected %s: wrong token" % (addr,))
            conn.close()
            return
        conn.sendall(b"OK 1\n")
        with LOCK:
            # A phone that dials again replaces its own older link, and only that one: two phones
            # on different addresses are two channels, which is the point of keeping them apart.
            stale = PHONES.get(ip)
            if stale is not None:
                try:
                    stale["conn"].close()
                except Exception:
                    pass
            PHONES[ip] = {"conn": conn, "addr": addr, "since": time.time(), "ip": ip,
                          "info": identity}
            LAST_IP = ip
            count = len(PHONES)
        log("phone connected from %s  %s  (%d connected)" % (addr, who(identity), count))
        # Keep the link open without consuming it: every byte on this socket belongs to
        # run_on_phone, and a recv loop here was eating the answers before they were read.
        conn.settimeout(None)
        while True:
            try:
                ready, _, _ = select.select([conn], [], [], 5)
            except Exception:
                break
            if not ready:
                continue
            try:
                peek = conn.recv(1, socket.MSG_PEEK)
            except Exception:
                break
            if not peek:
                break
            time.sleep(0.05)
    except Exception as failed:
        log("phone link ended: %s" % failed)
    finally:
        with LOCK:
            entry = PHONES.get(ip)
            if entry is not None and entry["conn"] is conn:
                PHONES.pop(ip, None)
            if LAST_IP == ip and PHONES:
                LAST_IP = sorted(PHONES)[-1]
            count = len(PHONES)
        try:
            conn.close()
        except Exception:
            pass
        log("phone disconnected %s (%d left)" % (ip, count))


def serve_local(path):
    """Local console: one request per connection, rsh.py speaks it. TCP on loopback: a unix
    socket here tried to bind before the listener existed and then refused every caller."""
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", 18099))
    server.listen(8)
    while True:
        conn, _ = server.accept()
        try:
            conn.settimeout(5)
            header = read_line(conn)
            if header is None:
                continue
            header = header.strip()
            if header == "list":
                with LOCK:
                    output = describe_locked()
            else:
                # "@<target> <hex length>" names the phone; a bare length keeps the old meaning.
                target = None
                if header.startswith("@"):
                    parts = header[1:].split(" ", 1)
                    target = parts[0]
                    header = parts[1] if len(parts) > 1 else ""
                size = int(header, 16)
                command = read_exact(conn, size).decode("utf-8")
                output = run_on_phone(command, target)
            payload = output.encode("utf-8")
            conn.sendall(("%x\n" % len(payload)).encode("ascii"))
            conn.sendall(payload)
        except Exception as failed:
            log("local request failed: %s" % failed)
        finally:
            try:
                conn.close()
            except Exception:
                pass


def main():
    global TOKEN
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--token", default="")
    parser.add_argument("--socket", default="/tmp/idroid-remote.sock")
    args = parser.parse_args()

    TOKEN = args.token or os.environ.get("IDROID_REMOTE_TOKEN", "")
    if not TOKEN:
        token_file = os.path.expanduser("~/.idroid-remote-token")
        if os.path.exists(token_file):
            TOKEN = open(token_file).read().strip()
        if not TOKEN:
            TOKEN = os.urandom(9).hex()
            with open(token_file, "w") as out:
                out.write(TOKEN + "\n")
            os.chmod(token_file, 0o600)
    print("token:", TOKEN, flush=True)
    print("listening on [::]:%d (dual stack)" % args.port, flush=True)

    threading.Thread(target=serve_local, args=(args.socket,), daemon=True).start()
    # Dual stack: a phone on this LAN arrives over IPv4, one out on another network (or the mobile
    # network) arrives over IPv6. An IPv4-only listener never sees the second kind at all, which is
    # why a phone that reported itself connected never appeared in --list.
    try:
        server = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
        server.bind(("::", args.port))
    except OSError:
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("0.0.0.0", args.port))
    server.listen(4)
    while True:
        conn, addr = server.accept()
        threading.Thread(target=serve_phone, args=(conn, addr), daemon=True).start()


if __name__ == "__main__":
    main()
