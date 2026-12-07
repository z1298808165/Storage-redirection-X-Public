use serde_json::Value;
use std::io::{self, Read, Write};

const DISABLED_SERIAL: &str = "_srx_uninstall_disabled_serial";

pub fn update(
    config: &mut Value,
    reinstall: Option<u32>,
    serial: impl Fn(u32) -> io::Result<Option<u64>>,
) -> io::Result<bool> {
    let users = config["users"]
        .as_object_mut()
        .ok_or(io::ErrorKind::InvalidData)?;
    let mut changed = false;
    for (key, profile) in users {
        let user: u32 = key.parse().map_err(|_| io::ErrorKind::InvalidData)?;
        if reinstall.is_some_and(|target| user != target) {
            continue;
        }
        let fields = profile.as_object_mut().ok_or(io::ErrorKind::InvalidData)?;
        let enabled = fields.get("enabled").and_then(Value::as_bool);
        if reinstall.is_none() && enabled == Some(true) {
            if let Some(current) = serial(user)? {
                fields.insert(DISABLED_SERIAL.into(), current.into());
            } else {
                fields.remove(DISABLED_SERIAL);
            }
            fields.insert("enabled".into(), false.into());
            changed = true;
        } else if reinstall.is_some() && fields.contains_key(DISABLED_SERIAL) {
            let Some(current) = serial(user)? else {
                continue;
            };
            let same_user = fields[DISABLED_SERIAL].as_u64() == Some(current);
            fields.remove(DISABLED_SERIAL);
            if same_user && enabled == Some(false) {
                fields.insert("enabled".into(), true.into());
            }
            changed = true;
        }
    }
    Ok(changed)
}

pub fn filter(
    operation: &str,
    serial: impl Fn(u32) -> io::Result<Option<u64>>,
) -> io::Result<bool> {
    let reinstall = match operation {
        "uninstall" => None,
        user => Some(user.parse().map_err(|_| io::ErrorKind::InvalidInput)?),
    };
    let mut input = Vec::new();
    io::stdin().read_to_end(&mut input)?;
    let mut config = serde_json::from_slice(&input)?;
    if !update(&mut config, reinstall, serial)? {
        return Ok(false);
    }
    let mut output = io::stdout().lock();
    serde_json::to_writer_pretty(&mut output, &config)?;
    writeln!(output)?;
    Ok(true)
}
