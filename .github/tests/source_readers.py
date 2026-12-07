from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]


def read_paths_module() -> str:
    paths = sorted((ROOT / "src/platform").glob("paths*.rs"))
    return "\n".join(path.read_text(encoding="utf-8") for path in paths)


def read_daemon_mount_module() -> str:
    modules = sorted((ROOT / "src").glob("daemon_mount*.rs"))
    ordered = [path for path in modules if path.name == "daemon_mount.rs"]
    ordered.extend(path for path in modules if path.name != "daemon_mount.rs")
    return "".join(path.read_text(encoding="utf-8") for path in ordered)


def read_fuse_host_module() -> str:
    modules = sorted((ROOT / "src").glob("fuse_host*.rs"))
    ordered = [path for path in modules if path.name == "fuse_host.rs"]
    ordered.extend(path for path in modules if path.name != "fuse_host.rs")
    return "".join(path.read_text(encoding="utf-8") for path in ordered)
