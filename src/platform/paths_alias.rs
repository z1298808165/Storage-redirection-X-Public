// Android 共享存储路径别名的解析。
//
// 同一份文件在 Android 上有多种可见路径（`/sdcard`、`/storage/self/primary`、
// `/mnt/runtime/*/emulated/<user>`、`/data/media/<user>` 等）。挂载、策略匹配和
// 文件监视必须把所有别名解析到同一个规范前缀，否则同一份文件会被当成多份。

use crate::platform::paths::DATA_MEDIA_PREFIX;

pub(crate) fn has_potential_storage_alias(path: &str) -> bool {
    path.starts_with("/sdcard")
        || path.starts_with("/storage/self/primary")
        || path.starts_with("/mnt/")
        || path.starts_with(DATA_MEDIA_PREFIX)
}

// 各别名解析分支内部只需借用，因此这里收 &str：调用方在无需折叠斜杠时可以直接
// 传入原始路径，不必先复制一份仅为满足所有权。
pub(crate) fn resolve_storage_alias(path: &str) -> String {
    if let Some(suffix) = path
        .strip_prefix("/sdcard")
        .or_else(|| path.strip_prefix("/storage/self/primary"))
    {
        return format!("/storage/emulated/0{suffix}");
    }

    let tail = if let Some(rest) = path.strip_prefix(DATA_MEDIA_PREFIX) {
        Some(rest)
    } else if let Some(mount) = path.strip_prefix("/mnt/") {
        let Ok([kind, owner, rest]) = mount.splitn(3, '/').next_chunk() else {
            return path.to_owned();
        };
        match kind {
            "runtime" if matches!(owner, "default" | "read" | "write" | "full") => {}
            "user" | "installer" | "androidwritable" | "pass_through" if is_numeric_user(owner) => {
                if kind == "user"
                    && let Some(suffix) = rest.strip_prefix("primary")
                {
                    return format!("/storage/emulated/{owner}{suffix}");
                }
            }
            _ => return path.to_owned(),
        }
        rest.strip_prefix("emulated/")
    } else {
        None
    };

    if let Some(tail) = tail
        && is_numeric_user(tail.split('/').next().unwrap_or_default())
    {
        return format!("/storage/emulated/{tail}");
    }
    path.to_owned()
}

fn is_numeric_user(user: &str) -> bool {
    !user.is_empty() && user.bytes().all(|byte| byte.is_ascii_digit())
}
