#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run one command through a phone's debug channel.

    rsh.py "run-as dev.idroid.panel.fork cat files/radio.log" > radio.log
    rsh.py --list
    rsh.py -d 192.168.31.5 "getprop ro.product.model"

Talks to server.py over its local socket. With more than one phone connected, -d picks one by
address, by the index --list prints, or by a unique prefix; without it the phone that connected
last answers, which is what a single-phone setup has always done.
"""
import os
import socket
import sys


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


def talk(command, target=None, header=None):
    host = os.environ.get("IDROID_REMOTE_LOCAL", "127.0.0.1")
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.settimeout(240)
    sock.connect((host, 18099))
    payload = command.encode("utf-8")
    if header is None:
        header = "@%s %x" % (target, len(payload)) if target else "%x" % len(payload)
    sock.sendall((header + "\n").encode("ascii"))
    if not header.startswith("list"):
        sock.sendall(payload)
    header = read_line(sock)
    if header is None:
        print("[no answer]", file=sys.stderr)
        return 1
    output = read_exact(sock, int(header, 16))
    sys.stdout.buffer.write(output)
    sys.stdout.buffer.flush()
    return 0


def main():
    args = sys.argv[1:]
    if args and args[0] in ("-l", "--list"):
        return talk("", None, header="list")
    target = None
    while args and args[0] in ("-d", "--device"):
        if len(args) < 2:
            print("usage: rsh.py [-d <addr|index|prefix>] <command>", file=sys.stderr)
            return 2
        target = args[1]
        args = args[2:]
    if not args:
        print("usage: rsh.py [-d <addr|index|prefix>] <command>", file=sys.stderr)
        return 2
    return talk(" ".join(args), target)


if __name__ == "__main__":
    sys.exit(main())
