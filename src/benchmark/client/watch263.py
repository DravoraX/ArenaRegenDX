"""Connect eight localhost clients for the Folia load test."""
from concurrent.futures import ThreadPoolExecutor
import socket
import sys
import time

from preview263 import run


def connect(index):
    time.sleep(.25 * index)
    with socket.create_connection(("127.0.0.1", 28650), 30) as client:
        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        try:
            run(client, f"Probe{index}", watch=True, walk="--walk" in sys.argv)
        except (EOFError, ConnectionResetError):
            pass


if __name__ == "__main__":
    with ThreadPoolExecutor(max_workers=8) as pool:
        list(pool.map(connect, range(8)))
