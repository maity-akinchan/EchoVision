"""Verify signed Python replacements without extracting archive paths or running hooks."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile


def install(bundle, key, target):
    with tempfile.TemporaryDirectory(dir=target) as tmp, tarfile.open(bundle, "r:gz") as archive:
        stage = Path(tmp)
        entries = {}
        for member in archive:
            if member.isdir():
                continue
            if not member.isfile() or member.name in entries or member.size > 2_000_000:
                raise ValueError("Invalid archive entry")
            entries[member.name] = member

        def read(name):
            return archive.extractfile(entries.pop("update/" + name)).read()

        manifest = stage / "manifest.json"
        signature = stage / "manifest.sig"
        manifest.write_bytes(read(manifest.name))
        signature.write_bytes(read(signature.name))
        subprocess.run(["openssl", "dgst", "-sha256", "-verify", key,
                        "-signature", signature, manifest], check=True)
        hashes = json.loads(manifest.read_bytes())["files"]
        if not isinstance(hashes, dict) or not hashes:
            raise ValueError("Expected file hashes")
        for name, digest in hashes.items():
            dest = target / name
            if Path(name).name != name or dest.suffix != ".py" or not dest.is_file() or dest.is_symlink():
                raise ValueError("Expected an existing Python module")
            data = read("files/" + name)
            if hashlib.sha256(data).hexdigest() != digest:
                raise ValueError("Content mismatch: " + name)
            compile(data, name, "exec")
            (stage / name).write_bytes(data)
        if entries:
            raise ValueError("Unexpected update files")
        for name in hashes:
            (stage / name).replace(target / name)


if __name__ == "__main__":
    install(*map(Path, sys.argv[1:]))
