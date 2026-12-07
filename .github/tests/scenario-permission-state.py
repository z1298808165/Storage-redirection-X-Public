"""仅在本轮专属设备锁下保存和恢复场景准备阶段修改的测试应用权限。"""
import argparse
import json
import os
from pathlib import Path
import re
import runpy


APP = "me.fakerqu.test.storageredirect"
PERMISSIONS = set("READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE ACCESS_MEDIA_LOCATION READ_MEDIA_IMAGES READ_MEDIA_VIDEO READ_MEDIA_AUDIO POST_NOTIFICATIONS READ_MEDIA_VISUAL_USER_SELECTED ACCESS_LOCAL_NETWORK".split())
OPS = PERMISSIONS | set("MANAGE_EXTERNAL_STORAGE MANAGE_MEDIA WRITE_MEDIA_IMAGES WRITE_MEDIA_VIDEO WRITE_MEDIA_AUDIO POST_NOTIFICATION".split())
MODES = "allow|deny|ignore|default|foreground|errored"


def operation_modes(call, app, user, operations):
    raw = {}
    modes = {}
    for operation in sorted(operations):
        reply = call(f"cmd appops get --user {user} {app} {operation}").strip()
        if not reply:
            raise ValueError(f"操作回执为空：{operation}")
        raw[operation] = reply
        if re.fullmatch(rf"No operations\.\s*(?:Default mode: (?:{MODES}))?", reply):
            continue
        for line in reply.splitlines():
            match = re.fullmatch(rf"(Uid mode: |){operation}: ({MODES})(?:;.*)?", line.strip())
            if not match:
                raise ValueError(f"无法核对 {operation}：{line}")
            key = f"{match[1].strip()}/{operation}"
            if key in modes:
                raise ValueError(f"重复的操作模式：{key}")
            modes[key] = match[2]
    return modes, raw


def capture(call, app=APP, user=0):
    package = call(f"dumpsys package {app}")
    section = re.search(rf"(?ms)^\s*User {user}:.*?(?=^\s*User \d+:|\Z)", package)
    if not section: raise ValueError("缺少主用户包状态")
    granted = {key for key in re.findall(r"android\.permission\.(\w+): granted=true\b", section[0]) if key in PERMISSIONS}
    flags = {key: sorted(filter(None, (flag.strip() for flag in value.split("|"))))
             for key, value in re.findall(r"android\.permission\.(\w+): granted=(?:true|false)[^\n]*?flags=\[([^\]]*)\]", section[0]) if key in PERMISSIONS}
    raw = call(f"cmd appops get --user {user} {app}")
    names = set(re.findall(r"^(?:Uid mode: |)([A-Z_]+):", raw, re.M))
    if not names and 'No operations.' not in raw: raise ValueError("无法读取应用操作状态：" + raw)
    modes, replies = operation_modes(call, app, user, names & OPS)
    return dict(granted=sorted(granted), flags=flags, modes=modes, raw_ops=raw, operation_replies=replies)


def default_mode(call, operation):
    reply = call(f"cmd appops get 2147483647 {operation}").strip()
    match = re.fullmatch(rf"No operations\.\s*Default mode: ({MODES})", reply)
    if not match:
        raise ValueError(f"无法确认系统默认模式：{operation} {reply}")
    return match[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('save', 'restore'))
    parser.add_argument('file', type=Path)
    parser.add_argument('owner')
    parser.add_argument('--package', default=APP)
    parser.add_argument('--user', type=int, default=0)
    args = parser.parse_args()
    tools = runpy.run_path(str(Path(__file__).with_name('device-preflight.py')))
    call = tools['root']
    if os.environ.get('SRT_DISPOSABLE_DEVICE') != '1' or tools['adb'](['shell','getprop ro.kernel.qemu']) != '1':
        raise ValueError('权限恢复只支持一次性模拟器')
    owner = call('cat /data/local/tmp/srx-test-flow.lock/owner').strip()
    if owner != args.owner: raise RuntimeError('设备锁归属已改变')
    app = args.package
    if not re.fullmatch(r'[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+', app): raise ValueError('无效测试包名')
    user = args.user
    if user < 0: raise ValueError("无效用户")
    uids = re.findall(r'^package:' + re.escape(app) + r' uid:(\d+)$', call(f'pm list packages -U --user {user} ' + app), re.M)
    if len(uids) != 1: raise ValueError('不能确认主用户测试包 UID')
    identity = [owner, os.environ['ANDROID_SERIAL'], app, uids[0], call('cat /proc/sys/kernel/random/boot_id').strip()]
    state = capture(call, app, user)
    if args.action == 'save':
        if 'READ_MEDIA_VISUAL_USER_SELECTED' in state['granted'] and 'READ_MEDIA_IMAGES' not in state['granted']:
            raise ValueError('不能无损覆盖已有部分媒体授权')
        with args.file.open('x', encoding='utf8') as stream: json.dump(dict(identity=identity, state=state), stream)
        return
    saved = json.loads(args.file.read_text(encoding='utf8'))
    if saved['identity'] != identity: raise ValueError('权限快照不属于当前进程轮次')
    expected = saved['state']
    errors = []
    for key in sorted(PERMISSIONS):
        if (key in expected['granted']) != (key in state['granted']):
            try: call(f"pm {'grant' if key in expected['granted'] else 'revoke'} --user {user} {app} android.permission.{key}")
            except Exception as error: errors.append(str(error))
    # 选择照片的系统界面会设置用户决定标志；恢复授权值后也要恢复这些可写标志。
    after_grants = capture(call, app, user)
    for key in sorted(expected["flags"].keys() | after_grants["flags"].keys()):
        previous = set(expected["flags"].get(key, []))
        actual = set(after_grants["flags"].get(key, []))
        for flag in sorted((previous ^ actual) & {"USER_SET", "USER_FIXED"}):
            action = "set" if flag in previous else "clear"
            arg = flag.lower().replace("_", "-")
            try: call(f"pm {action}-permission-flags --user {user} {app} android.permission.{key} {arg}")
            except Exception as error: errors.append(str(error))
    current = after_grants['modes']
    defaults = {}
    for key in sorted(expected['modes'].keys() | current.keys()):
        level, operation = key.split('/')
        if operation not in OPS or level not in ('', 'Uid mode:'): raise ValueError(key)
        if key not in expected['modes'] or key not in current:
            if operation not in defaults:
                defaults[operation] = default_mode(call, operation)
        value = expected['modes'].get(key, defaults.get(operation))
        if not re.fullmatch(MODES,value): raise ValueError(value)
        if current.get(key, defaults.get(operation)) != value:
            try: call(f"cmd appops set --user {user} {'--uid' if level else ''} {app} {operation} {value}")
            except Exception as error: errors.append(str(error))
    final = capture(call, app, user)
    def mode(modes, key):
        return modes.get(key, defaults.get(key.split('/')[1]))
    if final['granted'] != expected['granted'] or final['flags'] != expected['flags'] or any(mode(final['modes'], key) != mode(expected['modes'], key) for key in final['modes'].keys() | expected['modes'].keys()):
        errors.append('恢复后模式与保存值不一致')
    args.file.with_suffix('.restored.json').write_text(json.dumps(final), encoding='utf8')
    if errors: raise RuntimeError('; '.join(errors))


if __name__ == '__main__': main()
