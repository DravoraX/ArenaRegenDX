"""Local 26.3 integration check. Only run on the disposable world described in BENCHMARKS.md."""

import hashlib
import io
import select
import socket
import struct
import time
import uuid
import zlib


def varint(n):
    return bytes([n]) if n < 128 else bytes([128 + n % 128]) + varint(n >> 7)


def read_int(stream):
    value = 0
    for i in range(5):
        b = stream.read(1)
        if not b:
            raise EOFError("Server closed the connection")
        value |= (b[0] & 127) << (7 * i)
        if b[0] < 128:
            return value
    raise ValueError("Invalid packet length")


def string(text):
    data = text.encode()
    return varint(len(data)) + data


def position(x, y, z):
    return struct.pack(">Q", ((x & 0x3ffffff) << 38) | ((z & 0x3ffffff) << 12) | (y & 4095))


def run(sock, name='ArenaTester', watch=False, walk=False):
    stream = sock.makefile("rb", buffering=0)
    threshold = None

    def send(packet, body=b""):
        data = varint(packet) + body
        if threshold is not None:
            data = varint(len(data)) + zlib.compress(data) if len(data) >= threshold else b"\0" + data
        sock.sendall(varint(len(data)) + data)

    def receive():
        size = read_int(stream)
        data = bytearray()
        while len(data) < size:
            chunk = stream.read(size - len(data))
            if not chunk:
                raise EOFError("Incomplete packet")
            data.extend(chunk)
        buf = io.BytesIO(data)
        if threshold is not None and read_int(buf):
            buf = io.BytesIO(zlib.decompress(buf.read()))
        return read_int(buf), buf.read()

    # Vanilla protocol 777, loopback only, offline player UUID.
    send(0, varint(777) + string("localhost") + struct.pack(">H", 28649) + varint(2))
    player = uuid.UUID(bytes=hashlib.md5(("OfflinePlayer:" + name).encode()).digest(), version=3)
    send(0, string(name) + player.bytes)
    while True:
        packet, body = receive()
        if packet == 3:
            threshold = read_int(io.BytesIO(body))
        elif packet == 2:
            send(3)
            break
        elif packet in (0, 1):
            raise RuntimeError("Requires the local offline test fixture")
    while True:
        packet, body = receive()
        if packet == 15:
            send(7, varint(0))
        elif packet == 4:
            send(4, body)
        elif packet == 3:
            send(3)
            break
        elif packet == 2:
            raise RuntimeError(body)

    commands = [
        "gamemode creative", "setblock 0 79 0 stone", "tp @s 0.5 80 0.5",
        "ardx preview tower", "ardx exclude hide", "setblock -2 80 1 stone",
        "setblock 2 82 2 stone", "ardx wand", "left", "right", "ardx preview tower",
        "ardx create pit", "ardx regen pit", "setblock -2 80 1 glass", "ardx regen pit",
        "ardx status", "ardx gui",
    ]
    start = time.monotonic()
    tick = 0
    step = 0
    dust = []
    chat = []
    colors = set()
    menu_open = False
    menu_content = False
    loaded = False
    origin = None
    steps = 0
    while watch or time.monotonic() - start < len(commands) + 5:
        elapsed = time.monotonic() - start
        if not watch and step < len(commands) and elapsed >= step + 2:
            command = commands[step]
            if step and commands[step - 1] in ("left", "right", "ardx preview tower"):
                previous = commands[step - 1]
                wall = sum(x == 1 and 80.8 < y < 81 and abs(z) < 10 for x, y, z in dust)
                print(previous, len(dust), "dust,", wall, "nearby wall particles")
                if not dust or (previous == "ardx preview tower" and not wall):
                    raise AssertionError("Missing border after " + previous)
            dust.clear()
            if command == "left":
                send(54, bytes(2))
                send(41, varint(0) + position(-2, 80, 1) + varint(1) + varint(1))
            elif command == "right":
                send(66, varint(0) + position(2, 82, 2) + varint(1)
                     + struct.pack(">fff", .5, 1, .5) + bytes(2) + varint(2))
            else:
                send(7, string(command))
            step += 1
        if elapsed >= tick:
            if walk and origin:
                x, y, z = origin
                # Stay on the top layer, pacing along X at about 4 blocks per second.
                offset = 20 - abs((steps + 100) % 400 - 200) * .2
                send(30, struct.pack(">dddB", x + offset, y, z, 1))
                steps += 1
            send(13)
            tick = elapsed + .05
        if not select.select([sock], [], [], .02)[0]:
            continue
        packet, body = receive()
        if packet == 73:  # acknowledge teleport
            buf = io.BytesIO(body)
            teleport_id = read_int(buf)
            coordinates = buf.read(24)
            send(0, varint(teleport_id) + coordinates + bytes(8))
            if not loaded:
                send(44)
                loaded = True
            if watch:
                pos = struct.unpack(">ddd", coordinates)
                if walk and pos[1] == 127 and origin is None:
                    origin = pos
                print(name, "position", pos, flush=True)
        elif packet == 11:
            send(11, struct.pack(">f", 8.0))
        elif packet == 45:
            send(28, body)
        elif packet == 60:
            menu_open = True
        elif packet == 18 and menu_open:
            menu_content = "ᴀʀᴇɴᴀꜱ".encode() in body or menu_content
        elif packet == 124:
            if not watch:
                chat.append(body)
        elif packet == 32:
            if watch and body == b"\x08\x00\rServer closed":
                return
            raise RuntimeError(body)
        elif not watch and packet == 48 and body[0] == 21:  # DUST, color, scale, flags, coordinates
            colors.add(body[2:5].hex())
            dust.append(struct.unpack(">ddd", body[11:35]))
    for result in (b"0 applied, 30 skipped", b"1 applied, 29 skipped"):
        if sum(result in message for message in chat) != 1:
            raise AssertionError("Expected one completion message with " + result.decode())
    print("Palette", sorted(colors), "GUI", menu_open, menu_content)
    if not {"72f1c1", "79e3ff", "bda9ff"}.issubset(colors):
        raise AssertionError("Missing corner or outline colors")
    if not menu_content or not any("ʟɪᴠᴇ ꜱᴛᴀᴛᴜꜱ".encode() in message for message in chat):
        raise AssertionError("Missing menu or status labels")
    print("PREVIEW_AND_DELTA_PASSED")


if __name__ == "__main__":
    with socket.create_connection(("127.0.0.1", 28649), 10) as client:
        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        run(client)
