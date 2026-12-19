#!/usr/bin/env python3
"""Small Sirit/Visy client emulator for testing an RFID reader.

The command connection is opened first (default port 50007), followed by the
event connection (default port 50008).  Commands are line terminated; replies
and events are framed with CRLF CRLF.
"""

import argparse
import re
import select
import socket
import sys
import time
from datetime import datetime


FRAME_END = b"\r\n\r\n"
CONNECTION_ID_RE = re.compile(r"^event\.connection\s+id\s*=\s*(\d+)\s*$")


def timestamp():
    return datetime.now().astimezone().isoformat(timespec="milliseconds")


class FramedSocket:
    def __init__(self, sock):
        self.sock = sock
        self.buffer = bytearray()

    def send_command(self, command):
        # The reader reads commands one line at a time.  Do not add an empty
        # second line: this implementation would interpret it as a command.
        self.sock.sendall(command.encode("ascii") + b"\r\n")

    def has_message(self):
        return FRAME_END in self.buffer

    def receive(self, timeout):
        deadline = time.monotonic() + timeout
        while FRAME_END not in self.buffer:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError("message timed out")
            readable, _, _ = select.select([self.sock], [], [], remaining)
            if not readable:
                raise TimeoutError("message timed out")
            data = self.sock.recv(4096)
            if not data:
                raise ConnectionError("connection closed by reader")
            self.buffer.extend(data)

        raw, _, rest = self.buffer.partition(FRAME_END)
        self.buffer = bytearray(rest)
        return raw.decode("utf-8", errors="replace").strip()


def command(channel, text, timeout):
    print("{} TX command: {}".format(timestamp(), text))
    channel.send_command(text)
    reply = channel.receive(timeout)
    print("{} RX command: {}".format(timestamp(), reply))
    if not reply.startswith("ok"):
        raise RuntimeError("reader rejected command: {}".format(reply))
    return reply


def parse_tag_event(message):
    first, separator, fields_text = message.partition(" ")
    if "tag_arrive" not in first and "tag.arrive" not in first:
        return None

    fields = {}
    if separator:
        for item in fields_text.split(","):
            key, equals, value = item.strip().partition("=")
            if equals:
                fields[key.strip()] = value.strip()
    return fields


def connect(args):
    # This order is required by the legacy Sirit handshake.
    command_sock = socket.create_connection(
        (args.host, args.command_port), timeout=args.connect_timeout
    )
    command_sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    try:
        event_sock = socket.create_connection(
            (args.host, args.event_port), timeout=args.connect_timeout
        )
        event_sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    except Exception:
        command_sock.close()
        raise

    command_sock.settimeout(None)
    event_sock.settimeout(None)
    return FramedSocket(command_sock), FramedSocket(event_sock)


def run_session(args):
    commands = events = None
    try:
        print(
            "{} Connecting to {} (commands {}, events {})".format(
                timestamp(), args.host, args.command_port, args.event_port
            )
        )
        commands, events = connect(args)

        hello = events.receive(args.connect_timeout)
        print("{} RX event: {}".format(timestamp(), hello))
        match = CONNECTION_ID_RE.match(hello)
        if not match:
            raise RuntimeError("expected event.connection id, got: {}".format(hello))
        advertised_connection_id = int(match.group(1))
        connection_id = (
            advertised_connection_id
            if args.connection_id is None
            else args.connection_id
        )
        if connection_id != advertised_connection_id:
            print(
                "{} Using configured event id {} instead of advertised id {}".format(
                    timestamp(), connection_id, advertised_connection_id
                )
            )

        command(
            commands,
            "reader.register_event({}, ping)".format(connection_id),
            args.reply_timeout,
        )
        command(
            commands,
            "reader.register_event({}, tag_arrive)".format(connection_id),
            args.reply_timeout,
        )

        print("{} Ready; waiting for ping and tag events".format(timestamp()))
        next_ping = time.monotonic()
        pending_ping_since = None

        while True:
            now = time.monotonic()
            if now >= next_ping:
                trigger = "reader.trigger_event({}=\"ping\")".format(
                    args.trigger_parameter
                )
                command(commands, trigger, args.reply_timeout)
                pending_ping_since = time.monotonic()
                next_ping = pending_ping_since + args.ping_interval

            wait_until = next_ping
            if pending_ping_since is not None:
                wait_until = min(wait_until, pending_ping_since + args.ping_timeout)
            wait_time = max(0.0, wait_until - time.monotonic())
            if events.has_message():
                readable = [events.sock]
            else:
                readable, _, _ = select.select([events.sock], [], [], wait_time)

            if readable:
                message = events.receive(args.reply_timeout)
                print("{} RX event: {}".format(timestamp(), message))
                if "ping" in message.lower():
                    pending_ping_since = None
                    print("{} STATUS: reader is alive".format(timestamp()))
                    continue

                tag = parse_tag_event(message)
                if tag is not None:
                    print(
                        "{} TAG: id={} antenna={} first={}".format(
                            timestamp(),
                            tag.get("tag_id", "?"),
                            tag.get("antenna", "?"),
                            tag.get("first", tag.get("time", "?")),
                        )
                    )
                else:
                    print("{} EVENT: unrecognized message".format(timestamp()))

            if (
                pending_ping_since is not None
                and time.monotonic() - pending_ping_since >= args.ping_timeout
            ):
                print("{} STATUS: ping timed out".format(timestamp()))
                pending_ping_since = None
    finally:
        if events is not None:
            events.sock.close()
        if commands is not None:
            commands.sock.close()


def positive_float(value):
    number = float(value)
    if number <= 0:
        raise argparse.ArgumentTypeError("must be greater than zero")
    return number


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host", help="reader IP address or DNS name")
    parser.add_argument("--command-port", type=int, default=50007)
    parser.add_argument("--event-port", type=int, default=50008)
    parser.add_argument(
        "--connection-id",
        type=int,
        help="event id used in registrations (default: id announced by reader; use 0 to reproduce the supplied commands)",
    )
    parser.add_argument("--ping-interval", type=positive_float, default=10.0)
    parser.add_argument("--ping-timeout", type=positive_float, default=3.0)
    parser.add_argument("--connect-timeout", type=positive_float, default=5.0)
    parser.add_argument("--reply-timeout", type=positive_float, default=5.0)
    parser.add_argument(
        "--trigger-parameter",
        choices=("event", "name"),
        default="event",
        help="use reader.trigger_event(event=...) or (...name=...)",
    )
    parser.add_argument(
        "--reconnect-delay",
        type=positive_float,
        default=5.0,
        help="seconds before reconnect after an error",
    )
    args = parser.parse_args()

    try:
        while True:
            try:
                run_session(args)
            except (ConnectionError, OSError, RuntimeError, TimeoutError) as error:
                print("{} ERROR: {}".format(timestamp(), error), file=sys.stderr)
                print(
                    "{} Reconnecting in {} seconds".format(
                        timestamp(), args.reconnect_delay
                    ),
                    file=sys.stderr,
                )
                time.sleep(args.reconnect_delay)
    except KeyboardInterrupt:
        print("\n{} Stopped".format(timestamp()))
        return 0


if __name__ == "__main__":
    sys.exit(main())
