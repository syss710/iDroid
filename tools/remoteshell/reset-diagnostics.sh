#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Put the panel's debug entry back the way it was before the smartBox rounds, and take out the
# scratch files those rounds left behind. Everything here runs on the phone, through rsh.py;
# /data/local/tmp is a path on the device, not on this machine.
#
#     sh tools/remoteshell/reset-diagnostics.sh
#
# What it undoes, all of it written by hand while chasing the box:
#   files/ikernel.args   --log missing,bluetooth --only ... --stderr-for ... --guest-env ...
#   files/o.txt          a redirect target used to read the args back
#   /data/local/tmp/*    the shell-side relay files and stale copies
#
# The args file is restored from files/ikernel.args.bak when that one has content, because that
# is the copy that was there before; otherwise it is emptied, which is also a valid state
# (ikernel takes every default). Nothing else in the panel's data directory is touched.
set -e
here=$(cd "$(dirname "$0")" && pwd)

remote='
R=/data/local/tmp
P=dev.idroid.panel.fork
: > $R/reset.txt && chmod 666 $R/reset.txt
# run-as drops the stdout of the app before it reaches this shell, so every read is redirected
# inside the sh it runs: the file it writes is one this script created 0666 beforehand.
if run-as $P /system/bin/sh -c "test -s files/ikernel.args.bak"; then
  run-as $P /system/bin/sh -c "cp files/ikernel.args.bak files/ikernel.args; cat files/ikernel.args > $R/reset.txt"
else
  run-as $P /system/bin/sh -c ": > files/ikernel.args; echo emptied-no-backup > $R/reset.txt"
fi
run-as $P /system/bin/sh -c "rm -f o.txt"
rm -f $R/a.txt $R/b.txt $R/c.txt $R/d.txt $R/e.txt $R/f.txt $R/g.b64 $R/h.txt $R/l.txt \
      $R/o2.txt $R/o3.txt $R/o4.txt $R/o5.txt $R/out.txt $R/q.txt $R/w.b64 $R/x.txt \
      $R/z.txt $R/z9 $R/args $R/ik.args $R/ikernel.args $R/z_ikernel.args \
      $R/z_accessory-route $R/z_accessory-if $R/z_accessory-v4 $R/z_ikernel.log \
      $R/t_ikernel.log $R/t_radio.log $R/t_kernel.log $R/t_idroid.log 2>/dev/null || true
echo ---args-now---
cat $R/reset.txt
rm -f $R/reset.txt
'

python3 "$here/rsh.py" "$remote"
