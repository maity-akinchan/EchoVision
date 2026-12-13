"""Report actual worker progress without blocking or writing heartbeat files to SD."""
import os
import time

_last = {}


def pulse(worker):
    fifo = os.environ.get("ECHOVISION_HEALTH_PIPE")
    now = time.monotonic()
    if not fifo or now - _last.get(worker, -10) < 5:
        return
    try:
        fd = os.open(fifo, os.O_WRONLY | os.O_NONBLOCK)
        try:
            identity = os.environ.get("ECHOVISION_GENERATION", os.getpid())
            os.write(fd, f"{worker} {identity}\n".encode())
            _last[worker] = now
        finally:
            os.close(fd)
    except OSError:
        # A stopping supervisor or a full pipe must never stall a worker.
        pass
