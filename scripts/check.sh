#!/usr/bin/env bash
# 交付前自检（POSIX 入口）。逻辑只有一份，在 scripts/check.mjs（BUILD-06）。
#   ./scripts/check.sh
#   CHECK_OFFLINE=1 ./scripts/check.sh
set -euo pipefail
cd "$(dirname "$0")/.."
exec node scripts/check.mjs "$@"
