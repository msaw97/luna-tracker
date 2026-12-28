#!/usr/bin/env bash
# Run only from a reviewed, clean checkout in a private terminal on the signing station.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
exec "$HOME/.local/state/luna-tracker/esp-idf-5.5.2/venv/bin/python" -IB firmware/approve_release.py "$@"
