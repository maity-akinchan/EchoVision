"""One atomic latest-frame slot per request type, shared by camera and bridge."""
import os
from pathlib import Path
import tempfile

ROOT = Path("/tmp/echovision")
KINDS = ("doc_scan_frame", "ocr_frame", "auto_ocr_frame", "person_crop", "full_frame")
MAX_BYTES = 5_000_000


def publish(kind, image, quality):
    import cv2

    if kind not in KINDS:
        raise ValueError(kind)
    ok, encoded = cv2.imencode(".jpg", image, [cv2.IMWRITE_JPEG_QUALITY, quality])
    if not ok or not 0 < encoded.nbytes <= MAX_BYTES:
        raise ValueError("Invalid JPEG encoding or size")
    path = ROOT / (kind + ".jpg")
    with tempfile.NamedTemporaryFile(dir=ROOT, delete=False) as tmp:
        try:
            tmp.write(encoded)
            tmp.close()
            os.replace(tmp.name, path)
        finally:
            Path(tmp.name).unlink(missing_ok=True)
    return path


def pending():
    return sorted((p for k in KINDS if (p := ROOT / (k + ".jpg")).is_file()),
                  key=lambda p: p.stat().st_mtime_ns)


def claim(path):
    # Move before reading so a concurrent publish survives retries and cleanup.
    sending = ROOT / ".sending"
    path.replace(sending)
    try:
        with sending.open("rb") as src:
            return src.read(MAX_BYTES + 1)
    finally:
        sending.unlink(missing_ok=True)
