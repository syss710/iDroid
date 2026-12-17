#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Fills build/ with what a host without Xcode cannot build: the parts of the app that run
# inside iOS (the Metal bundle, the daemons, the audio driver, the camera provider), and the
# GPU stack (gpu-host, reims-vgpu, the Vulkan adapter and its driver), taken from an iDroid
# release APK of the same series. Linux builds ikernel, fwprep and the app itself; the iOS
# SDK builds everything else, so without this scripts/build-apk.sh packs an app that can only
# draw on the CPU (Gpu.Probe.NO_HOST: "no host").
#
#   scripts/guest-payloads-from-apk.sh iDroid-0.10.apk
#
# Take the APK of the release the sources came from (or a close one): the Metal bundle
# records its wire version, which the app checks against its own.
set -eu
[ "$#" -eq 1 ] || { echo "usage: $0 IDROID-RELEASE.apk" >&2; exit 2; }
APK="$1"
[ -f "$APK" ] || { echo "$0: no such file: $APK" >&2; exit 1; }
cd "$(dirname "$0")/.."

T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT INT TERM
unzip -q "$APK" -d "$T" 'lib/*' 'assets/*' || { echo "$0: $APK has no lib/ or assets/" >&2; exit 1; }
LIB="$(ls "$T/lib" | head -1)"
L="$T/lib/$LIB"
[ -d "$L" ] || { echo "$0: no native libraries in $APK" >&2; exit 1; }

take() { # take SOURCE DEST
  [ -f "$1" ] || { echo "$0: $APK has no ${1#"$T"/}" >&2; return 1; }
  mkdir -p "$(dirname "$2")"
  cp "$1" "$2"
}

# The GPU: gpu-host, the library it loads and the library's compile helper are programs in
# the package (scripts/build-gpu.sh builds them from work/src/{reims-vgpu,metal2vulkan}).
take "$L/libgpuhost.so" build/gpu/host/bin/gpu-host
take "$L/libreims_vgpu.so" build/gpu/host/lib/libreims_vgpu.so
take "$L/libreims_vgpu_compile.so" build/gpu/host/bin/reims-vgpu-compile
mkdir -p build/gpu/bundle build/gpu/bundle-watch build/gpu/bundle-mac
for b in gpu gpu-watch gpu-mac; do
  case "$b" in
    gpu) d=build/gpu/bundle ;;
    *) d="build/gpu/bundle-${b#gpu-}" ;;
  esac
  if [ -d "$T/assets/$b/reims-graphics.bundle" ]; then
    rm -rf "$d/reims-graphics.bundle"
    cp -R "$T/assets/$b/reims-graphics.bundle" "$d/"
  fi
done
# The Vulkan adapter and the bundled driver (Mesa's freedreno), and their hooks.
mkdir -p build/gpu/driver
for so in libidroid_vulkan.so libvulkan_freedreno.so libhook_impl.so libmain_hook.so \
          libfile_redirect_hook.so libgsl_alloc_hook.so; do
  take "$L/$so" "build/gpu/driver/$so" || true
done
if [ ! -f build/gpu/driver/LICENSES.txt ]; then
  cat > build/gpu/driver/LICENSES.txt <<'EOF'
== gpu/driver: the Vulkan adapter (libidroid_vulkan.so), its hooks and Mesa's freedreno
driver, from the iDroid release APK this build's payloads came from. The adapter and the
hooks are iDroid's (GPL-3.0-or-later); Mesa is under the MIT license, Vulkan headers under
Apache-2.0. The release's assets/NOTICES.txt holds their full texts:
  unzip -p IDROID-RELEASE.apk assets/NOTICES.txt
EOF
fi

# The guest's parts (macOS and Xcode build these: scripts/build-*.sh, tests/guest):
# the camera provider, the speaker's driver, the daemons, the IPA installer's share sheet.
take "$T/assets/camera/ISP.mediacapture" build/camera/ISP.mediacapture
if [ -d "$T/assets/audio/iDroidAudio.driver" ]; then
  rm -rf build/guest-audio/iDroidAudio.driver
  mkdir -p build/guest-audio
  cp -R "$T/assets/audio/iDroidAudio.driver" build/guest-audio/
fi
if [ -d "$T/assets/audio-mac/iDroidAudio.driver" ]; then
  rm -rf build/guest-audio-mac/iDroidAudio.driver
  mkdir -p build/guest-audio-mac
  cp -R "$T/assets/audio-mac/iDroidAudio.driver" build/guest-audio-mac/
fi
take "$T/assets/daemons/idroid-installd" build/guest-installer/idroid-installd
take "$T/assets/daemons/idroid-pkgclient" build/guest-installer/idroid-pkgclient
take "$T/assets/daemons/idroid-map-snapshot.dylib" build/guest-installer/idroid-map-snapshot.dylib
take "$T/assets/daemons/idroid-sensors.dylib" build/guest-installer/idroid-sensors.dylib
take "$T/assets/daemons/idroid-dns" build/guest-dns/idroid-dns
take "$T/assets/daemons/idroid-location" build/guest-location/idroid-location
take "$T/assets/daemons-mac/idroid-dns" build/guest-dns/idroid-dns-mac
if [ -d "$T/assets/share/Payload" ]; then
  rm -rf build/guest-installer/share/Payload
  mkdir -p build/guest-installer/share
  cp -R "$T/assets/share/Payload" build/guest-installer/share/
fi

echo "guest-payloads-from-apk.sh: $APK ($LIB) unpacked into build/"
