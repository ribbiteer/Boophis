#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copies Google's legacy Android Auto SDK (aauto.aar, proprietary, not in this repository) into
# car-projection/libs/. Needed for the Android Auto entry point (car-projection/). Never commit it.
# usage: bash tools/add-aauto.sh /path/to/aauto.aar
set -e
src=$(realpath "${1:?usage: bash tools/add-aauto.sh /path/to/aauto.aar}")
cd "$(dirname "$0")/.."
# The build is tested with this exact file.
known=99337c3b591ac9670c12b508da38886aedba61dd494f39f5f166f02580ec584b
got=$(sha256sum "$src" | cut -d' ' -f1)
[ "$got" = "$known" ] || echo "Warning: $src (sha256 $got) isn't the tested aauto.aar ($known)." >&2
unzip -l "$src" classes.jar >/dev/null 2>&1 || { echo "$src doesn't look like an .aar" >&2; exit 1; }
mkdir -p car-projection/libs
[ "$src" = "$(realpath -m car-projection/libs/aauto.aar)" ] || cp "$src" car-projection/libs/aauto.aar
ls -la car-projection/libs/aauto.aar
