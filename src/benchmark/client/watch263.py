"""Connect localhost clients for the Folia load test."""
from concurrent.futures import ThreadPoolExecutor
import argparse
import socket
import time

from preview263 import run


def connect(index, walk):
    time.sleep(.25 * index)
    with socket.create_connection(("127.0.0.1", 28650), 30) as client:
        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        try:
            run(client, f"Probe{index}", watch=True, walk=walk)
        except (EOFError, ConnectionResetError):
            pass


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--arenas", type=int, choices=range(2, 17), default=4)
    parser.add_argument("--walk", action="store_true")
    args = parser.parse_args()
    count = 2 * args.arenas
    with ThreadPoolExecutor(max_workers=count) as pool:
        list(pool.map(connect, range(count), [args.walk] * count))
