"""Default ATT MTU 23 leaves 20 bytes for a characteristic value."""
import subprocess


def packets(data):
    if len(data) <= 20:
        yield data
        return
    if len(data) > 4096:
        raise ValueError("BLE message exceeds 4096 bytes")
    for offset in range(0, len(data), 17):
        yield bytes((255, offset // 17, int(offset + 17 >= len(data)))) + data[offset:offset+17]


class Decoder:
    def __init__(self):
        self.buffer = bytearray()

    def accept(self, data):
        if not data or data[0] != 255:
            self.buffer.clear()
            return data
        if len(data) < 4:
            self.buffer.clear()
            return None
        _, index, last = data[:3]
        if index == 0:
            self.buffer.clear()
        if (len(self.buffer) != index * 17 or last > 1 or len(data) > 20
                or (not last and len(data) != 20) or len(self.buffer) + len(data) - 3 > 4096):
            self.buffer.clear()
            return None
        self.buffer.extend(data[3:])
        if last:
            result = bytes(self.buffer)
            self.buffer.clear()
            return result


def update_checkout(directory, report):
    """Only advance the deployed branch to its configured upstream."""
    def git(*args):
        return subprocess.run(["git", *args], cwd=directory, timeout=60, check=True,
                              capture_output=True, text=True).stdout.strip()

    if git("status", "--porcelain", "--untracked-files=no"):
        raise ValueError("Tracked files have local edits")
    before = git("rev-parse", "HEAD")
    report("Fetching upstream")
    git("fetch", "--no-tags")
    target = git("rev-parse", "@{upstream}")
    if before == target:
        return False
    git("merge-base", "--is-ancestor", before, target)
    report("Installing " + target[:10])
    git("merge", "--ff-only", target)
    return True
