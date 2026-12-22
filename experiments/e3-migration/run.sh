#!/usr/bin/env bash
# E3 一键复现入口（实际逻辑在 remote_run.sh）
set -euo pipefail
exec "$(cd "$(dirname "$0")" && pwd)/remote_run.sh" "$@"
