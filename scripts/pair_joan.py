#!/usr/bin/env python3
"""Deliver the QR invitation to an unpaired debug build over an authorized ADB session."""
import argparse
import os
import pathlib
import shutil
import subprocess
import sys

PACKAGE = "com.personal.pixelagent"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--readouts", action="store_true", help="Enable owner-verified spoken review at home.")
    args = parser.parse_args()
    sdk = pathlib.Path(os.environ.get("ANDROID_HOME", "")) / "platform-tools/adb"
    if not sdk.is_file():
        sdk = pathlib.Path("/opt/homebrew/share/android-commandlinetools/platform-tools/adb")
    adb = [shutil.which("adb") or str(sdk)]
    if os.environ.get("ADB_SERVER_PORT"):
        adb.extend(["-P", os.environ["ADB_SERVER_PORT"]])
    if os.environ.get("ANDROID_SERIAL"):
        adb.extend(["-s", os.environ["ANDROID_SERIAL"]])
    subprocess.run([*adb, "get-state"], check=True)
    command = "cd ~/joan.jetson && .venv/bin/python -m joan_os.mobile_pairing pair --json"
    if args.readouts:
        command += " --readouts"
    with subprocess.Popen(["ssh", "-T", "joan-jetson", command],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as setup:
        try:
            invite = setup.stdout.readline(2049)
            if not invite.startswith(b'{"host":"joan.ciclops.io",') or len(invite) > 2048:
                sys.exit("No valid invitation.")
            # Only the single-use invitation crosses ADB. The phone obtains
            # credentials directly over its pinned TLS connection.
            destination = "no_backup/joan-invitation.json"
            write = (f"run-as {PACKAGE} sh -c 'umask 077; mkdir -p no_backup && "
                     f"cat > {destination} && test $(wc -c < {destination}) -eq {len(invite)}'")
            subprocess.run([*adb, "shell", "-T", write], input=invite, check=True, timeout=10)
            # Resume MainActivity even if an earlier setup attempt is visible.
            subprocess.run([*adb, "shell", "am", "start", "-a", "android.intent.action.MAIN",
                            "-c", "android.intent.category.HOME"], check=True, timeout=10)
            subprocess.run([*adb, "shell", "am", "start", "-W", "-n", PACKAGE + "/.ui.MainActivity"],
                           check=True, timeout=15)
            digits = input("Type the six digits shown in Joan on the unlocked phone. ").strip()
            if len(digits) != 6 or not digits.isdecimal():
                sys.exit("Confirmation cancelled.")
            setup.stdin.write(digits.encode("ascii") + b"\n")
            setup.stdin.flush()
            if setup.wait(timeout=12):
                sys.exit("Pairing failed. Check that Joan is visible and the phone is unlocked.")
        finally:
            if setup.poll() is None:
                setup.terminate()


if __name__ == "__main__":
    main()
