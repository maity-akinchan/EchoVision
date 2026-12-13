"""Shared settings for BLE, inference and hardware controls."""
import fcntl
import json
import os
from pathlib import Path
import tempfile


def load(path, defaults):
    try:
        saved = json.loads(Path(path).read_text())
        result = {**defaults, **saved}
    except (OSError, ValueError, TypeError):
        return dict(defaults)
    # Earlier Android clients overwrote the camera model with a language model.
    if result.get("inference_model") == "gpt2_64-8bits":
        result["inference_model"] = defaults["inference_model"]
    return result


def update(path, defaults, patch):
    path = Path(path)
    with path.with_suffix(".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        settings = load(path, defaults)
        settings.update(patch)
        if settings.get("inference_model") == "gpt2_64-8bits":
            settings["inference_model"] = defaults["inference_model"]
        with tempfile.NamedTemporaryFile("w", dir=path.parent, delete=False) as tmp:
            try:
                json.dump(settings, tmp, indent=2)
                tmp.close()
                os.replace(tmp.name, path)
            finally:
                Path(tmp.name).unlink(missing_ok=True)
        return settings
