"""NVIDIA NIM is Peacock's only model provider.

The API key never lives in the app, chat, or a plain-text file. It is read
from NVIDIA_API_KEY (process environment, if deliberately set) or from a
Windows DPAPI-encrypted file owned by the laptop user:
  %LOCALAPPDATA%\\PeacockBridge\\secrets\\nvidia-api-key.dpapi
Create/rotate it with set-nvidia-key.ps1 beside the bridge; that script
prompts with masked input on the laptop itself.
"""
from __future__ import annotations

import base64
import ctypes
import ctypes.wintypes
import json
import os
from pathlib import Path

BASE = "https://integrate.api.nvidia.com"
DEFAULT_MODEL = "nvidia/nemotron-3-ultra-550b-a55b"
_CFG = Path(__file__).with_name("nvidia.json")


def model_id() -> str:
    env = (os.environ.get("NVIDIA_MODEL") or "").strip()
    if env:
        return env
    try:
        data = json.loads(_CFG.read_text(encoding="utf-8"))
        model = str(data.get("model") or "").strip()
        if model:
            return model
    except Exception:
        pass
    return DEFAULT_MODEL


def key_file() -> Path:
    local = os.environ.get("LOCALAPPDATA") or str(
        Path.home() / "AppData" / "Local")
    return Path(local) / "PeacockBridge" / "secrets" / "nvidia-api-key.dpapi"


class _DataBlob(ctypes.Structure):
    _fields_ = [("cbData", ctypes.wintypes.DWORD),
                ("pbData", ctypes.POINTER(ctypes.c_char))]


def _dpapi_unprotect(blob: bytes) -> str:
    if os.name != "nt":
        return ""
    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    in_blob = _DataBlob(len(blob),
                        ctypes.cast(ctypes.create_string_buffer(blob, len(blob)),
                                    ctypes.POINTER(ctypes.c_char)))
    out_blob = _DataBlob()
    if not crypt32.CryptUnprotectData(
            ctypes.byref(in_blob), None, None, None, None, 0,
            ctypes.byref(out_blob)):
        return ""
    try:
        raw = ctypes.string_at(out_blob.pbData, out_blob.cbData)
        return raw.decode("utf-8", "ignore").strip()
    finally:
        kernel32.LocalFree(out_blob.pbData)


def api_key() -> str:
    env = (os.environ.get("NVIDIA_API_KEY") or "").strip()
    if env:
        return env
    try:
        encoded = key_file().read_text(encoding="utf-8").strip()
        return _dpapi_unprotect(base64.b64decode(encoded))
    except Exception:
        return ""


def status() -> dict:
    return {
        "provider": "nvidia",
        "base": BASE + "/v1",
        "model": model_id(),
        "key_present": bool(api_key()),
        "key_file": str(key_file()),
    }
