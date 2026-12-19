#!/usr/bin/env python3
"""Hermetic helper safety checks; no server, credentials, or user configuration is touched."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
sys.path.insert(0, str(Path(__file__).resolve().parent))  # Trusted local support, also under python -I.
from golden import golden, rdp_golden

HELPER = Path(__file__).resolve().parents[1] / "src/miffan.sh"
MOCK = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
name=Path(sys.argv[0]).name
args=sys.argv[1:]
root=Path(os.environ['FIXTURE'])
f=root/'state.json'
s=json.loads(f.read_text()) if f.exists() else {}
with (root/'argv.jsonl').open('a') as log: log.write(json.dumps([name]+args)+'\n')
def save(): f.write_text(json.dumps(s))
if name=='uname': print('Linux' if args==['-s'] else 'aarch64')
elif name=='pgrep':
    pattern=args[-1]
    if pattern=='krdpserver' and s.get('kde_running'): print('5678'); sys.exit(0)
    sys.exit(0 if 'gnome-shell' in pattern else 1)
elif name=='systemctl':
    if 'restart' in args: s['running']=True; save()
    elif 'stop' in args: s['kde_running']=False; s['running']=False; save()
    elif 'MainPID' in args: print('5678' if s.get('kde_running') else '0')
    elif 'LoadState' in args: print('loaded' if s.get('kde_running') or s.get('foreign_unit') else 'not-found')
elif name=='grdctl':
    if args and args[0]=='--headless': args=args[1:]
    if args==['status']:
        print('RDP:\n\tStatus: '+('enabled' if s.get('configured') else 'disabled'))
        print('\tPort: '+str(s.get('port',3389)))
        print('\tTLS certificate: '+s.get('cert',''))
        print('\tTLS key: '+s.get('key',''))
        print('\tUsername: '+('(hidden)' if s.get('credential') else '(empty)'))
    elif args==['--version']: print('gnome-remote-desktop 51')
    elif args==['rdp','set-credentials']:
        lines=sys.stdin.read().splitlines()
        assert len(lines)==2 and len(lines[1])>=32
        # Compare privately; never add the password to diagnostic output or argv.
        assert lines[1]==os.environ['DUMMY_EXPECTED']
        s['credential']=True; save()
    elif args[:2]==['rdp','set-tls-cert']: s['cert']=args[2]; save()
    elif args[:2]==['rdp','set-tls-key']: s['key']=args[2]; save()
    elif args[:2]==['rdp','set-port']: s['port']=int(args[2]); save()
    elif args==['rdp','enable']: s['configured']=True; save()
    elif args in [['rdp','disable-view-only'],['rdp','disable-port-negotiation']]: pass
    else: sys.exit(2)
elif name=='krdpserver': print('krdp 6.7.5')
elif name=='gdbus':
    assert args[:4]==['call','--session','--dest','org.freedesktop.secrets']
    path=args[args.index('--object-path')+1]
    method=args[args.index('--method')+1]
    if s.get('dbus_failure'): sys.exit(1)
    if method=='org.freedesktop.Secret.Service.ReadAlias':
        assert path=='/org/freedesktop/secrets' and args[-1]=='default'
        print("(objectpath '"+s.get('collection','/')+"',)")
    elif method=='org.freedesktop.DBus.Properties.Get':
        assert path==s['collection'] and args[-2:]==['org.freedesktop.Secret.Collection','Locked']
        if s.get('property_failure'): sys.exit(1)
        print(s.get('locked_reply','(<true>,)' if s.get('locked',True) else '(<false>,)'))
    else: raise AssertionError('Must not create or unlock collections')
elif name=='secret-tool':
    assert args[:3]==['store','--label=KRDP/miffan-'+str(os.getuid()),'--collection='+s['collection']]
    assert args[3:]==['xdg:schema','org.qt.keychain','user','miffan-'+str(os.getuid()),'server','KRDP','type','plaintext']
    assert not s.get('locked',True) and '/session' not in s['collection']
    # secret-tool stores every stdin byte, including any accidental trailing newline.
    assert sys.stdin.read()==os.environ['DUMMY_EXPECTED']
    if s.get('store_failure'):
        print(os.environ['DUMMY_EXPECTED'],file=sys.stderr); sys.exit(1)
    s['secret_written']=s.get('secret_written',0)+1; save()
elif name=='systemd-run':
    assert args[-4:]==['krdpserver','--address','127.0.0.1','--plasma']
    assert '--setenv=QTKEYCHAIN_BACKEND=libsecret' in args
    assert '-u' not in args and '-p' not in args
    assert '--unit=miffan-rdp-kde' in args and '--collect' in args
    config=Path(next(a.split('=',2)[2] for a in args if a.startswith('--setenv=XDG_CONFIG_HOME=')))/'krdpserverrc'
    values=dict(line.split('=',1) for line in config.read_text().splitlines() if '=' in line)
    assert values['SystemUserEnabled']=='false' and values['Users'].startswith('miffan-')
    s['port']=int(values['ListenPort']); s['kde_running']=True; s['running']=True
    s['kde_starts']=s.get('kde_starts',0)+1; save()
elif name=='nc': sys.exit(0 if s.get('running') and int(args[-1])==s.get('port') else 1)
elif name=='timeout':
    sys.exit(subprocess.call(args[1:],stdin=sys.stdin,stdout=sys.stdout,stderr=sys.stderr))
elif name=='script':
    assert args[:5]==['--quiet','--return','--echo','never','--command'] and args[-1]=='/dev/null'
    sys.exit(subprocess.call(args[5].split(),stdin=sys.stdin,stdout=sys.stdout,stderr=sys.stderr))
else: sys.exit(2)
'''.replace('import json, os, sys', 'import json, os, sys, subprocess')

with tempfile.TemporaryDirectory(prefix="p5b-helper-") as tmp:
    root = Path(tmp)
    bindir = root / "bin"
    bindir.mkdir()
    mock = bindir / "mock"
    mock.write_text(MOCK)
    mock.chmod(0o755)
    for name in ["uname", "pgrep", "systemctl", "grdctl", "nc", "script", "timeout", "krdpserver", "gdbus", "secret-tool", "systemd-run"]:
        (bindir / name).symlink_to(mock)
    secret = "testOnlyGeneratedPassword0123456789AB"
    # HOME here belongs only to this disposable subprocess, never the agent shell.
    env = dict(os.environ, HOME=str(root), FIXTURE=str(root), DUMMY_EXPECTED=secret,
               PATH=str(bindir)+os.pathsep+os.environ["PATH"], XDG_CURRENT_DESKTOP="GNOME",
               WAYLAND_DISPLAY="fixture", XDG_RUNTIME_DIR=str(root),
               XDG_CONFIG_HOME=str(root/'.config'), DBUS_SESSION_BUS_ADDRESS='unix:path='+str(root/'bus'))
    # A runner with a desktop would otherwise report its own xrandr geometry in the samples.
    env.pop('DISPLAY', None)
    def start(password=secret):
        result = subprocess.run(["sh", str(HELPER), "rdp", "start"], input=password+"\n",
                                text=True, capture_output=True, env=env, timeout=25)
        assert secret not in result.stdout+result.stderr
        return result, json.loads(result.stdout)
    result, status = start()
    assert result.returncode==0, status
    assert status['mode']=='headless' and 20000<=status['port']<60000
    assert status['error'] is None and status['username'].startswith('miffan-')
    rdp_golden('rdp-gnome', status)
    cert=root/'.miffan/rdp/cert.pem'
    identity=cert.read_bytes()
    der=subprocess.check_output(['openssl','x509','-in',str(cert),'-outform','DER'])
    expected_pin=hashlib.sha256(der).hexdigest()
    assert status['certificate_sha256']==expected_pin
    assert expected_pin!=hashlib.sha256(identity).hexdigest(), 'Must hash DER, not PEM'
    result, second = start()
    assert result.returncode==0 and second['port']==status['port'], second
    assert identity==cert.read_bytes()
    assert second['certificate_sha256']==expected_pin
    for p in [root/'.miffan',root/'.miffan/rdp']:
        assert p.stat().st_mode & 0o777==0o700
    for p in [root/'.miffan/rdp/cert.pem',root/'.miffan/rdp/key.pem']:
        assert p.stat().st_mode & 0o777==0o600
    (root/'.miffan/rdp/gnome-headless.owner').unlink()
    before=(root/'state.json').read_bytes()
    result, status=start()
    rdp_golden('rdp-already-configured', status)
    assert result.returncode!=0 and status['error']=='rdp_already_configured',status
    assert before==(root/'state.json').read_bytes()
    assert status['certificate_sha256'] is None, 'Do not attest unowned configurations'
    # Everything the helper kept is gone (~/.miffan/rdp emptied) while GNOME still points at its
    # certificate and key: that setup was the helper's and cannot work, so it is set up again. The
    # certificate is put back as it was, so the pin the rest of this test expects holds.
    key=root/'.miffan/rdp/key.pem'
    kept_cert, kept_key = cert.read_bytes(), key.read_bytes()
    cert.unlink(); key.unlink()
    result, adopted=start()
    assert result.returncode==0 and adopted['error'] is None, adopted
    assert (root/'.miffan/rdp/gnome-headless.owner').exists()
    assert json.loads((root/'state.json').read_text())['cert']==str(cert)
    # A configuration pointing elsewhere is still someone else's.
    (root/'.miffan/rdp/gnome-headless.owner').unlink(); cert.unlink(); key.unlink()
    state=json.loads((root/'state.json').read_text()); state['cert']='/etc/other/cert.pem'
    (root/'state.json').write_text(json.dumps(state))
    result, foreign=start()
    assert result.returncode!=0 and foreign['error']=='rdp_already_configured',foreign
    cert.write_bytes(kept_cert); key.write_bytes(kept_key); cert.chmod(0o600); key.chmod(0o600)
    state['cert']=str(cert); (root/'state.json').write_text(json.dumps(state))
    (root/'.miffan/rdp/gnome-headless.owner').unlink(missing_ok=True)
    result, status=start('short')
    assert result.returncode!=0 and status['error']=='rdp_start_failed'
    assert secret not in (root/'argv.jsonl').read_text()
    # A missing/locked default collection must never create or unlock a fallback.
    env['XDG_CURRENT_DESKTOP']='KDE'
    login='/org/freedesktop/secrets/collection/login'
    kdewallet='/org/freedesktop/secrets/collection/kdewallet'
    for state in [{}, {'collection':login,'locked':True}, {'dbus_failure':True},
                  {'collection':login,'property_failure':True},
                  {'collection':login,'locked_reply':"('false',)"},
                  {'collection':'/org/freedesktop/secrets/collection/session','locked':False},
                  {'collection':login,'locked':False,'store_failure':True}]:
        (root/'state.json').write_text(json.dumps(state))
        before=(root/'state.json').read_bytes()
        argv_before=len((root/'argv.jsonl').read_text().splitlines())
        result, status=start()
        if not state: rdp_golden('rdp-keyring-locked', status)
        assert result.returncode!=0 and status['error']=='keyring_locked',status
        assert before==(root/'state.json').read_bytes()
        calls=[json.loads(line) for line in (root/'argv.jsonl').read_text().splitlines()[argv_before:]]
        assert not any(call[0]=='systemd-run' for call in calls)
        assert not (root/'.miffan/rdp/krdp-config').exists()
        if not state.get('store_failure'):
            assert not any(call[0]=='secret-tool' for call in calls)
    # Mixed GNOME/KDE: login belongs to gnome-keyring, KWallet APIs are absent.
    unlocked={'collection':login,'locked':False}
    user_config=root/'.config/krdpserverrc'
    user_config.parent.mkdir()
    user_config.write_text('[General]\nUsers=existing-user\n')
    for state in [unlocked, dict(unlocked,kde_running=True), dict(unlocked,foreign_unit=True)]:
        (root/'state.json').write_text(json.dumps(state))
        before=(root/'state.json').read_bytes()
        existing_config=user_config.read_bytes() if user_config.exists() else None
        result,status=start()
        assert result.returncode!=0 and status['error']=='rdp_already_configured',status
        assert before==(root/'state.json').read_bytes()
        assert (user_config.read_bytes() if user_config.exists() else None)==existing_config
        user_config.unlink(missing_ok=True)
    (root/'state.json').write_text(json.dumps(unlocked))
    result, status=start()
    rdp_golden('rdp-kde', status)
    assert result.returncode==0 and status['server']=='krdp',status
    assert status['certificate_sha256']==expected_pin
    assert json.loads((root/'state.json').read_text())['secret_written']==1
    backend=root/'.miffan/rdp/krdp.owner.backend'
    assert backend.read_text().strip()=='libsecret'
    result, reused=start()
    assert result.returncode==0 and reused['port']==status['port'],reused
    assert reused['certificate_sha256']==expected_pin
    assert json.loads((root/'state.json').read_text())['kde_starts']==1
    assert json.loads((root/'state.json').read_text())['secret_written']==1
    state=json.loads((root/'state.json').read_text()); state['locked']=True
    (root/'state.json').write_text(json.dumps(state))
    result,locked=start()
    assert result.returncode!=0 and locked['error']=='keyring_locked',locked
    assert state==json.loads((root/'state.json').read_text())
    state['locked']=False
    (root/'state.json').write_text(json.dumps(state))
    config=root/'.miffan/rdp/krdp-config/krdpserverrc'
    owned_config=config.read_text()
    config.write_text(owned_config.replace('Users=miffan-','Users=external-'))
    result,changed=start()
    assert result.returncode!=0 and changed['error']=='rdp_already_configured',changed
    assert state==json.loads((root/'state.json').read_text())
    config.write_text(owned_config)
    # Upgrade an active v8-owned unit, then pure KDE with ksecretd's default wallet.
    backend.unlink()
    state=json.loads((root/'state.json').read_text()); state['collection']=kdewallet
    (root/'state.json').write_text(json.dumps(state))
    result, migrated=start()
    assert result.returncode==0 and migrated['port']==reused['port'],migrated
    assert migrated['certificate_sha256']==expected_pin
    assert backend.read_text().strip()=='libsecret'
    assert json.loads((root/'state.json').read_text())['kde_starts']==2
    assert json.loads((root/'state.json').read_text())['secret_written']==2
    for p in [backend,root/'.miffan/rdp/krdp.owner',root/'.miffan/rdp/krdp.owner.digest']:
        assert p.stat().st_mode & 0o777==0o600
    cert.write_text('invalid certificate')
    result, failed=start()
    assert result.returncode!=0 and failed['error']=='rdp_start_failed',failed
    rdp_golden('rdp-failed', failed)
    assert failed['certificate_sha256'] is None, 'Failed decoding must not attest an empty-input hash'
    assert (root/'.miffan/rdp/krdp-config/krdpserverrc').stat().st_mode & 0o777==0o600
    assert secret not in (root/'argv.jsonl').read_text()
    calls=[json.loads(line) for line in (root/'argv.jsonl').read_text().splitlines()]
    assert not any(call[0] in ['qdbus6','kwallet-query','kwallet6-query'] for call in calls)
    assert not any('CreateCollection' in arg or 'Unlock' in arg for call in calls for arg in call)
    kde_stops=[call for call in calls if call[0]=='systemctl' and 'stop' in call and 'miffan-rdp-kde.service' in call]
    assert kde_stops==[['systemctl','--user','stop','miffan-rdp-kde.service']]
    # Restrict PATH so a host-installed credential tool cannot mask missing dependencies.
    for missing in ['secret-tool','gdbus']:
        tools_dir=root/('without-'+missing)
        tools_dir.mkdir()
        for tool in bindir.iterdir():
            if tool.name!=missing: (tools_dir/tool.name).symlink_to(tool)
        for name in ['sh','id','mkdir','chmod','rmdir','sed','tr','openssl']:
            (tools_dir/name).symlink_to(shutil.which(name))
        (tools_dir/'python3').symlink_to(sys.executable)
        env['PATH']=str(tools_dir)
        result,status=start()
        rdp_golden('rdp-credential-unavailable', status)
        assert result.returncode!=0 and status['error']=='credential_setup_unavailable',status
        assert status['certificate_sha256'] is None
    print('PASS: stdin-only exact QtKeychain credentials, default collection refusal, libsecret startup/migration, ownership, persistent DER identity, permissions and fail-closed attestation')

# `miffan cua` must hand cua-driver a UTF-8 character type even from an SSH command's C locale.
CUA_MOCK = r'''#!/bin/sh
case "$(basename "$0")" in
    uname) [ "${1:-}" = -s ] && echo Linux || echo x86_64 ;;
    systemctl) [ -n "${FIXTURE_LANG:-}" ] && echo "LANG=$FIXTURE_LANG" ;;
    cua-driver) printf '%s|%s|%s\n' "${LC_ALL:-}" "${LC_CTYPE:-}" "${LANG:-}" ;;
esac
'''
with tempfile.TemporaryDirectory(prefix="cua-helper-") as tmp:
    root = Path(tmp)
    mock = root / "mock"
    mock.write_text(CUA_MOCK)
    mock.chmod(0o755)
    for name in ["uname", "systemctl", "cua-driver"]:
        (root / name).symlink_to(mock)
    def cua(**extra):
        env = {k: v for k, v in os.environ.items() if k not in ("LANG", "LC_ALL", "LC_CTYPE")}
        env.update(HOME=str(root), PATH=str(root)+os.pathsep+os.environ["PATH"],
                   WAYLAND_DISPLAY="fixture", XDG_RUNTIME_DIR=str(root), **extra)
        result = subprocess.run(["sh", str(HELPER), "cua"], text=True, capture_output=True, env=env, timeout=10)
        assert result.returncode == 0, result.stderr
        return result.stdout.strip()
    assert cua() == "|C.UTF-8|"
    assert cua(FIXTURE_LANG="zh_CN.UTF-8") == "|zh_CN.UTF-8|"
    assert cua(FIXTURE_LANG="zh_CN.UTF-8", LC_ALL="C") == "|zh_CN.UTF-8|"
    assert cua(LANG="en_US.UTF-8") == "||en_US.UTF-8"
    print("PASS: cua-driver gets a UTF-8 character type from SSH's C locale")

# `miffan cua` passes `--legacy-mcp` when `cua-driver manifest` advertises it (0.77+),
# and falls back to plain `cua-driver mcp` when manifest omits it or fails.
CUA_ARGS_MOCK = r'''#!/bin/sh
case "$(basename "$0")" in
    uname) [ "${1:-}" = -s ] && echo Darwin || echo arm64 ;;
    cua-driver)
        if [ "${1:-}" = manifest ]; then
            [ -n "${FIXTURE_MANIFEST_FAIL:-}" ] && exit 1
            [ -n "${FIXTURE_LEGACY_MCP:-}" ] && printf '%s\n' '{"subcommands":[{"name":"mcp","args":[{"name":"--legacy-mcp"}]}]}' || printf '%s\n' '{"subcommands":[{"name":"mcp","args":[]}]}'
            exit 0
        fi
        printf '%s\n' "$*"
        ;;
esac
'''
with tempfile.TemporaryDirectory(prefix="cua-legacy-mcp-") as tmp:
    root = Path(tmp)
    mock = root / "mock"
    mock.write_text(CUA_ARGS_MOCK)
    mock.chmod(0o755)
    for name in ["uname", "cua-driver"]:
        (root / name).symlink_to(mock)
    def cua_args(**extra):
        env = dict(os.environ, HOME=str(root), PATH=str(root) + os.pathsep + os.environ["PATH"], **extra)
        result = subprocess.run(["sh", str(HELPER), "cua"], text=True, capture_output=True, env=env, timeout=10)
        assert result.returncode == 0, result.stderr
        return result.stdout.strip()
    assert cua_args(FIXTURE_LEGACY_MCP="1") == "mcp --legacy-mcp"
    assert cua_args() == "mcp"
    assert cua_args(FIXTURE_LEGACY_MCP="1", FIXTURE_MANIFEST_FAIL="1") == "mcp"
    res_unknown = subprocess.run(["sh", str(HELPER), "cua", "bogus"], text=True, capture_output=True,
                                 env=dict(os.environ, HOME=str(root), PATH=str(root) + os.pathsep + os.environ["PATH"]), timeout=10)
    assert res_unknown.returncode == 2
    print("PASS: cua-driver receives --legacy-mcp only when manifest advertises it; unknown subcommand exits 2")

# `miffan cua grant-permissions` launches `cua-driver permissions grant` detached on macOS with pidfile dedupe.
with tempfile.TemporaryDirectory(prefix="cua-grant-") as tmp:
    root = Path(tmp)
    marker = root / "grant-count"
    mock = root / "mock"
    mock.write_text(f'''#!/bin/sh
case "$(basename "$0")" in
    uname) [ "${{1:-}}" = -s ] && echo "${{FIXTURE_OS:-Darwin}}" || echo arm64 ;;
    cua-driver)
        printf '%s\\n' "$*" >> "{marker}"
        sleep 1
        ;;
esac
''')
    mock.chmod(0o755)
    for name in ["uname", "cua-driver"]:
        (root / name).symlink_to(mock)
    env = dict(os.environ, HOME=str(root), PATH=str(root) + os.pathsep + os.environ["PATH"])
    res = subprocess.run(["sh", str(HELPER), "cua", "grant-permissions"], text=True, capture_output=True, env=env, timeout=10)
    assert res.returncode == 0, res.stderr
    for _ in range(20):
        if marker.exists():
            break
        import time; time.sleep(0.05)
    # A second immediate call must be deduplicated by the pidfile while the first still runs.
    res2 = subprocess.run(["sh", str(HELPER), "cua", "grant-permissions"], text=True, capture_output=True, env=env, timeout=10)
    assert res2.returncode == 0, res2.stderr
    import time; time.sleep(0.15)
    lines = marker.read_text().splitlines()
    assert lines == ["permissions grant"], lines
    res_linux = subprocess.run(["sh", str(HELPER), "cua", "grant-permissions"], text=True, capture_output=True,
                               env=dict(env, FIXTURE_OS="Linux"), timeout=10)
    assert res_linux.returncode == 2
    print("PASS: cua grant-permissions runs detached once on macOS and refuses non-macOS")

# `miffan mac-shortcut` triggers Mission Control / App Windows natively via LaunchServices (`open`)
# when available (avoiding cua-driver's cursor overlay and macOS Launch Constraints), uses
# cua-driver (with `cua-driver mcp` fallback) for Space switching or fallback, and reports a
# missing driver with exit 127.
MAC_MOCK = r'''#!/bin/sh
case "$(basename "$0")" in
    uname) [ "${1:-}" = -s ] && echo Darwin || echo arm64 ;;
    open)
        printf 'open:%s\n' "$*" > "$HOME/open-args"
        [ -n "${FIXTURE_OPEN_FAIL:-}" ] && exit 1
        exit 0
        ;;
    cua-driver)
        if [ "${1:-}" = hotkey ]; then
            printf '%s\n' "$*" > "$HOME/cua-args"
            if [ -n "${FIXTURE_NO_DAEMON:-}" ]; then
                echo "Cua Driver daemon is not running" >&2
                exit 1
            fi
            exit 0
        fi
        if [ "${1:-}" = manifest ]; then
            [ -n "${FIXTURE_LEGACY_MCP:-}" ] && printf '%s\n' '{"subcommands":[{"name":"mcp","args":[{"name":"--legacy-mcp"}]}]}' || printf '%s\n' '{"subcommands":[{"name":"mcp","args":[]}]}'
            exit 0
        fi
        if [ "${1:-}" = mcp ]; then
            printf '%s\n' "$*" > "$HOME/mcp-args"
            : > "$HOME/mcp-log"
            [ "${FIXTURE_MCP_MODE:-}" = crash ] && { echo "mcp crashed" >&2; exit 1; }
            while IFS= read -r line; do
                printf '%s\n' "$line" >> "$HOME/mcp-log"
                case "$line" in
                    *'"method":"initialize"'*)
                        printf '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}}}}\n'
                        ;;
                    *'"method":"tools/call"'*)
                        case "${FIXTURE_MCP_MODE:-ok}" in
                            tool_error)
                                printf '{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"Accessibility denied"}],"isError":true}}\n'
                                ;;
                            rpc_error)
                                printf '{"jsonrpc":"2.0","id":2,"error":{"code":-32603,"message":"internal error"}}\n'
                                ;;
                            *)
                                printf '{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"Pressed desktop hotkey"}],"isError":false}}\n'
                                ;;
                        esac
                        ;;
                esac
            done
            exit 0
        fi
        exit 2
        ;;
esac
'''
with tempfile.TemporaryDirectory(prefix="mac-shortcut-") as tmp:
    root = Path(tmp)
    tools = root / "tools"
    tools.mkdir()
    (tools / "mock").write_text(MAC_MOCK)
    (tools / "mock").chmod(0o755)
    (tools / "uname").symlink_to(tools / "mock")
    for name in ["sh", "basename", "printf", "cat", "mktemp", "mkfifo", "rm"]:
        if shutil.which(name): (tools / name).symlink_to(shutil.which(name))
    def shortcut(name, **extra):
        env = dict(os.environ, HOME=str(root), PATH=str(tools), **extra)
        return subprocess.run([shutil.which("sh"), str(HELPER), "mac-shortcut", name], text=True, capture_output=True, env=env, timeout=10)
    # Without open or cua-driver, all shortcuts report missing driver (127).
    assert shortcut("mission-control").returncode == 127
    # With `open` present (even without cua-driver): mission-control/app-windows launch via LaunchServices.
    (tools / "open").symlink_to(tools / "mock")
    for name, expected_open in [
        ("mission-control", "open:-g -n -W -b com.apple.exposelauncher"),
        ("app-windows", "open:-g -n -W -b com.apple.exposelauncher --args 2"),
    ]:
        (root / "open-args").unlink(missing_ok=True)
        result = shortcut(name)
        assert result.returncode == 0, result.stderr
        assert (root / "open-args").read_text().strip() == expected_open
    assert shortcut("desktop-left").returncode == 127
    assert shortcut("desktop-right").returncode == 127
    (tools / "cua-driver").symlink_to(tools / "mock")
    # With both present: mission-control/app-windows use `open` (not cua-driver); desktop-left/right use cua-driver.
    for name, expected_open in [
        ("mission-control", "open:-g -n -W -b com.apple.exposelauncher"),
        ("app-windows", "open:-g -n -W -b com.apple.exposelauncher --args 2"),
    ]:
        (root / "open-args").unlink(missing_ok=True)
        (root / "cua-args").unlink(missing_ok=True)
        result = shortcut(name)
        assert result.returncode == 0, result.stderr
        assert (root / "open-args").read_text().strip() == expected_open
        assert not (root / "cua-args").exists()
    for name, key in [("desktop-left", "left"), ("desktop-right", "right")]:
        (root / "open-args").unlink(missing_ok=True)
        (root / "cua-args").unlink(missing_ok=True)
        (root / "mcp-log").unlink(missing_ok=True)
        result = shortcut(name)
        assert result.returncode == 0, result.stderr
        assert not (root / "open-args").exists()
        assert (root / "cua-args").read_text().strip() == 'hotkey {"scope":"desktop","keys":["ctrl","fn","%s"]}' % key
        assert not (root / "mcp-log").exists()
    # Fallback to cua-driver when `open` fails or is absent from PATH.
    for name, key in [("mission-control", "up"), ("app-windows", "down")]:
        (root / "cua-args").unlink(missing_ok=True)
        result = shortcut(name, FIXTURE_OPEN_FAIL="1")
        assert result.returncode == 0, result.stderr
        assert (root / "cua-args").read_text().strip() == 'hotkey {"scope":"desktop","keys":["ctrl","fn","%s"]}' % key
    (tools / "open").unlink()
    for name, key in [("mission-control", "up"), ("app-windows", "down")]:
        (root / "cua-args").unlink(missing_ok=True)
        result = shortcut(name)
        assert result.returncode == 0, result.stderr
        assert (root / "cua-args").read_text().strip() == 'hotkey {"scope":"desktop","keys":["ctrl","fn","%s"]}' % key
    # Daemon not running: falls back to `cua-driver mcp` with initialize + notifications/initialized + tools/call.
    for name, key in [("desktop-left", "left"), ("mission-control", "up")]:
        (root / "mcp-log").unlink(missing_ok=True)
        result = shortcut(name, FIXTURE_NO_DAEMON="1")
        assert result.returncode == 0, result.stderr
        messages = [json.loads(line) for line in (root / "mcp-log").read_text().splitlines() if line.strip()]
        assert [m["method"] for m in messages] == ["initialize", "notifications/initialized", "tools/call"]
        assert messages[2]["params"] == {"name": "hotkey", "arguments": {"scope": "desktop", "keys": ["ctrl", "fn", key]}}
        assert (root / "mcp-args").read_text().strip() == "mcp"
    # With a 0.77+ manifest, mac_shortcut_mcp also passes --legacy-mcp.
    (root / "mcp-args").unlink(missing_ok=True)
    result = shortcut("desktop-left", FIXTURE_NO_DAEMON="1", FIXTURE_LEGACY_MCP="1")
    assert result.returncode == 0, result.stderr
    assert (root / "mcp-args").read_text().strip() == "mcp --legacy-mcp"
    # MCP tool error, JSON-RPC error, and immediate MCP crash all exit non-zero without hanging.
    for mode in ("tool_error", "rpc_error", "crash"):
        result = shortcut("app-windows", FIXTURE_NO_DAEMON="1", FIXTURE_MCP_MODE=mode)
        assert result.returncode != 0, f"expected failure for mode={mode}"
        assert result.stderr.strip(), f"expected diagnostic stderr for mode={mode}"
    assert shortcut("other").returncode == 2
    print("PASS: Mac shortcuts use LaunchServices Mission Control for expose/MC and cua-driver (with MCP fallback) for spaces; missing driver exits 127")

# `miffan cua check-update` asks the driver afresh and prints its answer as one JSON line.
CHECK_MOCK = r'''#!/bin/sh
case "$(basename "$0")" in
    uname) [ "${1:-}" = -s ] && echo Linux || echo x86_64 ;;
    cua-driver)
        printf '%s\n' "$*" > "$HOME/cua-args"
        [ -n "${FIXTURE_FAIL:-}" ] && exit 1
        printf '{\n  "current_version": "0.35.4",\n  "latest_version": "0.37.0",\n  "update_available": true,\n  "error": null\n}\n' ;;
esac
'''
with tempfile.TemporaryDirectory(prefix="cua-check-") as tmp:
    root = Path(tmp)
    tools = root / "tools"
    tools.mkdir()
    (tools / "mock").write_text(CHECK_MOCK)
    (tools / "mock").chmod(0o755)
    (tools / "uname").symlink_to(tools / "mock")
    for name in ["sh", "basename", "printf", "tr", "cat", "head", "sed"]:
        if shutil.which(name): (tools / name).symlink_to(shutil.which(name))
    def check(**extra):
        env = dict(os.environ, HOME=str(root), PATH=str(tools), **extra)
        result = subprocess.run([shutil.which("sh"), str(HELPER), "cua", "check-update"], text=True, capture_output=True, env=env, timeout=10)
        assert result.returncode == 0, result.stderr
        lines = result.stdout.splitlines()
        assert len(lines) == 1, result.stdout
        return json.loads(lines[0])
    assert check() == {"error": "not_installed"}
    (tools / "cua-driver").symlink_to(tools / "mock")
    assert check() == {"current_version": "0.35.4", "latest_version": "0.37.0", "update_available": True, "error": None}
    assert (root / "cua-args").read_text().strip() == "check-update --json --no-cache"
    assert check(FIXTURE_FAIL="1") == {"error": "check_failed"}
    print("PASS: cua check-update asks afresh, flattens to one JSON line, reports missing and failing drivers")

# `miffan cua install` downloads through the computer's own proxy and refuses a network too slow to finish.
INSTALL_MOCK = r'''#!/bin/sh
case "$(basename "$0")" in
    uname) [ "${1:-}" = -s ] && echo Darwin || echo arm64 ;;
    scutil) printf '<dictionary> {\n  HTTPSEnable : 1\n  HTTPSPort : 8889\n  HTTPSProxy : 127.0.0.1\n}\n' ;;
    curl)
        printf '%s|%s\n' "${HTTPS_PROXY:-}" "$*" >> "$HOME/curl-calls"
        printf '%s' "${FIXTURE_BYTES:-1048576}" ;;
    cua-driver) printf '%s|%s\n' "${HTTPS_PROXY:-}" "$*" > "$HOME/cua-args" ;;
esac
'''
with tempfile.TemporaryDirectory(prefix="cua-install-") as tmp:
    root = Path(tmp)
    tools = root / "tools"
    tools.mkdir()
    (tools / "mock").write_text(INSTALL_MOCK)
    (tools / "mock").chmod(0o755)
    for name in ["uname", "scutil", "curl", "cua-driver"]:
        (tools / name).symlink_to(tools / "mock")
    for name in ["sh", "basename", "printf", "awk", "sed", "head", "cat"]:
        if shutil.which(name): (tools / name).symlink_to(shutil.which(name))
    def install(**extra):
        for name in ["curl-calls", "cua-args"]:
            (root / name).unlink(missing_ok=True)
        env = {k: v for k, v in os.environ.items() if not k.lower().endswith("_proxy")}
        env.update(HOME=str(root), PATH=str(tools), **extra)
        return subprocess.run([shutil.which("sh"), str(HELPER), "cua", "install"], text=True, capture_output=True, env=env, timeout=10)
    result = install()
    assert result.returncode == 0, result.stderr
    assert (root / "cua-args").read_text().strip() == "http://127.0.0.1:8889|update --apply"
    assert (root / "curl-calls").read_text().startswith("http://127.0.0.1:8889|"), "speed check uses the system proxy"
    result = install(HTTPS_PROXY="http://10.0.0.1:3128")
    assert (root / "cua-args").read_text().startswith("http://10.0.0.1:3128|"), "a set proxy wins"
    result = install(FIXTURE_BYTES="803105")
    assert result.returncode == 1 and "Cua download failed; nothing was changed" in result.stderr, result
    assert not (root / "cua-args").exists(), "a slow network never starts the installer"
    print("PASS: cua install uses the computer's proxy, refuses slow downloads before installing, updates in place")

# Fixed probe/VNC environments: every OS capability lookup is stubbed, no host session is used.
PROBE_MOCK = r'''#!/usr/bin/env python3
import os,sys
name=os.path.basename(sys.argv[0]); args=sys.argv[1:]
if name=='uname': print(('Darwin' if os.environ.get('MOCK_MAC') else 'Linux') if args==['-s'] else ('arm64' if os.environ.get('MOCK_MAC') else 'aarch64'))
elif name in ('hostnamectl','scutil','hostname'): print('Fixture Desktop')
elif name=='cua-driver': print('cua-driver 0.34.0')
elif name=='grdctl': print('gnome-remote-desktop 51')
elif name=='pgrep': sys.exit(1)
elif name=='nc': sys.exit(0)
elif name=='systemctl': pass
'''
with tempfile.TemporaryDirectory(prefix='helper-probe-', dir='/tmp') as tmp:
    root = Path(tmp); bindir = root/'bin'; bindir.mkdir()
    mock = bindir/'mock'; mock.write_text(PROBE_MOCK); mock.chmod(0o755)
    for name in ['uname','hostnamectl','scutil','hostname','cua-driver','grdctl','pgrep','nc','systemctl','wl-copy']:
        (bindir/name).symlink_to(mock)
    for name in ['sh','id','sed','head','sort','tr','mkdir','chmod','cat','dirname']:
        (bindir/name).symlink_to(shutil.which(name))
    (bindir/'python3').symlink_to(sys.executable)
    env = dict(os.environ, HOME=str(root), PATH=str(bindir), WAYLAND_DISPLAY='fixture',
               XDG_CURRENT_DESKTOP='GNOME', XDG_RUNTIME_DIR=str(root), DISPLAY='')
    def probe_call(*args):
        result = subprocess.run(['/bin/sh',str(HELPER),*args],env=env,capture_output=True,text=True,timeout=10)
        return json.loads(result.stdout)
    for name, desktop, display in [('probe-wayland','GNOME','fixture'),('probe-x11','GNOME','')]:
        env.update(XDG_CURRENT_DESKTOP=desktop, WAYLAND_DISPLAY=display, DISPLAY='' if display else ':1')
        value=probe_call('probe')
        assert value['cua']['path']==str(bindir/'cua-driver')
        value['cua']['path']='/fixture/bin/cua-driver'
        assert value['vnc']['endpoint']==f'unix:{root}/miffan/vnc.sock'
        value['vnc']['endpoint']='unix:/fixture/miffan/vnc.sock'
        golden(name,value)
    env.update(WAYLAND_DISPLAY='fixture', DISPLAY='')
    golden('vnc-unavailable',probe_call('vnc','start'))
    env.update(WAYLAND_DISPLAY='', DISPLAY='')
    golden('vnc-no-session',probe_call('vnc','start'))
    env.update(WAYLAND_DISPLAY='fixture', XDG_CURRENT_DESKTOP='fixture')
    rdp_golden('rdp-no-server',probe_call('rdp','start'))
    runtime=root/'miffan'; runtime.mkdir(exist_ok=True)
    (runtime/'vnc.pid').write_text(str(os.getpid()))
    (runtime/'vnc.port').write_text('45891'); (runtime/'vnc.secret').write_text('fixture8')
    (bindir/'x11vnc').symlink_to(mock)
    env.update(WAYLAND_DISPLAY='', DISPLAY=':1')
    golden('vnc-x11',probe_call('vnc','start'))
    import socket
    with socket.socket(socket.AF_UNIX) as listener:
        listener.bind(str(runtime/'vnc.sock'))
        (bindir/'wayvnc').symlink_to(mock)
        env.update(WAYLAND_DISPLAY='fixture', DISPLAY='')
        value=probe_call('vnc','start')
        assert value['endpoint']==f'unix:{runtime}/vnc.sock'
        value['endpoint']='unix:/fixture/miffan/vnc.sock'; golden('vnc-wayland',value)
    env['MOCK_MAC']='1'
    golden('vnc-macos',probe_call('vnc','start'))
    value=probe_call('probe'); value['cua']['path']='/fixture/bin/cua-driver'; golden('probe-macos',value)
    print('PASS: probe and VNC JSON contracts from isolated capability stubs')
