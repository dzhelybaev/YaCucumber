"""Run a locally installed XMRig using the flight sheet passed by systemd."""
import json
import os
from pathlib import Path


def main():
    credentials = Path(os.environ["CREDENTIALS_DIRECTORY"])
    sheet = json.loads((credentials / "flight-sheet").read_text())
    if sheet["miner"].lower() != "xmrig":
        raise SystemExit("This service requires an XMRig flight sheet.")
    binary = "/usr/local/bin/xmrig"
    arguments = [
        binary,
        "--algo=" + sheet["algorithm"],
        "--url=" + sheet["pool"],
        "--user=" + sheet["wallet"],
    ]
    if sheet["worker"]:
        arguments.append("--rig-id=" + sheet["worker"])
    os.execv(binary, arguments)


if __name__ == "__main__":
    main()
