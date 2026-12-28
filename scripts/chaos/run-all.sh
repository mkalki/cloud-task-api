#!/usr/bin/env bash
# Builds the image once, then runs every chaos scenario on a fresh stack. Exit code 1 if any of them fails.
source "$(dirname "$0")/../lib.sh"

build_image
failed=0
for scenario in scripts/chaos/[a-f]-*.sh; do
    SKIP_BUILD=1 bash "$scenario" || failed=1
done
exit "$failed"
