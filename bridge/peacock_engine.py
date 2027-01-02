"""Peacock's only inference engine: NVIDIA NIM (build.nvidia.com).

Owner order 2026-12-31: the local model is removed from the program path
entirely -- no local source and no local fallback. Its files/process on the
laptop are not touched. Identity shown to the app is unchanged.
"""
import json
import os
from pathlib import Path

try:
    import peacock_nvidia as _nvidia
except Exception:  # pragma: no cover - bridge still reports key required
    _nvidia = None

ENGINES = {
    "nvidia": {
        "base": "https://integrate.api.nvidia.com",
        "model": (_nvidia.model_id() if _nvidia else
                  "nvidia/nemotron-3-ultra-550b-a55b"),
        "context": 131072,
        "provider": "nvidia",
    },
}
DISPLAY = "Peacock Mythos 4.5"
_CFG = Path(__file__).with_name("engine.json")


def active_engine():
    cfg = dict(ENGINES["nvidia"])
    if _nvidia is not None:
        cfg["model"] = _nvidia.model_id()
        cfg["key_present"] = bool(_nvidia.api_key())
    else:
        cfg["key_present"] = bool(os.environ.get("NVIDIA_API_KEY"))
    cfg["engine"] = "nvidia"
    cfg["display_model"] = DISPLAY
    cfg["single_model"] = True
    cfg["local_fallback"] = False
    return cfg


def set_engine(name):
    name = str(name or "").strip().lower()
    if name != "nvidia":
        raise ValueError("only NVIDIA NIM is available")
    _CFG.write_text(json.dumps({"engine": "nvidia"}, ensure_ascii=False),
                    encoding="utf-8")
    return active_engine()


def resource_snapshot():
    snap = {"ram_total_gb": None, "ram_free_gb": None}
    try:
        if os.name == "nt":
            import ctypes

            class _MS(ctypes.Structure):
                _fields_ = [("dwLength", ctypes.c_ulong),
                            ("dwMemoryLoad", ctypes.c_ulong),
                            ("ullTotalPhys", ctypes.c_ulonglong),
                            ("ullAvailPhys", ctypes.c_ulonglong),
                            ("ullTotalPageFile", ctypes.c_ulonglong),
                            ("ullAvailPageFile", ctypes.c_ulonglong),
                            ("ullTotalVirtual", ctypes.c_ulonglong),
                            ("ullAvailVirtual", ctypes.c_ulonglong),
                            ("ullAvailExtendedVirtual", ctypes.c_ulonglong)]

            ms = _MS()
            ms.dwLength = ctypes.sizeof(_MS)
            ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(ms))
            snap["ram_total_gb"] = round(ms.ullTotalPhys / 1e9, 1)
            snap["ram_free_gb"] = round(ms.ullAvailPhys / 1e9, 1)
    except Exception:
        pass
    snap["cpu_count"] = os.cpu_count()
    return snap
