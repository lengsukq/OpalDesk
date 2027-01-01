#!/usr/bin/env bash
# Dynamically discovers the local gcc include directories bindgen needs.
#
# bindgen (used by ffmpeg-sys-next / xkbcommon-sys) cannot resolve glibc's
# `#include_next <limits.h>` chain on some distro combinations without gcc's
# own header directory in the clang search path. The correct paths are
# machine-specific (gcc version and multiarch tuple differ per distro), so
# they are discovered from the local gcc instead of being hardcoded into
# .cargo/config.toml.
#
# Usage (from the shell you build in):
#   source scripts/bindgen-env.sh
#   cargo build --release
#
# The script is idempotent and no-ops with a warning when no usable gcc is
# found (many distro/toolchain combinations work without this workaround).

set -euo pipefail

GCC_BIN="${GCC:-gcc}"
if ! command -v "$GCC_BIN" >/dev/null 2>&1; then
    echo "bindgen-env.sh: '$GCC_BIN' not found; leaving BINDGEN_EXTRA_CLANG_ARGS unchanged" >&2
    return 0 2>/dev/null || exit 0
fi

GCC_VERSION="$("$GCC_BIN" -dumpversion)"
GCC_INCLUDE_DIR="$("$GCC_BIN" -print-file-name=include)"
MULTIARCH="$(dpkg-architecture -qDEB_HOST_MULTIARCH 2>/dev/null || true)"

ARGS="-I${GCC_INCLUDE_DIR}"
if [ -n "$MULTIARCH" ]; then
    ARGS="-I/usr/include/${MULTIARCH} ${ARGS}"
fi

export BINDGEN_EXTRA_CLANG_ARGS="${ARGS}"
echo "bindgen-env.sh: BINDGEN_EXTRA_CLANG_ARGS='${BINDGEN_EXTRA_CLANG_ARGS}' (gcc ${GCC_VERSION})" >&2
