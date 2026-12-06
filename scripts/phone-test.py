#!/usr/bin/env python3
"""Exercise an installed debug build on one named handset, using two probe UIDs over USB."""
import argparse
import contextlib
import json
import re
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser()
parser.add_argument("serial")
parser.add_argument("profile", type=Path)
parser.add_argument("--sing-box", type=Path, required=True)
parser.add_argument("--adb", default=shutil.which("adb"))
args = parser.parse_args()
caller = [args.adb, "-s", args.serial]
app = "dev.surgebridge.app"
run_id = secrets.token_hex(6)

def adb(*parameters, **kwargs):
    return subprocess.run(caller + list(parameters), check=True, **kwargs)

def shell(*cmd):
    return adb("shell", *cmd, capture_output=True, text=True).stdout.strip()

def stop(proc):
    proc.terminate()
    try:
        proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()

if adb("get-state", text=True, capture_output=True).stdout.strip() != "device" or not shell("pm", "path", app):
    raise SystemExit("Installed, ADB-authorized client required")
if not args.profile.is_file() or not re.fullmatch(r"[A-Za-z0-9_.-]+", args.profile.name):
    raise SystemExit("Supply a local profile with a simple filename")
networks = shell("dumpsys", "connectivity")
if any("NetworkAgentInfo" in line and "Transports: VPN" in line for line in networks.splitlines()):
    raise SystemExit("Disconnect the current VPN before the test")
if shell("settings","get","secure","always_on_vpn_app") not in ("","null", app):
    raise SystemExit("Another always-on VPN is configured")

with contextlib.ExitStack() as cleanup:
    tmp = Path(cleanup.enter_context(tempfile.TemporaryDirectory(prefix="surge-phone-")))
    def server(cmd, name):
        log = cleanup.enter_context((tmp / name).open("wb"))
        proc = subprocess.Popen(cmd, stdout=log, stderr=log)
        cleanup.callback(stop, proc)
        return proc

    server(["python3", ROOT / "scripts/device-probe/origin.py", "--output", tmp], "origin.log")
    for _ in range(100):
        if (tmp / "origin-port").is_file():
            break
        time.sleep(.05)
    http_port = int((tmp / "origin-port").read_text())
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        ss_port = s.getsockname()[1]
    secret = secrets.token_urlsafe(24)
    hosts = {f"{v}-{run_id}.bridge.test": ["127.0.0.1"] for v in ("allow", "block")}
    config = {"log":{"level":"info"},
              "inbounds":[{"type":"shadowsocks", "tag":"usb-ss", "listen":"127.0.0.1","listen_port":ss_port,
                           "method":"chacha20-ietf-poly1305","password":secret}],
              "dns":{"servers":[{"type":"hosts","tag":"hosts","predefined":hosts}],"final":"hosts"},
              "outbounds":[{"type":"direct","tag":"direct"}],"route":{"default_domain_resolver":"hosts","final":"direct"}}
    server_json = tmp / "server.json"
    server_json.write_text(json.dumps(config))
    ss = server([args.sing_box.resolve(),"run","-c",server_json],"ss.log")
    for _ in range(50):
        try:
            with socket.create_connection(("127.0.0.1",ss_port),.2):
                break
        except OSError:
            if ss.poll() is not None:
                raise RuntimeError("Controlled server exited")
            time.sleep(.1)
    def reverse(port):
        allocated = int(adb("reverse","tcp:0","tcp:"+str(port),capture_output=True,text=True).stdout.strip())
        cleanup.callback(subprocess.run, caller+["reverse","--remove","tcp:"+str(allocated)], capture_output=True)
        return allocated
    # SS forwards the original destination port, so the origin uses the same port on both ends.
    adb("reverse","--no-rebind","tcp:"+str(http_port),"tcp:"+str(http_port),capture_output=True)
    cleanup.callback(subprocess.run, caller+["reverse","--remove","tcp:"+str(http_port)], capture_output=True)
    device_ss = reverse(ss_port)
    controlled = f"""[General]
dns-server = system
[Proxy]
USB SS = ss, 127.0.0.1, {device_ss}, encrypt-method=chacha20-ietf-poly1305, password={secret}
[Proxy Group]
Selected route = select, DIRECT, USB SS
[Host]
allow-{run_id}.bridge.test = 127.0.0.1
block-{run_id}.bridge.test = 127.0.0.1
[Rule]
IP-CIDR,192.0.2.0/24,REJECT
DOMAIN,allow-{run_id}.bridge.test,Selected route
DOMAIN,block-{run_id}.bridge.test,REJECT
FINAL,DIRECT
"""
    packages = {"dev.surgebridge.app.test":ROOT/"app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"}
    for flavor in ("alpha","beta"):
        packages["dev.surgebridge.probe."+flavor] = ROOT/f"scripts/device-probe/app/build/outputs/apk/{flavor}/debug/app-{flavor}-debug.apk"
    for name,path in packages.items():
        if "package:"+name in shell("pm","list","packages",name).splitlines():
            raise SystemExit(f"Test package already installed: {name}")
        adb("install","-t",str(path),capture_output=True)
        cleanup.callback(subprocess.run,caller+["uninstall",name],capture_output=True)
    for name,data in (("actual", args.profile.read_bytes()), ("controlled", controlled.encode())):
        target = f"cache/{run_id}-{name}.conf"
        cleanup.callback(subprocess.run,caller+["shell","run-as",app,"rm","-f",target],capture_output=True)
        adb("shell","-T",f"run-as {app} sh -c 'umask 077; cat > {target}'",input=data,capture_output=True)
    cmd = caller+["shell","am","instrument","-w","-r","-e","class","dev.surgebridge.app.PhoneRoutingTest",
                  "-e","runId",run_id,"-e","originPort",str(http_port),"-e","profileName",args.profile.name,
                  "dev.surgebridge.app.test/androidx.test.runner.AndroidJUnitRunner"]
    proc = subprocess.Popen(cmd,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
    cleanup.callback(stop,proc)
    passed = False
    for raw in proc.stdout:
        line = raw.strip()
        if "phoneCheck=" in line or line.startswith(("OK (","Tests run:", "java.lang.", "androidx.test.")):
            print(line,flush=True)
        if line == "OK (1 test)":
            passed = True
    if proc.wait() or not passed:
        raise SystemExit("Phone instrumentation did not pass")
    receipts = {json.loads(line)["requestId"] for line in (tmp/"origin-receipts.jsonl").read_text().splitlines()}
    if receipts != {run_id+"-"+label for label in ("direct","ss","app-ss")}:
        raise SystemExit("Unexpected origin receipts")
    for name in hosts:
        if name not in (tmp/"ss.log").read_text():
            raise SystemExit("No controlled SS receipt for expected domain")
    print("PASS: real authenticated SS, domain and two-UID routing; independent loopback receipts verified")
