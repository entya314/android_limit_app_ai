"""Linux/PowerShell 7でBATのPowerShell部分をテスト。USB端末には接続しません。"""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
BATCH = ROOT / 'pc-tools/UpdateFocusDPC.bat'

ADB = r'''
import base64, json, os, shutil, sys
from pathlib import Path
test = os.environ['CASE']
folder = Path(os.environ['FAKE_ROOT'])
args = sys.argv[1:]
def record(value):
    with (folder/'log').open('a') as stream:
        stream.write(value+'\n')
if args == ['-d', 'get-serialno']:
    if test == 'multiple':
        sys.exit(1)
    print('PHONE_1')
    sys.exit()
assert args[:2] == ['-s', 'PHONE_1']
args = args[2:]
if args == ['shell','pm','path','--user','0','io.github.focusdpc']:
    if test != 'missing': print('package:/data/app/test/base.apk')
elif args[0] == 'pull':
    record('pull')
    updated = (folder/'installed').exists() and test != 'stale'
    if not updated and test == 'real':
        shutil.copy(os.environ['OLD_APK'], args[2])
    elif updated:
        shutil.copy(folder/'installed', args[2])
    else:
        Path(args[2]).write_text('old')
elif args[:4] == ['shell','settings','get','global']:
    print('hostname' if args[4]=='private_dns_mode' else 'abc123.dns.nextdns.io')
elif args[:3] == ['shell','content','call']:
    method = args[-1]
    record(method)
    code = {'open':'OPENED','status':'BLOCKED','close':'BLOCKED'}[method]
    if test == 'phone' and method == 'status': code = 'PHONE_OPEN'
    if test == 'bad_open' and method == 'open': sys.exit()
    if test == 'close_failure' and method=='close': sys.exit(1)
    if test == 'active_dns' and method == 'status': code = 'OPEN'
    if test == 'dns_failure' and method == 'close': code = 'DNS_RESTORE_FAILED'
    data = json.dumps(dict(success=code!='DNS_RESTORE_FAILED', code=code,
                           dnsPaused=code in ['OPENED','OPEN'])).encode()
    print('Result: Bundle[{payload='+base64.b64encode(data).decode()+'}]')
elif args[:3] == ['install','-t','-r']:
    record('install')
    if test == 'install_failure': sys.exit(1)
    if test == 'false_success': print('Failure'); sys.exit()
    shutil.copy(args[3], folder/'installed')
    print('Success')
else:
    raise ValueError(args)
'''

GIT = r'''
import os, sys, subprocess
from pathlib import Path
assert sys.argv[-2]=='https://github.com/entya314/android_limit_app_ai.git'
project = Path(sys.argv[-1])/'android_limit_app'
if os.environ['CASE']=='real':
    subprocess.run(['git', *sys.argv[1:]], check=True)
    launcher = """#!/bin/sh
set -eu
grep -q 'abc123.dns.nextdns.io' app/src/main/java/io/github/focusdpc/PolicyConfig.kt
export ANDROID_HOME="$REAL_SDK" ANDROID_SDK_ROOT="$REAL_SDK" JAVA_HOME="$REAL_JDK"
exec sh ./gradlew --offline --max-workers=3 "$@"
"""
else:
    config = project/'app/src/main/java/io/github/focusdpc/PolicyConfig.kt'
    config.parent.mkdir(parents=True)
    config.write_text('const val NEXTDNS_HOSTNAME = "YOUR_ID.dns.nextdns.io"')
    launcher = """#!/bin/sh
set -eu
grep -q 'abc123.dns.nextdns.io' app/src/main/java/io/github/focusdpc/PolicyConfig.kt
if [ "$CASE" = build_failure ]; then exit 2; fi
mkdir -p app/build/outputs/apk/debug
echo new > app/build/outputs/apk/debug/app-debug.apk
"""
path = project/'gradlew.bat'
path.write_text(launcher)
path.chmod(0o755)
'''

def executable(path, code):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text('#!/usr/bin/env python3\n' + code)
    path.chmod(0o755)


def run_case(test, success, actions):
    command = next(line for line in BATCH.read_text().splitlines() if ' -Command "' in line)
    body = command.split(' -Command "', 1)[1][:-1]
    with tempfile.TemporaryDirectory(prefix='phone test ') as folder:
        root = Path(folder)
        sdk = root/'sdk'
        tools = sdk/'build-tools/36.0.0'
        java = root/'jdk/bin/java.exe'
        executable(sdk/'platform-tools/adb.exe', ADB)
        executable(root/'git.exe', GIT)
        (tools/'lib').mkdir(parents=True)
        java.parent.mkdir(parents=True)
        bindings = dict(FOCUS_BATCH=str(BATCH), FOCUS_CLOSE_ONLY='1' if test=='close' else '',
                        ANDROID_HOME=str(sdk), JAVA_HOME=str(root/'jdk'), LOCALAPPDATA=folder,
                        FAKE_ROOT=folder, CASE=test, TMPDIR=folder, PATH=folder+':'+os.environ['PATH'])
        if test == 'real':
            real_sdk = Path(os.environ['ANDROID_HOME'])
            real_jdk = Path(os.environ['JAVA_HOME'])
            real_tools = real_sdk/'build-tools/36.0.0'
            bindings.update(REAL_SDK=str(real_sdk), REAL_JDK=str(real_jdk),
                            OLD_APK=str(ROOT/'app/build/outputs/apk/debug/app-debug.apk'))
            java.symlink_to(real_jdk/'bin/java')
            (tools/'lib/apksigner.jar').symlink_to(real_tools/'lib/apksigner.jar')
            (tools/'aapt2.exe').symlink_to(real_tools/'aapt2')
        else:
            (tools/'lib/apksigner.jar').touch()
            executable(java, """import os, sys
wrong = os.environ['CASE']=='mismatch' and sys.argv[-1].endswith('installed.apk')
print('Signer #1 certificate SHA-256 digest: '+('b' if wrong else 'a')*64)
""")
            executable(tools/'aapt2.exe', """import os, sys
code = 6 if os.environ['CASE']=='downgrade' and sys.argv[-1].endswith('installed.apk') else 5
print(f"package: name='io.github.focusdpc' versionCode='{code}' versionName='beta'")
""")
        result = subprocess.run(['pwsh','-NoProfile','-NonInteractive','-Command',body],
                                env=dict(os.environ, **bindings), capture_output=True, text=True, timeout=300)
        log = (root/'log').read_text().split() if (root/'log').exists() else []
        assert (result.returncode == 0) == success and log == actions.split(), (
            test, result.returncode, log, result.stdout, result.stderr)
        assert not list(root.glob('fdpc-*'))
        print('PASS:',test,flush=True)


if __name__ == '__main__':
    import sys
    sequence = 'pull status status open install close status pull'
    if '--real-build' in sys.argv:
        run_case('real',True,sequence)
    else:
        run_case('success',True,sequence)
        run_case('multiple',False,'')
        run_case('missing',False,'')
        for case in ['phone','build_failure','mismatch','downgrade']:
            run_case(case,False,'pull status')
        run_case('bad_open',False,'pull status status open close status')
        for case in ['install_failure','false_success']:
            run_case(case,False,'pull status status open install close status')
        run_case('active_dns',False,'pull status')
        run_case('dns_failure',False,'pull status status open install close')
        run_case('stale',False,sequence)
        run_case('close_failure',False,'pull status status open install close close close close')
        run_case('close',True,'close status')
