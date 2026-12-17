#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Build BlueZ SBC (LGPL-2.1-or-later) from the pinned upstream release.
set -eu
out=$1
cc=$2
src=work/bt/sbc-2.1
# See docs/bluetooth.md for source archive and checksum.
test -s "$src/sbc/sbc.c" || { echo "Missing $src (see docs/bluetooth.md)" >&2; exit 1; }
mkdir -p "$out/assets/licenses" "$out/lib/arm64-v8a"
cp "$src/COPYING.LIB" "$out/assets/licenses/sbc.txt"
"$cc" -O2 -shared -fPIC -Wl,-z,max-page-size=16384 -Wl,--no-undefined -I "$src/sbc" \
  -o "$out/lib/arm64-v8a/libidroidsbc.so" app/jni/media_sbc.c "$src/sbc/sbc.c" "$src/sbc/sbc_primitives.c"
(cd "$out" && zip -q base.apk lib/arm64-v8a/libidroidsbc.so assets/licenses/sbc.txt)
