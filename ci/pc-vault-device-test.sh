#!/usr/bin/env bash
# Run after device-tests.sh has installed both APKs on the emulator.
set -euo pipefail
umask 077
mkdir -p out
work=$(mktemp -d)
server_pid=
reversed=
cleanup() {
    if [[ -n "$reversed" ]]; then adb reverse --remove "$reversed" >/dev/null || true; fi
    if [[ -n "$server_pid" ]]; then kill "$server_pid" 2>/dev/null || true; wait "$server_pid" 2>/dev/null || true; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

export PYTHONPATH="$PWD/desktop${PYTHONPATH:+:$PYTHONPATH}"
command -v ffmpeg >/dev/null
command -v ffprobe >/dev/null
python3 - "$work" <<'PY' &
from pathlib import Path
import sys
from pcvault_storage import VaultStore, make_server
from pcvault_jobs import CutJobs

folder = Path(sys.argv[1])
key = bytes(range(32))  # Public fixture only.
store = VaultStore(folder / "vault", key)
jobs = CutJobs(folder / "jobs", key)
with make_server(store, "127.0.0.1", 0, "Acceptance PC", cut_handler=jobs.handle) as server:
    (folder / "port").write_text(str(server.server_port))
    server.serve_forever()
PY
server_pid=$!
for ((attempt=0; attempt<120; attempt++)); do
    [[ -s "$work/port" ]] && break
    kill -0 "$server_pid"
    sleep 0.25
done
[[ -s "$work/port" ]]
port=$(cat "$work/port")
adb reverse --no-rebind "tcp:$port" "tcp:$port"
reversed="tcp:$port"
nonce=$(python3 -c 'import secrets; print(secrets.token_hex(16))')
test_class=app.videobrowser.player.pcvault.PcVaultRoundTripDeviceTest
runner=app.videobrowser.player.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -r -e class "$test_class" -e vbVaultFixture 1 \
    -e vbVaultPort "$port" -e vbVaultNonce "$nonce" "$runner" | tr -d '\r' | tee out/pc-vault-device-test.txt
# am instrument can exit zero for a skipped/failed test. Require the per-run proof of completion as well.
grep -Fxq "INSTRUMENTATION_STATUS: vbVaultPassed=$nonce" out/pc-vault-device-test.txt
grep -Eq '^OK \(1 test\)' out/pc-vault-device-test.txt

python3 - "$work" "$nonce" <<'PY'
from pathlib import Path
import json
import subprocess
import sys
from pcvault_crypto import open_container
from vault_gui import saved_clip_choices
from pcvault_storage import VaultStore

root, job = Path(sys.argv[1]), sys.argv[2]
fixture = Path("app/src/androidTest/assets/red.mp4").read_bytes()
key = bytes(range(32))
store = VaultStore(root / "vault", key)
master_id = (root / "jobs" / "results" / job / "master-id").read_text("ascii")
ids = set(store.ids())
assert master_id in ids and len(ids) == 2, "Expected one uploaded original and one PC master"
original_id, = ids - {master_id}
for item, name in ((original_id, "original"), (master_id, "master")):
    output = root / (name + ".mp4")
    with store.path_for(item).open("rb") as encrypted, output.open("wb") as media:
        ident, meta = open_container(key, encrypted, media)
    assert ident.hex() == item and meta["size"] == output.stat().st_size
    if name == "original":
        choices = saved_clip_choices(meta)
        assert len(choices) == 1, "Expected just the enabled Android clip"
        label, start, end = choices[0]
        assert "Acceptance clip" in label and (start, end) == (1250, 3750), "PC clip times differ from the Android selection"
assert (root / "original.mp4").read_bytes() == fixture, "PC vault lost or changed the original"
master = root / "master.mp4"
info = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_streams", "-show_format", "-of", "json", str(master)]))
assert {s["codec_name"] for s in info["streams"]} == {"h264", "aac"}
assert abs(float(info["format"]["duration"]) - 2.5) <= 0.08
subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", str(master), "-f", "null", "-"], check=True)
print("Verified the PC master, preserved original, and Android decoded return.")
PY
