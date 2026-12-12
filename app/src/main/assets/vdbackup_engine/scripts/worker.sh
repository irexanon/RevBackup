#!/system/bin/sh
# ======================================================================
#  VD BACKUP  ::  root backup & restore, no grant prompt
#  Full app/data backup & restore as root: KernelSU/APatch/Magisk WebUI.
#
#  Copyright (C) 2026  VD171
#  SPDX-License-Identifier: AGPL-3.0-or-later
#
#  Free software under the GNU AGPL v3 or later. NETWORK COPYLEFT: run a
#  modified version, even as a service, and you MUST offer its source.
#
#  Site           : https://vd171.ru
#  Site           : https://vd.priv8.ru
#  Site           : https://vd171.github.io/VD-Modules/
#  Source         : https://github.com/VD171/VD-Backup
#  GitHub         : @VD171 https://github.com/VD171
#  XDA-Developers : @VD171 https://xdaforums.com/m/vd171.4699873/
#  XDA thread     : https://xdaforums.com/t/VD-Backup.4807267/
#  Telegram       : @VD_Priv8 https://t.me/VD_Priv8
#  Channel        : @Priv8_VD https://t.me/Priv8_VD
#  Discord        : @VD.Priv8 https://discord.com/users/1296831918989639721
#  E-mail         : vd.priv8@pm.me
# ======================================================================
#
#  Detached engine (setsid by helper.sh). Runs the backup/restore
#  pipeline as an independent root process and reports progress to
#  logs/progress-<opid>.json. Closing the WebUI does NOT stop it.
#
#  Modes: Full (tar.zst), Snapshot (restic), Mirror (rclone/rsync). Items:
#  apk + data + data_de + obb + external + media, with SELinux/uid-gid/xattr/
#  mode preservation. Encryption via age. Destinations: local, rclone, restic,
#  Google Drive companion. Runtime permissions, AppOps and (opt-in) SSAID are
#  restored; verify, dry-run and restore-test are supported.

d="${0%/*}"; [ "$d" = "$0" ] && d="."; MODDIR="$(cd "$d/.." 2>/dev/null && pwd || echo "${d%/*}")"
. "$MODDIR/scripts/common.sh"   # VD-Kit shared SSOT (STATE/BIN/PATH/JQ, jstr/ok/err/jget/cfg/valid_pkg, wrappers, sysmount + staging + ABX + audit_line)
# Secrets (remote credentials, the age keypair, the rclone config) live on CREDENTIAL-
# ENCRYPTED storage, locked until first unlock (BFU), NOT in /data/adb (device-encrypted,
# readable before first unlock). secrets_init MOVES any legacy secrets out of the DE tree
# permanently (historical installs kept them in /data/adb). See docs/SECURITY.md.
SECRETS=/data/misc_ce/0/vdbackup
ce_ready() { [ "$(getprop sys.user.0.ce_available)" = true ]; }
secrets_init() {
  [ -f "$SECRETS/.init" ] && return 0
  ce_ready || return 1
  mkdir -p "$SECRETS/creds" "$SECRETS/keys" 2>/dev/null || return 1
  for _s in creds keys; do
    _o="/data/adb/vdbackup/$_s"; [ -d "$_o" ] || continue
    if [ -n "$(ls -A "$_o" 2>/dev/null)" ]; then
      cp -a "$_o/." "$SECRETS/$_s/" 2>/dev/null || continue        # copy failed: keep the source
      _ok=1; for _g in "$_o"/*; do [ -e "$_g" ] && { [ -e "$SECRETS/$_s/$(basename "$_g")" ] || _ok=0; }; done
      [ "$_ok" = 1 ] && rm -rf "$_o"                               # only drop the source once every file landed
    else rm -rf "$_o"; fi
  done
  if [ -f /data/adb/vdbackup/rclone.conf ]; then
    cp -a /data/adb/vdbackup/rclone.conf "$SECRETS/rclone.conf" 2>/dev/null && [ -f "$SECRETS/rclone.conf" ] && rm -f /data/adb/vdbackup/rclone.conf
  fi
  chmod 700 "$SECRETS" "$SECRETS/creds" "$SECRETS/keys" 2>/dev/null
  for _f in "$SECRETS/creds"/* "$SECRETS/keys"/* "$SECRETS/rclone.conf"; do [ -f "$_f" ] && chmod 600 "$_f" 2>/dev/null; done
  restorecon -R "$SECRETS" 2>/dev/null
  : > "$SECRETS/.init"
}
secrets_init 2>/dev/null
# restic shells out to rclone for rclone: repos; point it at the module config.
export RCLONE_CONFIG="$SECRETS/rclone.conf"
APPLY_BUSY="$STATE/apply.busy"   # VDLU apply-busy marker: present while any op runs (detach creates, cleanup drops)
# Backups live on credential-encrypted, user-visible storage (/sdcard/VDBackup,
# per Android user), NOT in /data/adb (device-encrypted, readable before first
# unlock). BACKUPS is resolved per operation from the target user $U (see backup()).
backups_dir() { printf '/data/media/%s/VDBackup' "${1:-0}"; }
# The remote-only build staging root: one random dir per op (cached, so every call in the op returns
# the same path); cleanup() frees it, boot-sweep reaps it after a -9. The staging primitives
# (_stage_new/_stage_free/STAGEREG) come from common.sh; _stage_new sets STAGE_NEW (never echoes).
staging_root() {
  [ -n "${_STAGEROOT:-}" ] || { _stage_new && _STAGEROOT="$STAGE_NEW"; }
  printf '%s' "$_STAGEROOT"
}
# Whether this backup keeps NO local copy (its data lives only at the destination). The user's
# .local_copy toggle governs it: true keeps a local copy always; otherwise a backup is remote-only on
# destinations that can be listed and restored on their own, Telegram (the channel is the index), an
# rclone remote (listed/pulled/deleted via rclone-list/-pull/-delete) and a non-default local dir (the
# dir is the store). gdrive has rclone-style remote ops (gdrive-list/-pull/-delete) but they are NOT
# yet verified on-device, so gdrive deliberately stays keep-local (absent from the case) until proven;
# to enable gdrive remote-only after a real end-to-end test, add `gdrive` to the telegram|rclone case.
remote_only() {
  [ "$(cfg .local_copy)" = true ] && return 1
  case "$DTYPE" in
    telegram|rclone) return 0 ;;
    local) [ -n "$DPATH" ] && [ "$DPATH" != "$BACKUPS" ] && return 0 ;;
  esac
  return 1
}

CLOUD="$STATE/bin"                 # on-demand cloud binaries (rclone/restic), fetched + sha256-verified
CLOUD_MANIFEST="$MODDIR/etc/cloud_addons.json"
# common.sh resolved BIN and put it first on PATH/LD_LIBRARY_PATH; prepend the on-demand cloud-addon dir too.
export PATH="$BIN:$CLOUD:$PATH"
export LD_LIBRARY_PATH="$BIN/lib:$CLOUD/lib:${LD_LIBRARY_PATH:-}"

# ABX-aware system-XML editing (is_abx / abx_to_xml / xml_to_abx / xml_edit) comes from common.sh.

ssaid_restore() {
  _p="$1"; _u="$2"; _val="$3"
  _pq="$(printf '%s' "$_p" | sed 's/[.]/\\./g')"   # package used as a grep/sed PATTERN: escape the dots so a name like com.x.y matches literally, not as a wildcard
  _f="/data/system/users/$_u/settings_ssaid.xml"; [ -f "$_f" ] || { audit "ssaid no file $_p"; return 0; }
  _sse() {  # <in-xml> <out-xml>: normalize to one <setting/> per line (the standalone converter may
    # emit one long line), then update-or-insert this package's value so the per-package edit can
    # never touch a neighbour's value.
    _stag="$(grep -o '<settings[^>]*>' "$1" | head -1)"; [ -n "$_stag" ] || _stag='<settings version="-1">'
    grep -o '<setting [^>]*>' "$1" | sed -E 's@ */?>$@ />@' > "$1.body"
    _old="$(grep "package=\"$_pq\"" "$1.body" | grep -o 'value="[0-9a-fA-F]*"' | head -1 | sed 's/value="//;s/"//')"
    if grep -q "package=\"$_pq\"" "$1.body"; then
      sed -i -E "/package=\"$_pq\"/ s/value=\"[0-9a-fA-F]+\"/value=\"$_val\"/" "$1.body"
    else
      _uid="$(stat -c %u "/data/user/$_u/$_p" 2>/dev/null)"; case "$_uid" in ''|*[!0-9]*) rm -f "$1.body"; return 1 ;; esac
      _nid="$(grep -o 'id="[0-9]*"' "$1.body" | grep -o '[0-9]*' | sort -n | tail -1)"; _nid=$(( ${_nid:-0} + 1 ))
      printf '<setting id="%s" name="%s" value="%s" package="%s" defaultValue="%s" defaultSysSet="true" tag="null" />\n' \
        "$_nid" "$_uid" "$_val" "$_p" "$_val" >> "$1.body"
    fi
    { printf "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n%s\n" "$_stag"; cat "$1.body"; printf '</settings>\n'; } > "$2"
    rm -f "$1.body"
  }
  _ssv() {  # <chk-xml>: the target package must carry the new value after the ABX round trip
    grep -o '<setting [^>]*>' "$1" 2>/dev/null | grep "package=\"$_pq\"" | grep -q "value=\"$_val\""
  }
  if xml_edit "$_f" _sse '<setting ' _ssv "$STATE/ssaid_backups"; then
    audit "ssaid restored $_p old=${_old:-none} new=$_val backup=$XMLEDIT_BAK (applies after reboot)"
  else audit "ssaid restore skipped or failed, live untouched $_p"; fi
}

# Per-app network policy (opt-in). Some ROMs (LineageOS and derivatives) store a per-app
# "deny network" toggle as a <uid-policy uid=.. policy=..> entry in /data/system/netpolicy.xml
# (ABX), keyed by uid, not an AppOp, so it is not carried by the permission/appops path.
# On restore the app gets a fresh uid, so the captured policy is written for the
# NEW uid: decode the ABX, update-or-insert the uid-policy, verify a round-trip, back up the
# live file byte-exact, then overwrite. Applies after reboot (the service caches it).
netpolicy_restore() {   # <pkg> <user> <policy-int>
  _p="$1"; _u="$2"; _pol="$3"
  case "$_pol" in ''|*[!0-9]*|0) return 0 ;; esac   # nothing to restore for no/zero policy
  _nuid="$(stat -c %u "/data/user/$_u/$_p" 2>/dev/null)"; case "$_nuid" in ''|*[!0-9]*) audit "netpolicy no uid $_p"; return 0 ;; esac
  # Preferred: apply the policy through NetworkPolicyManager (setUidPolicy), which applies it
  # live and persists it itself. Editing netpolicy.xml behind the running service is unreliable
  #, NPMS rewrites that file, so the offline edit never took even after a reboot.
  # The XML path below stays as a fallback for ROMs where the framework call is unavailable.
  if [ -f "$MODDIR/etc/vdbackup_helper.dex" ]; then
    _hr="$(LD_LIBRARY_PATH= app_process -Djava.class.path="$MODDIR/etc/vdbackup_helper.dex" \
        /system/bin ru.vd171.vdbackup.Helper netpolicy-set "$_nuid" "$_pol" 2>/dev/null)"
    case "$_hr" in *'"ok":true'*) audit "netpolicy restored via framework $_p uid=$_nuid policy=$_pol resp=$_hr"; return 0 ;; esac
    audit "netpolicy framework did not stick ($_hr), falling back to xml $_p"
  fi
  _f=/data/system/netpolicy.xml; [ -f "$_f" ] || { audit "netpolicy no file $_p"; return 0; }
  _npe() {  # <in-xml> <out-xml>: update the uid-policy in place, or insert it (nested </policy-list>
    # style, or flat self-closed <policy-list/> as on A17/Infinity-X where entries are siblings).
    if grep -q "<uid-policy uid=\"$_nuid\"" "$1"; then
      sed -E "s@(<uid-policy uid=\"$_nuid\" policy=)\"[0-9]+\"@\1\"$_pol\"@" "$1" > "$2"
    elif grep -q '</policy-list>' "$1"; then
      sed "s@</policy-list>@<uid-policy uid=\"$_nuid\" policy=\"$_pol\" />\n</policy-list>@" "$1" > "$2"
    elif grep -q '<policy-list' "$1"; then
      sed "s@\(<policy-list[^>]*>\)@\1\n<uid-policy uid=\"$_nuid\" policy=\"$_pol\" />@" "$1" > "$2"
    else return 1; fi
  }
  _npv() { grep -q "<uid-policy uid=\"$_nuid\" policy=\"$_pol\"" "$1"; }
  if xml_edit "$_f" _npe '<uid-policy ' _npv "$STATE/netpolicy_backups"; then
    audit "netpolicy restored $_p uid=$_nuid policy=$_pol backup=$XMLEDIT_BAK (applies after reboot)"
  else audit "netpolicy fallback skipped or failed, live untouched $_p"; fi
}

# enter the init mount namespace (correct view under Magisk)
# exec_ns (init mount-ns) and fw (framework tools: clean env + system-only PATH) come from common.sh.

# prefer bundled binaries, fall back to whatever the ROM provides
bin_or() { if [ -x "$BIN/$1" ]; then echo "$BIN/$1"; elif [ -x "$CLOUD/$1" ]; then echo "$CLOUD/$1"; else echo "$1"; fi; }
TAR="$(bin_or tar)"; ZSTD="$(bin_or zstd)"; AGE="$(bin_or age)"; JQ="$(bin_or jq)"
GZIP="$(bin_or gzip)"; RCLONE="$(bin_or rclone)"; RSYNC="$(bin_or rsync)"; RESTIC="$(bin_or restic)"
SQLITE="$(bin_or sqlite3)"; CURL="$(bin_or curl)"

# Android's /system/bin/sh (mksh) does 32-bit integer arithmetic in BOTH $(( ))
# and test's -gt/-lt, so byte values over ~2 GB overflow (free space, app sizes)
# and the space guards misfire. jq is 64-bit: use it for the KiB->byte multiply,
# the running sums, and the comparisons. nmul: KiB*1024. nsum: a+b. ngt: a>b.
nmul() { case "${1:-}" in ''|*[!0-9]*) echo 0; return ;; esac; "$JQ" -n "$1 * 1024"; }
nsum() { "$JQ" -n "${1:-0} + ${2:-0}" 2>/dev/null || echo 0; }
ngt()  { [ "$("$JQ" -n "(${1:-0}) > (${2:-0})" 2>/dev/null)" = true ]; }

# pick tar flags by implementation: GNU tar does xattr/acl/caps + selinux; toybox
# tar does modes/owner + --selinux (labels) but not per-file xattr/caps.
TARHELP="$("$TAR" --help 2>&1)"
if   echo "$TARHELP" | grep -q -- '--xattrs';  then TARC="--acls --xattrs --selinux -p"   # GNU tar (captures user.*/security.* + selinux)
elif echo "$TARHELP" | grep -q -- '--selinux'; then TARC="--selinux"                                          # toybox tar
else TARC="-p"; fi
# Extraction hardening (restore runs as root). The real guard is archive_safe/
# scan_members (a tar -t pre-scan that refuses absolute or '..' members before any
# write); GNU tar also strips leading '/' by default. --no-absolute-names is only an
# extra belt-and-suspenders and is NOT accepted by every build (GNU tar 1.35 rejects
# it), so use it only when this tar actually lists it; empty otherwise. TARX =
# preserve + (optional) hardening; NAN = just the optional hardening for staging.
if echo "$TARHELP" | grep -q -- '--no-absolute-names'; then NAN="--no-absolute-names"; else NAN=""; fi
TARX="$TARC $NAN"

VERB="$1"; OPID="$2"; ARGS_B64="$3"
PROG="$LOGS/progress-$OPID.json"
ARGS="$(printf '%s' "$ARGS_B64" | base64 -d 2>/dev/null)"

# Survive Android's low-memory killer. A bulk backup backgrounds the root manager and the
# user opens other apps (camera, etc.); without this the LMK kills this detached worker
# mid-op (seen on MIUI: op frozen at "preparing", pid alive, no output). Root can lower its
# own oom score; children inherit it. Best-effort wakelock keeps the CPU alive with the
# screen off. Both are released/harmless on exit.
echo -1000 > /proc/$$/oom_score_adj 2>/dev/null || true
echo "vdbackup_$OPID" > /sys/power/wake_lock 2>/dev/null || true
_release_wakelock() { echo "vdbackup_$OPID" > /sys/power/wake_unlock 2>/dev/null || true; }
# Release the wakelock + restore state on EVERY exit path. The clean-exit path and the
# termination signals all run through the single EXIT trap (cleanup). SIGKILL cannot be
# trapped, but the oom_score_adj above makes the LMK pick something else first.
# A second trap on a signal REPLACES the first, so a standalone `trap _release_wakelock EXIT`
# here would be silently overridden by the `trap cleanup EXIT` that follows, leaving a
# cleanly-finished worker's wakelock held and the device awake. The release is folded into
# cleanup, and the signals are routed into the same trap.
# also reap this op's staging transients (dump/xe/ic/batch/restore/...): a kill anywhere,
# even during preparing (before the per-op DEST trap in do_backup arms), leaves no scratch.
# optionally bring back an app that freeze() quiesced for a consistent snapshot (it was running
# when the op started). Best-effort launcher nudge, only when the user turned on "relaunch after
# backup". Runs from cleanup(), which a batch skips per item (the parent cleans up), so batch runs
# do not flip each app to the foreground; it is the single manual/one-app op that gets its app back.
relaunch_thawed() {
  [ -n "${_THAW:-}" ] || return 0
  [ "$(cfg .relaunch_apps)" = true ] && fw monkey -p "$_THAW" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
  _THAW=""
}
cleanup() {
  _release_wakelock; verifier_restore; relaunch_thawed
  rm -f "$LOGS/$OPID.pid"; [ -n "$OPID" ] && rm -rf "$STATE/staging/"*"$OPID"* 2>/dev/null
  _stage_free_all   # free every staging root registered this op (remote-only build + per-item APK staging)
  # VDLU apply-busy: our pid file is gone now; drop the marker only if no OTHER op is still live, so a
  # concurrent/auto backup keeps the updater deferred until the last one ends (a dead op's pid self-heals).
  _ab=0
  for _pf in "$LOGS"/*.pid; do
    [ -e "$_pf" ] || continue
    case "$_pf" in */scheduler.loop.pid) continue ;; esac
    _pp=$(cat "$_pf" 2>/dev/null); [ -n "$_pp" ] || continue
    kill -0 "$_pp" 2>/dev/null || continue
    # guard against PID reuse: only treat the op as live if the live pid is really its worker
    # (launched with the opid in argv), not an unrelated process that recycled the pid.
    _oid="$(basename "$_pf" .pid)"
    # a sibling wedged in D-state makes reading its /proc/cmdline block forever (same hang
    # class the freeze() running-check guards); read it detached and give up after ~3s. On
    # give-up, treat the sibling as live (keep apply.busy deferred), never hang cleanup().
    _abf="$STATE/.abchk.$OPID.$_pp"; rm -f "$_abf" "$_abf.t"
    ( { if tr '\0' ' ' < "/proc/$_pp/cmdline" 2>/dev/null | grep -qF "$_oid"; then echo 1; else echo 0; fi; } > "$_abf.t" && mv -f "$_abf.t" "$_abf" 2>/dev/null ) & _abp=$!
    _abw=0; while [ ! -f "$_abf" ] && kill -0 "$_abp" 2>/dev/null; do sleep 0.2; _abw=$((_abw + 1)); [ "$_abw" -ge 15 ] && break; done
    if [ ! -f "$_abf" ]; then kill -9 "$_abp" 2>/dev/null; rm -f "$_abf" "$_abf.t"; _ab=1; break; fi
    _abr="$(cat "$_abf" 2>/dev/null)"; rm -f "$_abf"
    [ "$_abr" = 1 ] && { _ab=1; break; }
  done
  [ "$_ab" = 0 ] && rm -f "$APPLY_BUSY"
}
trap cleanup EXIT
trap 'exit 143' TERM
trap 'exit 130' INT
trap 'exit 129' HUP

# jstr/jget/cfg/valid_pkg come from common.sh (VD-Kit shared SSOT)
# progx: progress with optional rich fields (speed/ETA/N-of-M/current item) for the
# WebUI. The first five JSON fields (opid/percent/phase/item/done) are unchanged; rate/
# eta/n/of/cur are extra and optional (empty string / 0 = unknown).
# progx <percent> <phase> <item> <rate> <eta> <n> <of> <cur>
progx() {
  # in a batch the n/of/cur fields carry the app position (app i of N), overriding the
  # per-op extras, so the UI shows overall progress while one worker drives the whole list.
  if [ "${IN_BATCH:-0}" = 1 ]; then set -- "$1" "$2" "$3" "$4" "${BATCH_ETA:-}" "${BATCH_I:-0}" "${BATCH_N:-0}" "${BATCH_CUR:-}"; fi
  _pxn="$6"; case "$_pxn" in ''|*[!0-9]*) _pxn=0 ;; esac
  _pxo="$7"; case "$_pxo" in ''|*[!0-9]*) _pxo=0 ;; esac
  printf '{"opid":"%s","percent":%s,"phase":"%s","item":"%s","done":false,"rate":"%s","eta":"%s","n":%s,"of":%s,"cur":"%s"}\n' \
    "$OPID" "$1" "$(jstr "$2")" "$(jstr "$3")" "$(jstr "$4")" "$(jstr "$5")" "$_pxn" "$_pxo" "$(jstr "$8")" > "$PROG.tmp" && mv -f "$PROG.tmp" "$PROG"; }
prog() {  # prog <percent> <phase> <item> (back-compat: no rich extras)
  progx "$1" "$2" "$3" "" "" 0 0 ""; }
# Batch ETA: an EMA of per-app wall time x the apps left, formatted as a short duration for
# the eta field (only meaningful in a batch; local single ops leave eta empty). jq keeps the
# math 64-bit/float-safe on mksh, matching the nsum/ngt pattern.
_fmt_dur() { _s="${1:-}"; case "$_s" in ''|*[!0-9]*) echo ""; return ;; esac
  if [ "$_s" -ge 3600 ]; then echo "$((_s/3600))h$(((_s%3600)/60))m"
  elif [ "$_s" -ge 60 ]; then echo "$((_s/60))m$((_s%60))s"; else echo "${_s}s"; fi; }
_batch_eta() { _d="${1:-0}"; case "$_d" in ''|*[!0-9]*) _d=0 ;; esac
  _ema="$("$JQ" -n --argjson p "${_ema:-0}" --argjson x "$_d" 'if $p<=0 then $x else ((0.4*$x)+(0.6*$p)) end' 2>/dev/null)"; case "$_ema" in ''|null) _ema=0 ;; esac
  _rem=$(( ${BATCH_N:-0} - ${BATCH_I:-0} )); [ "$_rem" -ge 0 ] || _rem=0
  _es="$("$JQ" -n --argjson e "${_ema:-0}" --argjson r "$_rem" '($e*$r)|floor' 2>/dev/null)"; case "$_es" in ''|null|*[!0-9]*) _es=0 ;; esac
  BATCH_ETA="$(_fmt_dur "$_es")"; }
finish() { # finish <ok> <code>; inside a batch it records the per-app result instead of
  # writing the terminal state, so one app's end does not end the whole batch op.
  if [ "${IN_BATCH:-0}" = 1 ]; then LAST_OK="$1"; LAST_CODE="$2"; return 0; fi
  printf '{"opid":"%s","percent":100,"phase":"finished","done":true,"ok":%s,"code":"%s"}\n' \
    "$OPID" "$1" "$2" > "$PROG.tmp" && mv -f "$PROG.tmp" "$PROG"; }
audit() { audit_line "$(printf '"op":"%s","opid":"%s","detail":"%s"' "$VERB" "$OPID" "$(jstr "$1")")"; }   # VB wrapper over common.sh audit_line (stamps ts + appends)

# localized notification strings (21 languages); English is the fallback.
[ -f "$MODDIR/etc/notify.sh" ] && . "$MODDIR/etc/notify.sh"
[ -f "$MODDIR/etc/curl-ca.sh" ] && . "$MODDIR/etc/curl-ca.sh"

# Resolve a package name to its localized app label (dex helper, same call as
# do_backup); memoized per process so the start/done pair spawns app_process once.
# Empty when unresolved or the dex is absent, so the caller keeps the package name.
notify_label() {
  case "$_NOTIFY_LBL_PKG" in "$1") printf '%s' "$_NOTIFY_LBL_VAL"; return 0 ;; esac
  _nlv=""
  [ -f "$MODDIR/etc/vdbackup_helper.dex" ] && _nlv="$(LD_LIBRARY_PATH= app_process \
      -Djava.class.path="$MODDIR/etc/vdbackup_helper.dex" /system/bin \
      ru.vd171.vdbackup.Helper label "$1" "${U:-0}" 2>/dev/null | "$JQ" -r '.label // empty' 2>/dev/null)"
  _NOTIFY_LBL_PKG="$1"; _NOTIFY_LBL_VAL="$_nlv"; printf '%s' "$_nlv"
}

# Android notification from root (no companion). notify <key> <name>; key is one of
# backup_start|backup_done|restore_start|restore_done. Language from cfg .language.
# A package-like name (special/path/adb have no dot) is shown as its real app label.
notify() {
  _nl="$(cfg .language)"; case "$_nl" in ""|null|auto) _nl=en ;; esac
  _nn="$2"; case "$_nn" in *.*) _lbl="$(notify_label "$_nn")"; [ -n "$_lbl" ] && _nn="$_lbl" ;; esac
  if command -v vdb_notify_msg >/dev/null 2>&1; then _nm="$(vdb_notify_msg "$_nl" "$1" "$_nn")"; else _nm="$_nn"; fi
  fw cmd notification post -t "VDBackup" "vdbackup_$OPID" "$_nm" >/dev/null 2>&1 && return 0
  [ -f "$MODDIR/etc/vdbackup_helper.dex" ] && LD_LIBRARY_PATH= app_process -Djava.class.path="$MODDIR/etc/vdbackup_helper.dex" \
      /system/bin ru.vd171.vdbackup.Helper notify "VDBackup" "$_nm" >/dev/null 2>&1; }


# active network transport: wifi | mobile | other | unknown. Layered detection so
# it works across ROMs: dumpsys active default network, legacy NetworkInfo, then
# the default route interface.
net_transport() {
  _d="$(fw dumpsys connectivity 2>/dev/null)"
  _id="$(printf '%s' "$_d" | sed -n 's/.*[Aa]ctive default network[^0-9]*\([0-9][0-9]*\).*/\1/p' | head -1)"
  if [ -n "$_id" ]; then
    case "$(printf '%s' "$_d" | grep -m1 "network{$_id}")" in
      *TRANSPORT_WIFI*)     echo wifi;   return ;;
      *TRANSPORT_CELLULAR*) echo mobile; return ;;
    esac
  fi
  case "$(printf '%s' "$_d" | grep -iE 'type: (WIFI|MOBILE).*CONNECTED' | head -1)" in
    *WIFI*)   echo wifi;   return ;;
    *MOBILE*) echo mobile; return ;;
  esac
  case "$(exec_ns ip route show default 2>/dev/null | sed -n 's/.* dev \([^ ]*\).*/\1/p' | head -1)" in
    wlan*)                       echo wifi ;;
    rmnet*|ccmni*|v4-rmnet*|pdp*) echo mobile ;;
    "")                          echo unknown ;;
    *)                           echo other ;;
  esac
}
# net_guard: enforce the user's network_policy before a cloud transfer. On a
# violation it finishes the op with ERR_NET_POLICY and returns 1 (caller: || return).
net_guard() {
  _pol="$(cfg .network_policy)"
  # "off": the user disabled network transfers entirely, block every cloud op regardless of
  # the active transport. wifi/mobile gate by transport; anything else = unrestricted.
  case "$_pol" in
    off) audit "network policy OFF: cloud transfer blocked $PKG"; finish false ERR_NET_POLICY; return 1 ;;
    wifi|mobile) ;;
    *) return 0 ;;
  esac
  _tr="$(net_transport)"
  [ "$_tr" = "$_pol" ] && return 0
  audit "network policy block need=$_pol have=$_tr $PKG"
  finish false ERR_NET_POLICY
  return 1
}

# pm install-create flags: -r replace, -t allow test, -d allow downgrade,
# --bypass-low-target-sdk-block where the platform supports it (so an older or old-targetSdk
# build restores), and -g to grant the requested runtime permissions at install. Without -g a
# FRESH install (restore after uninstall) comes up with perms revoked and restricted ones (SMS,
# CALL_LOG, CONTACTS) not whitelisted, so fwstate_apply's plain `pm grant` silently fails on
# them; -g gives the same baseline an over-install keeps, then fwstate_apply refines grant/revoke
# to match the backup exactly.
# force-stop the target app for a consistent snapshot, but NEVER the Drive
# companion (could be mid-upload) or the framework itself.
freeze() {
  case "$1" in ru.vd171.vdbackup|android|system|"") return 0 ;; esac
  # Only quiesce an app that is actually running: a stopped app's data is already at rest.
  # ROBUSTNESS: a process wedged in uninterruptible (D) state anywhere on the device makes a
  # pidof (/proc cmdline scan) block for good, and a D-state read ignores signals, so `timeout`
  # is powerless. Run the running-check DETACHED and give up after ~8s: a hung check must never
  # hang the whole backup. On give-up, proceed as if the app could not be quiesced (back it up
  # live), exactly like the active-VPN path below. The abandoned pidof lingers until reboot;
  # harmless. On a healthy device the file appears at once, so there is no added latency.
  _frzf="$STATE/staging/.frz.$OPID.$1"; rm -f "$_frzf" "$_frzf.t"; mkdir -p "$STATE/staging" 2>/dev/null
  ( pidof "$1" > "$_frzf.t" 2>/dev/null; mv -f "$_frzf.t" "$_frzf" 2>/dev/null ) & _frzp=$!
  _frzw=0; while [ ! -f "$_frzf" ] && kill -0 "$_frzp" 2>/dev/null; do sleep 0.2; _frzw=$((_frzw + 1)); [ "$_frzw" -ge 40 ] && break; done
  if [ ! -f "$_frzf" ]; then kill -9 "$_frzp" 2>/dev/null; rm -f "$_frzf.t"; audit "quiesce: running-check timed out for $1 (wedged /proc?), backing up live"; return 0; fi
  _frzr="$(cat "$_frzf" 2>/dev/null)"; rm -f "$_frzf"
  [ -n "$_frzr" ] || return 0
  # Never kill the ACTIVE VPN: killing the process that owns a live tun tears down the device's
  # routing and can wedge networking for the rest of the batch. Only when a tun/ppp link is
  # actually UP (a VPN is routing) do we check whether THIS app is a VpnService; if so, back up
  # its (static) data live instead, no kill, no teardown. The `ip` check is cheap and local, so
  # the dumpsys only runs in the rare case a VPN is up.
  if ip -o link show 2>/dev/null | grep -E ': (tun|ppp)[0-9]' | grep -q 'UP'; then
    if fw dumpsys package "$1" 2>/dev/null | grep -q 'permission android.permission.BIND_VPN_SERVICE'; then
      audit "quiesce: not killing active-VPN app $1 (tun up), backing up live"; return 0
    fi
  fi
  # Quiesce by SIGKILLing the app's own processes directly, a kernel syscall, NOT
  # `am force-stop`. Every `am`/`cmd activity force-stop` is an ActivityManager binder
  # transaction, and ~100-120 of them in a bulk backup exhaust the binder/transaction buffer
  # ("Failure calling service activity: Failed transaction (2147483646)"), which failed the
  # rest of the batch and left the run hung. Limiting force-stop to running apps
  # only still moves the wall to ~120, the AMS call itself is the problem. kill makes
  # ZERO AMS calls, so it scales to any number of apps. Kill every process of the app's uid
  # (the main process AND its :sub-processes, which a `pidof` comm match alone would miss).
  # Only for an app uid: a system app can share uid 1000 with system_server, and killing that
  # whole uid soft-reboots the phone, so a system-range uid falls back to the pidof match (which
  # only hits the named app's processes). Android uid = userId*100000 + appId; appId >= 10000 is
  # a real app. Read the per-user data dir so the right user's app is measured.
  _THAW="$1"   # a running app is being quiesced; cleanup() relaunches it if the toggle is on
  _fu="$(stat -c %u "/data/user/${U:-0}/$1" 2>/dev/null)"
  case "$_fu" in ''|*[!0-9]*) _fu=0 ;; esac
  if [ $(( _fu % 100000 )) -lt 10000 ]; then kill -9 $(pidof "$1" 2>/dev/null) 2>/dev/null || true; return 0; fi
  for _fd in /proc/[0-9]*; do
    [ "$(stat -c %u "$_fd" 2>/dev/null)" = "$_fu" ] && kill -9 "${_fd##*/}" 2>/dev/null
  done
  return 0
}
PM_FLAGS=""
pm_install_flags() {
  if [ -z "$PM_FLAGS" ]; then
    PM_FLAGS="-r -t -d -g"
    fw pm install-create --help 2>&1 | grep -q 'bypass-low-target-sdk-block' \
      && PM_FLAGS="$PM_FLAGS --bypass-low-target-sdk-block"
  fi
  printf '%s' "$PM_FLAGS"
}
# Install-source attribution for a (re)installed APK, applied AT INSTALL TIME via
# install-create -i (pm set-installer is rejected for uid 0, so it must be the session
# installer). Default spoofs the source to the Play Store, because most apps and
# attestation read installerPackageName and a restored app otherwise looks sideloaded.
# Toggle: per-op arg .spoof_installer overrides cfg .spoof_installer (default true).
# When spoofing is off, fall back to the captured installer ($1) for fidelity; when that
# is empty too, no -i (honest sideload). NOTE: initiatingPackageName (the session creator,
# always the shell here) and originatingPackageName are NOT forgeable through pm.
installer_flag() {   # <captured-installer>; echoes "-i <pkg>" or nothing
  _sp="$(jget "$ARGS" '.spoof_installer')"
  case "$_sp" in true|false) ;; *) _sp="$(cfg .spoof_installer)"; case "$_sp" in true|false) ;; *) _sp=true ;; esac ;; esac
  if [ "$_sp" = true ]; then
    _ip="$(cfg .spoof_installer_pkg)"; { [ -z "$_ip" ] || [ "$_ip" = null ]; } && _ip=com.android.vending
    printf -- '-i %s' "$_ip"; return
  fi
  case "$1" in ''|null) ;; *) printf -- '-i %s' "$1" ;; esac
}
# After install (+ any spoof) read the LIVE install source back and record it, so the
# activity log shows what actually stuck, and warn if the spoof did not take (Swift
# Backup verifies getInstallSourceInfo the same way). Audit-only, never fails the restore.
verify_install_source() {
  _ivs="$(fw dumpsys package "$PKG" 2>/dev/null)"
  _inst="$(printf '%s' "$_ivs" | sed -n 's/.*installerPackageName=\([^ ,}]*\).*/\1/p' | head -1)"
  _init="$(printf '%s' "$_ivs" | sed -n 's/.*[iI]nitiatingPackageName=\([^ ,}]*\).*/\1/p' | head -1)"
  audit "install-source $PKG: installer=${_inst:-none} initiating=${_init:-none}"
  _vsp="$(jget "$ARGS" '.spoof_installer')"; case "$_vsp" in true|false) ;; *) _vsp="$(cfg .spoof_installer)"; case "$_vsp" in true|false) ;; *) _vsp=true ;; esac ;; esac
  if [ "$_vsp" = true ]; then
    _vw="$(cfg .spoof_installer_pkg)"; { [ -z "$_vw" ] || [ "$_vw" = null ]; } && _vw=com.android.vending
    [ "$_inst" = "$_vw" ] || audit "install-source WARN $PKG: installer=${_inst:-none} expected=$_vw (spoof did not stick)"
  fi
}
# Set or clear an app's install source in /data/system/packages.xml for an app that is
# ALREADY installed (no reinstall, and pm set-installer is refused for uid 0). Reuses
# the ssaid/netpolicy xml_edit safety: decode (ABX) -> edit ONLY the target package's
# opening tag -> re-encode -> round-trip validate -> byte-exact backup (never
# auto-removed) -> atomic swap preserving owner/mode/context. Applies after the next
# reboot (PM caches packages.xml). Any failure leaves the live file untouched. Returns
# 0 only when the live file was actually swapped.
#   clear: look like a genuine system app. Preinstalled apps carry no installer,
#          installInitiator, installOriginator or installerUid, only packageSource="0";
#          a store installer on a system-mounted app is a stealth tell, so a system app
#          is cleared to match the real ones.
#   store: look store-installed: installer and installInitiator set to the store package,
#          packageSource="0". Strips any prior values first, so it works whether or not
#          the attributes were already present.
# Audits the old source and the new one and records the backup path for rollback.
install_source_set() {   # <pkg> <clear|store> [installer-pkg]
  _p="$1"; _ism="$2"; _iip="${3:-com.android.vending}"; _f=/data/system/packages.xml
  _pq="$(printf '%s' "$_p" | sed 's/[.]/\\./g')"   # package used as a grep/sed PATTERN: escape the dots so the name matches literally, not as a wildcard
  valid_pkg "$_iip" || _iip=com.android.vending   # a crafted installer value (&, /, ") must never reach the sed replacement
  [ -f "$_f" ] || { audit "install-source no packages.xml $_p"; return 1; }
  _isold=""
  _ise() {  # <in-xml> <out-xml>: capture the old source, then set or clear it
    grep -q "<package name=\"$_pq\" " "$1" || return 1
    _isold="$(grep -oE "<package name=\"$_pq\"[^>]*" "$1" | head -1 | grep -oE '(installer|installInitiator|installOriginator)="[^"]*"' | tr '\n' ' ')"
    # strip the source attributes, then insert the wanted ones fresh after the package
    # name, so the edit is correct whether or not the attribute was already present
    # (an absent packageSource must still become "0", not stay missing).
    if [ "$_ism" = clear ]; then
      sed "/<package name=\"$_pq\" /{s/ installer=\"[^\"]*\"//; s/ installInitiator=\"[^\"]*\"//; s/ installOriginator=\"[^\"]*\"//; s/ installerUid=\"[^\"]*\"//; s/ packageSource=\"[^\"]*\"//; s/<package name=\"$_pq\" /<package name=\"$_p\" packageSource=\"0\" /;}" "$1" > "$2" 2>/dev/null
    else
      sed "/<package name=\"$_pq\" /{s/ installer=\"[^\"]*\"//; s/ installInitiator=\"[^\"]*\"//; s/ installOriginator=\"[^\"]*\"//; s/ installerUid=\"[^\"]*\"//; s/ packageSource=\"[^\"]*\"//; s/<package name=\"$_pq\" /<package name=\"$_p\" installer=\"$_iip\" installInitiator=\"$_iip\" packageSource=\"0\" /;}" "$1" > "$2" 2>/dev/null
    fi
  }
  _isv() {  # <chk-xml>: the edit must survive the ABX round trip
    if [ "$_ism" = clear ]; then
      ! grep "<package name=\"$_pq\" " "$1" | grep -qE '(installer|installInitiator|installOriginator|installerUid)="'
    else
      grep "<package name=\"$_pq\" " "$1" | grep -q "installer=\"$_iip\"" \
        && grep "<package name=\"$_pq\" " "$1" | grep -q "installInitiator=\"$_iip\""
    fi
  }
  if xml_edit "$_f" _ise '<package name=' _isv "$STATE/pkgxml_backups"; then
    _isnew="$([ "$_ism" = clear ] && echo 'cleared (system-like)' || echo "installer=$_iip installInitiator=$_iip")"
    printf '{"ts":"%s","op":"install-source","opid":"%s","detail":"%s"}\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "${OPID:-cli}" \
      "$(jstr "$_p mode=$_ism old=[${_isold:-none}] new=$_isnew backup=$XMLEDIT_BAK (applies after reboot)")" >> "$LOGS/audit.jsonl"
    return 0
  fi
  audit "install-source $_ism failed, live untouched $_p"; return 1
}
# Restore path: make a restored app look store-installed. Thin wrapper over
# install_source_set store, which now also sets installerPackageName, so there is no
# residue when the installer applied at install time differs from the spoof target.
deep_spoof_installer() {   # <pkg> <installer-pkg>
  install_source_set "$1" store "$2"
}
# the APK install verifier can hang or prompt on pm install-commit; disable it for
# the restore and put the previous value back afterwards (both upstreams do this).
VERIFIER_OLD=""
PKGVERIF_OLD=""
verifier_off() {
  # Recover the TRUE pre-disable values from a surviving snapshot (a prior op was -9 killed before
  # its restore ran, so the live settings are already disabled and reading them now would lose the
  # original); otherwise snapshot the live values and PERSIST them, so the boot-sweep can put them
  # back if THIS op is killed before verifier_restore runs. Uses the modern user-consent knob, not
  # the legacy package_verifier_enable, whose presence is a fidelity tell.
  if [ -f "$STATE/verifier.snap" ]; then
    VERIFIER_OLD="$(sed -n 1p "$STATE/verifier.snap" 2>/dev/null)"
    PKGVERIF_OLD="$(sed -n 2p "$STATE/verifier.snap" 2>/dev/null)"
  else
    VERIFIER_OLD="$(fw settings get global verifier_verify_adb_installs 2>/dev/null)"
    PKGVERIF_OLD="$(fw settings get global package_verifier_user_consent 2>/dev/null)"
    printf '%s\n%s\n' "$VERIFIER_OLD" "$PKGVERIF_OLD" > "$STATE/verifier.snap.tmp" 2>/dev/null && mv -f "$STATE/verifier.snap.tmp" "$STATE/verifier.snap" 2>/dev/null
  fi
  fw settings put global verifier_verify_adb_installs 0 2>/dev/null
  # also decline Play Protect scanning around the install
  fw settings put global package_verifier_user_consent -1 2>/dev/null
}
verifier_restore() {
  # restore the EXACT prior state, DELETING a knob that was absent (a forced value where stock has
  # none is itself a tell on a stealth device).
  case "$VERIFIER_OLD" in ""|null|"null") fw settings delete global verifier_verify_adb_installs 2>/dev/null ;; *) fw settings put global verifier_verify_adb_installs "$VERIFIER_OLD" 2>/dev/null ;; esac
  case "$PKGVERIF_OLD" in ""|null|"null") fw settings delete global package_verifier_user_consent 2>/dev/null ;; *) fw settings put global package_verifier_user_consent "$PKGVERIF_OLD" 2>/dev/null ;; esac
  rm -f "$STATE/verifier.snap" 2>/dev/null   # clean restore ran: no stale snapshot for the boot-sweep to act on
  VERIFIER_OLD=""; PKGVERIF_OLD=""
}
# wait for the freshly installed app's data dir to exist before chown (it may lag
# a moment after install-commit; without this the chown is silently skipped).
# Wait for the package manager to (re)create an app's data dir after install, so the live uid and
# SELinux context can be read before we chown the restored tree onto it. A large app on a slow
# device can take well over 5s; 15s avoids a race that left LIVEU=0 and the data root-owned and
# unreadable by the app. Returns 1 if the dir never appears, so callers can tell.
wait_datadir() { _w=0; while [ "$_w" -lt 75 ]; do [ -d "$1" ] && return 0; exec_ns sleep 0.2 2>/dev/null; _w=$((_w+1)); done; return 1; }
# install_ok <op>: after a restore's APK-install step, the package must actually be installed for
# $U, otherwise we would chown/restore data into a package that is not there. Fail ERR_INSTALL
# instead (restore() already does this inline; snapshot/mirror/import did not).
install_ok() {
  fw pm path --user "$U" "$PKG" >/dev/null 2>&1 && return 0
  audit "$1: APK install failed for $PKG"; finish false ERR_INSTALL; return 1
}

# Re-map ownership + SELinux label of a restored tree onto the freshly installed app.
# Uses LIVEU/LIVEG/LIVECTX captured from the fresh install by the caller.
#  - internal data (data/data_de): chown to the live uid/gid, then chcon the live context
#    so THIS install's per-app MCS categories land on every file. restorecon only applies
#    the base file_contexts label and does not recompute those categories on some ROMs, so
#    the backup's stale categories would persist and the app gets EACCES on its own data.
#  - external trees (external/obb/media on the emulated volume): the app reaches them via
#    FUSE, which enforces uid/gid, so the backup's OLD uid must be remapped or the app
#    cannot read its own files. Group differs per tree: Android/data=ext_data_rw(1078),
#    Android/obb=ext_obb_rw(1079), Android/media=media_rw(1023). Their context carries no
#    access-blocking category, so restorecon re-derives it portably.
remap_restored() {   # <type> <target>
  case "$1" in
    data|data_de)
      if [ "${LIVEU:-0}" != 0 ]; then exec_ns chown -hR "$LIVEU:$LIVEG" "$2" 2>/dev/null
      else audit "remap: live uid unresolved for $PKG ($1); data left root-owned, app may not read it"; fi
      case "$LIVECTX" in
        *:object_r:*:c[0-9]*) exec_ns chcon -R "$LIVECTX" "$2" 2>/dev/null || exec_ns restorecon -R "$2" 2>/dev/null ;;
        *) exec_ns restorecon -R "$2" 2>/dev/null ;;
      esac ;;
    external|obb|media)
      case "$1" in external) _eg=1078 ;; obb) _eg=1079 ;; *) _eg=1023 ;; esac
      [ "${LIVEU:-0}" != 0 ] && exec_ns chown -hR "$LIVEU:$_eg" "$2" 2>/dev/null
      exec_ns restorecon -R "$2" 2>/dev/null ;;
    *) exec_ns restorecon -R "$2" 2>/dev/null ;;
  esac
}

# Capture the framework state a reinstall resets (runtime permissions, AppOps, Doze
# exemption, notification-listener + accessibility grants, disabled flag, installer) as
# a JSON object shaped like the manifest's .permissions + .package. The Full backup
# embeds the same fields inline in its manifest; Snapshot and Mirror write this to a
# meta.json so restore has permission/appops parity regardless of mode. Keep
# the shape in sync with the manifest block and with fwstate_apply.
fwstate_capture() {   # echoes JSON on stdout; uses $PKG $U
  _df="$STATE/staging/fwdump.$OPID"; fw dumpsys package "$PKG" > "$_df" 2>/dev/null
  _fperms="$(sed -n '/^Packages:/,/^[^ ]/p' "$_df" | sed -n "/^ *User $U:/,/^ *User [0-9]/p" | sed -n '/runtime permissions:/,/^$/p' | grep 'granted=' | while IFS= read -r ln; do
      nm="${ln%%:*}"; nm="$(printf '%s' "$nm" | tr -d ' \t')"
      case "$ln" in *granted=true*) g=true ;; *) g=false ;; esac
      [ -n "$nm" ] && printf '%s\t%s\n' "$nm" "$g"
    done)"
  _fpj="$(printf '%s\n' "$_fperms" | "$JQ" -R -s 'split("\n")|map(select(length>0)|split("\t")|{name:.[0],granted:(.[1]=="true")})')"; [ -n "$_fpj" ] || _fpj='[]'
  _faoj="$(fw cmd appops get --user "$U" "$PKG" 2>/dev/null | "$JQ" -R -s '
      split("\n")|map(select(test(": "))
        |{op:(.|sub("^ +";"")|split(":")[0]), mode:(.|split(": ")[1]|split(";")[0])}
        |select(.op|test("^[A-Z][A-Z0-9_]*$")))')"; [ -n "$_faoj" ] || _faoj='[]'
  # uid-mode AppOps (LineageOS and similar store a revoked permission as a UID-scoped
  # "ignore" here, which the package-scoped get above misreports; capture it cleanly and
  # restore it at uid scope so those revocations survive a restore.
  _fauid="$(stat -c %u "/data/user/$U/$PKG" 2>/dev/null)"; _fauoj='[]'
  case "$_fauid" in ''|*[!0-9]*) : ;; *)
    _fauoj="$(fw cmd appops get --uid "$_fauid" 2>/dev/null | "$JQ" -R -s '
      split("\n")|map(select(test("^[A-Z][A-Z0-9_]+: "))
        |{op:(.|split(": ")[0]), mode:(.|split(": ")[1]|split(";")[0]|sub(" .*";""))}
        |select(.mode|test("^(ignore|deny|foreground)$")))')"; [ -n "$_fauoj" ] || _fauoj='[]' ;;
  esac
  _fpe="$(printf '%s' "$PKG" | sed 's/\./\\./g')"
  _fdoze=false; fw dumpsys deviceidle whitelist 2>/dev/null | grep -qE "(^|,)$_fpe(,|\$)" && _fdoze=true
  _fnl="$(fw /system/bin/settings --user "$U" get secure enabled_notification_listeners 2>/dev/null | tr ':' '\n' | grep "^$PKG/" | "$JQ" -R -s 'split("\n")|map(select(length>0))')"; [ -n "$_fnl" ] || _fnl='[]'
  _facc="$(fw /system/bin/settings --user "$U" get secure enabled_accessibility_services 2>/dev/null | tr ':' '\n' | grep "^$PKG/" | "$JQ" -R -s 'split("\n")|map(select(length>0))')"; [ -n "$_facc" ] || _facc='[]'
  _fen="$(sed -n "/^ *User $U:/s/.*enabled=\([0-9]*\).*/\1/p" "$_df" | head -1)"; case "$_fen" in ''|*[!0-9]*) _fen=0 ;; esac
  _fins="$(sed -n 's/.*installerPackageName=\([^ ]*\).*/\1/p' "$_df" | head -1)"; case "$_fins" in null|"") _fins="" ;; esac
  rm -f "$_df"
  "$JQ" -n --argjson perms "$_fpj" --argjson appops "$_faoj" --argjson appops_uid "$_fauoj" --argjson doze "$_fdoze" \
    --argjson nl "$_fnl" --argjson acc "$_facc" --argjson enabled "$_fen" --arg installer "$_fins" \
    '{permissions:{runtime:$perms, appops:$appops, appops_uid:$appops_uid, doze_whitelisted:$doze, notification_listeners:$nl, accessibility_services:$acc}, package:{enabled:$enabled, installer:$installer}}'
}

# Apply the framework state a reinstall resets, from a manifest or a snapshot/mirror
# meta.json (same shape): runtime permissions, AppOps, Doze exemption, notification-
# listener + accessibility grants, and the disabled flag. Shared by all three restore
# engines so permission/appops fidelity does not depend on the backup mode.
fwstate_apply() {   # <json-file>; uses $PKG $U
  _mf="$1"; [ -f "$_mf" ] || return 0
  "$JQ" -c '.permissions.runtime[]?' "$_mf" 2>/dev/null | while IFS= read -r row; do
    name="$(printf '%s' "$row" | "$JQ" -r '.name')"; g="$(printf '%s' "$row" | "$JQ" -r '.granted')"
    [ -n "$name" ] && [ "$name" != null ] || continue
    if [ "$g" = "true" ]; then fw pm grant  --user "$U" "$PKG" "$name" 2>/dev/null
    else                        fw pm revoke --user "$U" "$PKG" "$name" 2>/dev/null; fi
  done
  fw cmd appops reset --user "$U" "$PKG" 2>/dev/null
  "$JQ" -c '.permissions.appops[]?' "$_mf" 2>/dev/null | while IFS= read -r row; do
    op="$(printf '%s' "$row" | "$JQ" -r '.op')"; mode="$(printf '%s' "$row" | "$JQ" -r '.mode')"
    [ -n "$op" ] && [ "$op" != null ] && [ -n "$mode" ] || continue
    fw cmd appops set --user "$U" "$PKG" "$op" "$mode" 2>/dev/null
  done
  # uid-mode AppOps restored at the freshly installed uid (differs per device/reinstall);
  # this is where LineageOS-style permission revocations live, so they survive.
  _nuid="$(stat -c %u "/data/user/$U/$PKG" 2>/dev/null)"
  case "$_nuid" in ''|*[!0-9]*) : ;; *)
    "$JQ" -c '.permissions.appops_uid[]?' "$_mf" 2>/dev/null | while IFS= read -r row; do
      op="$(printf '%s' "$row" | "$JQ" -r '.op')"; mode="$(printf '%s' "$row" | "$JQ" -r '.mode')"
      [ -n "$op" ] && [ "$op" != null ] && [ -n "$mode" ] || continue
      fw cmd appops set --uid "$_nuid" "$op" "$mode" 2>/dev/null
    done ;;
  esac
  [ "$("$JQ" -r '.permissions.doze_whitelisted // false' "$_mf" 2>/dev/null)" = true ] && \
    fw dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1
  _fw_secure_append() {   # <secure-key> <component>
    _cur="$(fw /system/bin/settings --user "$U" get secure "$1" 2>/dev/null)"
    case "$_cur" in null|"") _cur="" ;; esac
    case ":$_cur:" in *":$2:"*) return 0 ;; esac
    fw /system/bin/settings --user "$U" put secure "$1" "${_cur:+$_cur:}$2" 2>/dev/null
  }
  "$JQ" -r '.permissions.notification_listeners[]?' "$_mf" 2>/dev/null | while IFS= read -r _c; do
    [ -n "$_c" ] && _fw_secure_append enabled_notification_listeners "$_c"; done
  "$JQ" -r '.permissions.accessibility_services[]?' "$_mf" 2>/dev/null | while IFS= read -r _c; do
    [ -n "$_c" ] && _fw_secure_append enabled_accessibility_services "$_c"; done
  [ -n "$("$JQ" -r '.permissions.accessibility_services[0]? // empty' "$_mf" 2>/dev/null)" ] && \
    fw /system/bin/settings --user "$U" put secure accessibility_enabled 1 2>/dev/null
  _fren="$("$JQ" -r '.package.enabled // 0' "$_mf" 2>/dev/null)"
  case "$_fren" in 2|3) fw pm disable-user --user "$U" "$PKG" 2>/dev/null ;; esac
}

# Encryption: age with a scrypt passphrase ($PW), so a backup decrypts on any PC
# with just the passphrase (`age -d`), no device keyfile needed. age reads the
# passphrase from a controlling terminal, which a detached root process lacks, so it
# runs under a pty (util-linux `script`). The data goes via a staged file, never
# through the pty (a pty would corrupt binary). Produces standard scrypt-stanza files.
SCRIPT="$(bin_or script)"
enc_age() { # <outfile> ; reads plaintext on stdin, writes an age scrypt file
  # transient plaintext buffer (age -p reads a file, not a pipe): root-only under /data/adb, rm'd below, boot-swept
  _ep="$STATE/staging/enc.$OPID.$$"; cat > "$_ep"
  # paths go through the environment, never spliced into the -c string: a path with a
  # double-quote would otherwise break out and run as root inside `script`.
  printf '%s\n%s\n' "$PW" "$PW" | AGE_BIN="$AGE" AGE_IN="$_ep" AGE_OUT="$1" "$SCRIPT" -qec 'exec "$AGE_BIN" -p -o "$AGE_OUT" "$AGE_IN"' /dev/null >/dev/null 2>&1
  _er=$?; rm -f "$_ep"; return $_er
}
dec_age() { # <infile> ; writes the decrypted plaintext of an age scrypt file to stdout
  _dp="$STATE/staging/dec.$OPID.$$"
  printf '%s\n' "$PW" | AGE_BIN="$AGE" AGE_IN="$1" AGE_OUT="$_dp" "$SCRIPT" -qec 'exec "$AGE_BIN" -d -o "$AGE_OUT" "$AGE_IN"' /dev/null >/dev/null 2>&1
  cat "$_dp" 2>/dev/null; rm -f "$_dp"
}
# Passphrase encryption needs the bundled `age` AND a pty provider (`script`): age reads
# the passphrase from a controlling terminal, so enc_age/dec_age run it under `script`. An
# install whose bundled binaries are incomplete (e.g. a stale/partial module missing
# `script`) would otherwise fail every encrypt/decrypt with a generic ERR_TRANSFER; this
# smoke-tests both so callers report ERR_CRYPTO_UNAVAIL up front, with an actionable message.
crypto_available() {
  { [ -x "$AGE" ] || command -v age >/dev/null 2>&1; } || return 1
  "$SCRIPT" -qec true /dev/null >/dev/null 2>&1   # script present AND a pty can be allocated
}
# stored default passphrase for a backup, the app's own if set, else the global one; empty if
# neither. Root-only under SECRETS/creds (0600, CE), set write-only from the UI and never read back.
default_pass() {
  [ -f "$SECRETS/creds/pass.app.$1" ] && { cat "$SECRETS/creds/pass.app.$1"; return; }
  [ -f "$SECRETS/creds/pass.global" ] && cat "$SECRETS/creds/pass.global"
}

# --- metadata privacy: encrypt the metadata sidecars, keep the backup PORTABLE ---------------
# An encrypted backup must not leak metadata (permissions, app label, icon, sizes, SELinux context,
# the file listing) to an attacker who only has the backup FILES (a synced copy, a removed SD card).
# But two HARD rules constrain the fix: the WebUI must list FAST without the passphrase, AND a backup
# must stay PORTABLE (restore + list on any other device / PC with just the passphrase, nothing tied
# to this device). Those pull apart, so besides the passphrase-encrypted data + full manifest, an
# encrypted backup carries a tiny LISTING stub (package/label/icon/version/date/mode/types) in TWO
# encrypted copies:
#   - stub.dev.age  : encrypted to a DEVICE age keypair (public encrypts, private stays local in CE).
#                     THIS device lists fast with the local private key, no passphrase. Not portable
#                     (only this device's key opens it), a convenience, never the source of truth.
#   - stub.pass.age : encrypted to the PASSPHRASE (age scrypt), like the data. PORTABLE, any other
#                     device/PC lists it after one session unlock (enter the passphrase once). This is
#                     what keeps a moved backup identifiable. age forbids mixing scrypt + keypair in
#                     one file, hence two tiny copies.
# The dir name stays `<pkg>/<TS_VC>` (NOT hashed): a device-keyed hash would break cross-device transit
# (another device cannot map the hash back to the package), and a passphrase-keyed hash would need the
# passphrase just to list/prune. So the package name is the ONE accepted residual in the path; every
# sensitive field is encrypted. An attacker with the files reads neither stub (needs the device key OR
# the passphrase). Graceful: if the device key is wiped, listing falls back to the passphrase stub.
AGEKEYGEN="$(bin_or age-keygen)"
device_keys() {   # ensure the device age keypair exists (reuses the keygen keypair); return 1 on failure
  mkdir -p "$SECRETS/keys" 2>/dev/null; chmod 700 "$SECRETS/keys" 2>/dev/null
  if [ ! -f "$SECRETS/keys/age.pub" ] || [ ! -f "$SECRETS/keys/age.key" ]; then
    "$AGEKEYGEN" -o "$SECRETS/keys/age.key" 2>/dev/null \
      && sed -n 's/^# public key: //p' "$SECRETS/keys/age.key" | head -1 > "$SECRETS/keys/age.pub" || return 1
  fi
  chmod 600 "$SECRETS/keys/age.key" "$SECRETS/keys/age.pub" 2>/dev/null
  [ -s "$SECRETS/keys/age.pub" ]
}
enc_stub_dev() {   # <outfile> ; reads stub JSON on stdin, encrypts to the device PUBLIC key (X25519, fast)
  _sp="$STATE/staging/stub.$OPID.$$"; cat > "$_sp"
  AGE_BIN="$AGE" AGE_PUB="$SECRETS/keys/age.pub" AGE_IN="$_sp" AGE_OUT="$1" sh -c 'exec "$AGE_BIN" -R "$AGE_PUB" -o "$AGE_OUT" "$AGE_IN"' >/dev/null 2>&1
  _sr=$?; rm -f "$_sp"; return $_sr
}
dec_stub_dev() {   # <infile> ; decrypts a device-key stub with the local PRIVATE key to stdout (no passphrase)
  AGE_BIN="$AGE" AGE_KEY="$SECRETS/keys/age.key" AGE_IN="$1" sh -c 'exec "$AGE_BIN" -d -i "$AGE_KEY" "$AGE_IN"' 2>/dev/null
}
# the same metadata-privacy treatment for the Full app backup AND the special / path / adb backups.
# seal_meta turns a plaintext manifest.json into manifest.full.age (passphrase) + a thin non-sensitive
# marker + a dual listing stub (device-key for fast local listing, passphrase for a portable one).
# The marker is kind-aware, so the app marker (which has `mode`, no `kind`) stays byte-identical while
# a special/path/adb marker carries `kind`. The caller passes the jq filter for ITS listing stub and
# gates on its own use_*_age. seal_index encrypts a generated plaintext file index (the biggest leak
# for path/adb). All reuse the app's enc_age/enc_stub_dev/device_keys.
seal_meta() {   # <dest> <jq-stub-filter> ; 0 on success, 1 on failure (caller does finish false ERR_META_ENC)
  _sm="$1"; _smm="$_sm/manifest.json"
  "$JQ" -c "$2" "$_smm" > "$_sm/.stub.$OPID" 2>/dev/null
  enc_age "$_sm/stub.pass.age" < "$_sm/.stub.$OPID" || { rm -f "$_sm/.stub.$OPID"; return 1; }
  device_keys && enc_stub_dev "$_sm/stub.dev.age" < "$_sm/.stub.$OPID"
  rm -f "$_sm/.stub.$OPID"
  enc_age "$_sm/manifest.full.age" < "$_smm" || return 1
  sha256sum "$_smm" | cut -d' ' -f1 > "$_sm/manifest.full.age.sha256"
  "$JQ" -c '{format_version, created_at, created_epoch, mode, encrypted:true} + (if .kind then {kind:.kind} else {} end)' "$_smm" > "$_sm/.m.$OPID" \
    && mv -f "$_sm/.m.$OPID" "$_smm"
  sha256sum "$_smm" | cut -d' ' -f1 > "$_smm.sha256"
  return 0
}
seal_index() {   # <dest> <index-filename> ; encrypt a generated file index in place (<f> -> <f>.age), 0/1
  [ -f "$1/$2" ] || return 0
  enc_age "$1/$2.age" < "$1/$2" && rm -f "$1/$2" || { rm -f "$1/$2.age"; return 1; }
}
reveal_mani() {   # <ref> <out> ; decrypt manifest.full.age with $PW to <out> + verify sha. 0=ok 1=wrong-pass 2=sha
  dec_age "$1/manifest.full.age" > "$2" 2>/dev/null
  [ -s "$2" ] || { rm -f "$2"; return 1; }
  if [ -f "$1/manifest.full.age.sha256" ] && [ "$(sha256sum "$2" | cut -d' ' -f1)" != "$(cat "$1/manifest.full.age.sha256")" ]; then rm -f "$2"; return 2; fi
  return 0
}

# compression (write): none | zstd[:N] | gzip | lz4. gzip is the universal
# "compatibility mode"; lz4 (via zstd) is offered too. reads stdin, writes stdout.
comp() { case "$1" in
  none) cat ;; gzip) "$GZIP" -c ;; lz4) "$ZSTD" -q -T0 --format=lz4 ;;
  zstd:*) "$ZSTD" -q -T0 "-${1#zstd:}" ;; *) "$ZSTD" -q -T0 -10 ;; esac; }   # -T0: compress the big data dirs on all cores
comp_ext() { case "$1" in none) echo tar ;; gzip) echo tar.gz ;; lz4) echo tar.lz4 ;; *) echo tar.zst ;; esac; }
# decompress by filename (lz4 via zstd, so DataBackup imports also work).
# package names are [A-Za-z0-9._] and never start with a dot, so "." / ".." or a
# slash can't turn "/data/user/$U/$PKG" or "$BACKUPS/$PKG" into a parent path.
# valid_pkg comes from common.sh (VD-Kit shared SSOT)
decomp() { case "$1" in
  *.tar.gz*) "$GZIP" -dc "$1" ;; *.tar.lz4*) "$ZSTD" -dq --format=lz4 -c "$1" ;;
  *.tar.zst*) "$ZSTD" -dqc "$1" ;; *.tar*) cat "$1" ;; *) "$ZSTD" -dqc "$1" ;; esac; }

# Anti-path-traversal guard. Restore extracts tar archives AS ROOT, so a tampered
# backup/import/special archive must never escape its target dir. scan_members reads
# a tar listing on stdin and returns non-zero if any member is an absolute path or
# holds a ".." component; archive_safe lists an archive (decrypting/decompressing by
# encryption flag + filename) and returns 0 only when every member is contained.
# Callers run this BEFORE the destructive wipe + extraction and abort on failure.
scan_members() {
  # an EMPTY listing is NOT safe: a wrong age passphrase (or a corrupt/truncated archive)
  # decrypts to nothing and tar -t lists nothing; returning 0 here would let the caller wipe
  # the live target before an extract that restores nothing (data loss). Require >=1 member.
  _seen=0
  while IFS= read -r _m; do
    _seen=1
    case "$_m" in /*|..|../*|*/../*|*/..) return 1 ;; esac
  done
  [ "$_seen" = 1 ]
}
archive_safe() {   # <archive> <enc:none|age|age-scrypt>; 0 = safe, 1 = unsafe
  { case "$2" in
      age|age-scrypt) dec_age "$1" | { case "$1" in
          *.tar.gz*) "$GZIP" -dc ;; *.tar.lz4*) "$ZSTD" -dq --format=lz4 -c ;;
          *.tar.zst*) "$ZSTD" -dqc ;; *) cat ;; esac; } ;;
      *) decomp "$1" ;;
    esac; } | exec_ns "$TAR" -t 2>/dev/null | scan_members
}

# media_own [-R] <path>: create <path> and give it the ownership + SELinux context
# of /sdcard content, so backups written as root are visible to the user and the
# file managers under /storage/emulated/0/VDBackup.
media_own() {
  _r=""; [ "$1" = "-R" ] && { _r="-R"; shift; }
  _mo="$(exec_ns stat -c '%u:%g' "/data/media/${U:-0}" 2>/dev/null)"
  exec_ns mkdir -p "$1" 2>/dev/null
  case "$_mo" in *[0-9]:*[0-9]) exec_ns chown $_r "$_mo" "$1" 2>/dev/null ;; esac
  exec_ns restorecon $_r "$1" 2>/dev/null
  # a raw root copy can leave 0700 dirs that a file manager cannot open under
  # /sdcard; grant the media_rw group access (matches the rest of /sdcard/VDBackup).
  exec_ns chmod $_r ug+rwX "$1" 2>/dev/null
}

# Google Drive companion (optional, on-demand). The companion runs as its OWN app
# uid, which cannot reach /data/adb (root-only, SELinux). So the result file must
# live in the companion's own sandbox (/data/data/<pkg>/files): the app writes it
# there natively and root reads it back. Nothing here needs the network but the app.
# Never back up or restore the root manager itself: restoring its data desyncs the
# superuser database and can brick root. Covers Magisk (+ common forks), KernelSU (+ Next),
# APatch. Swift Backup skips its own root app for the same reason.
ROOT_MANAGERS="com.topjohnwu.magisk io.github.vvb2060.magisk io.github.huskydg.magisk io.github.a13e300.ksuwebui me.weishu.kernelsu com.rifsxd.ksunext me.bmax.apatch"
is_root_manager() { case " $ROOT_MANAGERS " in *" $1 "*) return 0 ;; *) return 1 ;; esac; }

COMPANION_PKG=ru.vd171.vdbackup
companion_installed() { fw pm path "$COMPANION_PKG" >/dev/null 2>&1; }
companion_ensure() {
  companion_installed && return 0
  [ -f "$MODDIR/etc/companion.apk" ] || return 1
  # system_server cannot read /data/adb (adb_data_file); stage the APK in a
  # location the installer can read, then install from there.
  _stage_new || return 1; _cs="$STAGE_NEW"; _capk="$_cs/a.apk"; cp "$MODDIR/etc/companion.apk" "$_capk"; chmod 644 "$_capk"
  fw pm install -r "$_capk" >/dev/null 2>&1
  _stage_free "$_cs"
  companion_installed
}
companion_resdir() {                        # echo an app-writable result dir (its own sandbox)
  _d="/data/data/$COMPANION_PKG/files"
  _au="$(stat -c %u "/data/data/$COMPANION_PKG" 2>/dev/null)"
  exec_ns mkdir -p "$_d" 2>/dev/null
  case "$_au" in ''|*[!0-9]*) : ;; *) exec_ns chown "$_au:$_au" "$_d" 2>/dev/null; esac
  exec_ns restorecon "$_d" 2>/dev/null
  printf '%s' "$_d"
}
# Hand a root-created node inside the companion sandbox to the app uid: owner, a mode the app
# can use, and the app's LIVE SELinux context (its per-app MCS categories). A plain restorecon
# applies only the base app_data_file label, and a root-created node keeps root ownership plus an
# ambient-umask mode, so the untrusted_app companion cannot traverse or read it. Same
# chcon-to-live-context idea as remap_restored.
companion_own() {                           # <path> <mode>
  _co_au="$(stat -c %u "/data/data/$COMPANION_PKG" 2>/dev/null)"
  _co_ctx="$(exec_ns ls -Zd "/data/data/$COMPANION_PKG" 2>/dev/null | cut -d' ' -f1)"
  case "$_co_au" in ''|*[!0-9]*) : ;; *) exec_ns chown "$_co_au:$_co_au" "$1" 2>/dev/null ;; esac
  exec_ns chmod "$2" "$1" 2>/dev/null
  case "$_co_ctx" in
    *:object_r:*:c[0-9]*) exec_ns chcon "$_co_ctx" "$1" 2>/dev/null || exec_ns restorecon "$1" 2>/dev/null ;;
    *) exec_ns restorecon "$1" 2>/dev/null ;;
  esac
}
drive_cmd() {                               # drive_cmd <op> [extra -e args...] -> prints result JSON
  _op="$1"; shift
  _drv="$(companion_resdir)"; _res="$_drv/res.$OPID.$$"
  exec_ns rm -f "$_res" "$_res.done" 2>/dev/null
  fw /system/bin/am start-foreground-service -n "$COMPANION_PKG/.DriveCommandService" \
    -e op "$_op" "$@" -e result "$_res" >/dev/null 2>&1
  _i=0; while ! exec_ns test -f "$_res.done" && [ "$_i" -lt 600 ]; do sleep 1; _i=$((_i+1)); done
  if exec_ns test -f "$_res.done"; then exec_ns cat "$_res"; exec_ns rm -f "$_res" "$_res.done" 2>/dev/null
  else exec_ns rm -f "$_res" "$_res.done" 2>/dev/null; printf '{"ok":false,"code":"ERR_DRIVE_TIMEOUT"}\n'; fi
}
drive_ok() { printf '%s' "$1" | "$JQ" -e '.ok==true' >/dev/null 2>&1; }
drive_err() { printf '%s %s' "$(jget "$1" '.code // "?"')" "$(jget "$1" '.message // ""')"; }   # companion code+message, for the audit trail

# Telegram destination: the backup lands in a private Telegram channel via the bundled
# mtproto-store binary (static Go, runs as root). The session is a sensitive credential, so
# STATE points at CE ($SECRETS), never DE. TAG=VDB keeps the VDBackup channel separate from
# the generic store. The binary reads only $STATE/staging (root-visible) + the network.
TGBIN="$(bin_or mtproto-store)"
TG_STATE="$SECRETS/telegram"
# TG_LABEL (the app label, set before an upload) rides in the caption metadata as "label", so the
# Telegram list can show the app name; mtproto-store builds without it just ignore the variable.
tg_cmd() { MTPROTO_STORE_TAG=VDB MTPROTO_STORE_STATE="$TG_STATE" MTPROTO_STORE_LABEL="${TG_LABEL:-}" "$TGBIN" "$@" 2>/dev/null; }
tg_ok() { printf '%s' "$1" | "$JQ" -e '.ok==true' >/dev/null 2>&1; }
# check-auth returns ok:true even with no session, with a boolean .is_auth (and user/channel
# only once logged in). The real auth gate is .is_auth==true, not .ok. (Verified against the
# v1.0.0 binary on arm64; its CONTRACT.md's user/null shape does not match the shipped build.)
tg_authed() { tg_cmd check-auth | "$JQ" -e '.ok==true and .is_auth==true' >/dev/null 2>&1; }

# restic REST repo: http(s)://[user:pass@]host/path, rest: prefix optional. The login moves to
# RESTIC_REST_USERNAME/PASSWORD (restic >= 0.17): special chars work as typed, never in argv.
restic_repo() {   # <repo> ; sets RREPO, exports/unsets the REST credentials
  RREPO="$(printf '%s' "$1" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')"
  unset RESTIC_REST_USERNAME RESTIC_REST_PASSWORD
  case "$RREPO" in http://*|https://*) RREPO="rest:$RREPO" ;; esac
  case "$RREPO" in rest:http://*@*|rest:https://*@*) : ;; *) return 0 ;; esac
  _rr="${RREPO#rest:}"; _rs="${_rr%%://*}"; _rr="${_rr#*://}"
  _ru="${_rr%@*}"; _rr="${_rr##*@}"   # last @: the password may contain @ or /
  RREPO="rest:$_rs://$_rr"
  case "$_ru" in *:*) _rp="${_ru#*:}"; _ru="${_ru%%:*}" ;; *) _rp="" ;; esac
  RESTIC_REST_USERNAME="$(pct_dec "$_ru")"; RESTIC_REST_PASSWORD="$(pct_dec "$_rp")"
  export RESTIC_REST_USERNAME RESTIC_REST_PASSWORD
}
pct_dec() {   # <s> ; decodes %HH escapes, the rest is kept as typed
  _pi="$1"; _po=""
  while :; do
    case "$_pi" in *%[0-9A-Fa-f][0-9A-Fa-f]*) : ;; *) break ;; esac
    _pp="${_pi%%%[0-9A-Fa-f][0-9A-Fa-f]*}"; _pi="${_pi#"$_pp"%}"
    _ph="${_pi%"${_pi#??}"}"; _pi="${_pi#??}"
    _po="$_po$_pp$(printf '%b' "\\0$(printf '%03o' "$((0x$_ph))")")"
  done
  printf '%s' "$_po$_pi"
}

# resolve the destination (from dests/<id>.json) into DTYPE/DREMOTE/DPATH/DREPO
resolve_dest() {
  DESTID="$(jget "$ARGS" '.dest')"; { [ -z "$DESTID" ] || [ "$DESTID" = null ]; } && DESTID=local
  DJSON="$STATE/dests/$DESTID.json"
  DTYPE=local; DREMOTE=""; DPATH=""; DREPO=""
  if [ -f "$DJSON" ]; then
    DTYPE="$("$JQ" -r '.type // "local"' "$DJSON")"
    DREMOTE="$("$JQ" -r '.remote // empty' "$DJSON")"
    DPATH="$("$JQ" -r '.path // empty'   "$DJSON")"
    DREPO="$("$JQ" -r '.repo // empty'   "$DJSON")"
  fi
  if [ -n "$DREPO" ]; then restic_repo "$DREPO"; DREPO="$RREPO"; fi
}

# A local backup destination MUST live in user storage. Backups must never be written to
# /data/adb, /data/system and the like: those are device-encrypted / system paths, readable
# before first unlock (BFU), so a backup there leaks app data at rest. Allow only internal
# (/data/media = /sdcard) and external removable storage (/storage, /mnt/media_rw).
# A backup must land where it stays encrypted at rest before first unlock (BFU). Android FBE
# keeps credential-encrypted (CE) user storage locked until the user unlocks once; everything
# else, the device-encrypted (DE) and system trees (/data/adb, /data/system, /data/misc,
# /data/user_de, /data/local, /metadata, /cache, /persist, ...), is readable in the BFU state
# and would leak app data at rest. So this is an allowlist (deny by default): only CE internal
# storage (/sdcard, /data/media) and removable media (/storage, /mnt/media_rw) are permitted;
# every other path is refused, no blocklist to keep in sync. `..` is rejected first so a
# traversal like /data/media/../adb can never escape the allowlist into a pre-BFU tree.
safe_local_dest() {  # <path>; 0 = allowed, 1 = refuse
  case "$1" in *..*) return 1 ;; esac
  case "$1" in
    /data/media/*|/storage/*|/mnt/media_rw/*|/sdcard/*|/sdcard) return 0 ;;
    *) return 1 ;;
  esac
}
# free bytes available on the filesystem that holds <path> (0 when it cannot be read).
# df -kP (available KiB, field 4) is the primary source, it matches the WebUI overview
# (helper.sh) and reads the real data partition. toybox `stat -f` (f_bavail*f_frsize)
# under-reports badly on f2fs internal storage (reserved segments excluded,
# collapses under sustained write/GC load), tripping the space guards at a random app with a
# bogus ~28 MB reading on a device with tens of GB free, so stat -f is no longer used.
fs_free() {
  _p="$1"
  _df="$(df -kP "$_p" 2>/dev/null | tail -1)"
  set -- $_df
  case "${4:-}" in *[0-9]*) nmul "$4"; return ;; esac
  # df could not read it: toybox `stat -f` under-reports free space on f2fs
  # internal storage, so it is NOT a safe fallback, report 0
  # (unknown) and let the guards fail open instead of aborting on a bogus value.
  echo 0
}

# bytes used by <path>. toybox du has no GNU -B1 (it returns nothing, silently zeroing every
# space/quota check), so use -k (1 KiB blocks, universal) and scale. 0 when the path is unreadable.
du_bytes() { _dk="$(du -sk "$1" 2>/dev/null | cut -f1)"; case "$_dk" in ''|*[!0-9]*) _dk=0 ;; esac; nmul "$_dk"; }

# Offline edition omits the cloud transport binaries (rclone/restic/rsync/ssh/sftp)
# from bin/<abi>/. A cloud/remote destination needs one of them; abort clearly so the
# WebUI can tell the user to flash the full edition instead of failing obscurely.
need_cloud_bin() { # <tool>...; if any is missing: ERR_CLOUD_FETCHABLE when the lite addon
  for _t in "$@"; do                # manifest is present (UI offers the on-demand download), else ERR_NO_CLOUD
    if [ ! -x "$BIN/$_t" ] && [ ! -x "$CLOUD/$_t" ]; then
      if [ -f "$CLOUD_MANIFEST" ]; then audit "cloud bin missing (fetchable): $_t"; finish false ERR_CLOUD_FETCHABLE
      else audit "cloud bin missing: $_t"; finish false ERR_NO_CLOUD; fi
      return 1
    fi
  done
  return 0
}
# gate an operation by the transport its resolved destination needs (uses DTYPE/DREPO)
transport_guard() { # <mode>
  case "$1" in
    snapshot) need_cloud_bin restic || return 1 ;;
    mirror)   case "$DTYPE" in rclone) need_cloud_bin rclone || return 1 ;; local) need_cloud_bin rsync || return 1 ;; esac ;;
    *)        case "$DTYPE" in rclone) need_cloud_bin rclone || return 1 ;; esac ;;
  esac
  return 0
}

# live paths of the selected items (for snapshot/mirror which work on live data)
item_paths() {
  P=""
  echo " $ITEMS " | grep -q ' data '     && P="$P /data/user/$U/$PKG"
  echo " $ITEMS " | grep -q ' data_de '  && P="$P /data/user_de/$U/$PKG"
  echo " $ITEMS " | grep -q ' external ' && P="$P /data/media/$U/Android/data/$PKG"
  echo " $ITEMS " | grep -q ' obb '      && P="$P /data/media/$U/Android/obb/$PKG"
  echo " $ITEMS " | grep -q ' media '    && P="$P /data/media/$U/Android/media/$PKG"
  echo "$P"
}

# every backend namespaces its data under <path>/vdbackup so our files never
# collide with the user's other files at the chosen destination path.
remote_pfx() { printf '%s' "${DPATH:+$DPATH/}vdbackup"; }
# A local Mirror needs an absolute, allowed root: the default local destination has no path,
# which would make remote_pfx relative to the worker's cwd. Default it to a hidden dir in the
# user's backups dir, then apply the same storage allowlist as a full backup's local copy.
mirror_local_dest() {
  [ "$DTYPE" = local ] || return 0
  [ -n "$DPATH" ] || DPATH="$(backups_dir "$U")/.mirror"
  safe_local_dest "$DPATH" || { audit "refused unsafe local dest $DPATH $PKG"; finish false ERR_DEST_UNSAFE; return 1; }
}

# Live rclone transfer: run rclone with periodic one-line stats and feed progx so the
# WebUI shows percent / speed / ETA. A sentinel file carries rclone's real exit code
# past the pipe (pipefail is NOT assumed), so ERR_TRANSFER detection never regresses.
rclone_live() {   # <phase> <basepct> <rclone args...>; returns rclone's exit code
  _rlph="$1"; _rlbp="$2"; shift 2
  _rlrc="$STATE/staging/rclone-rc.$OPID"; rm -f "$_rlrc"
  { exec_ns "$RCLONE" --config "$SECRETS/rclone.conf" \
       --stats 1s --stats-one-line --stats-log-level NOTICE "$@" 2>&1; echo $? > "$_rlrc"; } \
  | while IFS= read -r _rll; do
      case "$_rll" in *Transferred:*) ;; *) continue ;; esac
      _rlp="$(printf '%s' "$_rll" | sed -n 's/.*[, ]\([0-9][0-9]*\)%.*/\1/p')"
      case "$_rlp" in ''|*[!0-9]*) _rlp="$_rlbp" ;; esac
      _rlr="$(printf '%s' "$_rll" | sed -n 's#.*%,[ ]*\([0-9.]*[ ]*[KMGTPEi]*B/s\).*#\1#p')"
      _rle="$(printf '%s' "$_rll" | sed -n 's/.*ETA[ ]*\([0-9hdms][0-9hdms.]*\).*/\1/p')"
      progx "$_rlp" "$_rlph" "$PKG" "$_rlr" "$_rle" 0 0 ""
    done
  _rlx="$(cat "$_rlrc" 2>/dev/null)"; rm -f "$_rlrc"
  case "$_rlx" in ''|*[!0-9]*) return 1 ;; esac
  return "$_rlx"; }

# Quota guard (best-effort): if the remote reports free space and the backup would not
# fit, finish ERR_QUOTA before uploading. Backends without "about"/free info are skipped.
rclone_quota_guard() {   # <remote:> <neededbytes>; returns 1 (and finishes) on overflow
  _qab="$(exec_ns "$RCLONE" --config "$SECRETS/rclone.conf" about --json "$1" 2>/dev/null)"
  [ -n "$_qab" ] || return 0
  _qfree="$(printf '%s' "$_qab" | "$JQ" -r '.free // empty' 2>/dev/null)"
  case "$_qfree" in ''|*[!0-9]*) return 0 ;; esac
  case "$2" in ''|*[!0-9]*) return 0 ;; esac
  if ngt "$2" "$_qfree"; then
    audit "quota exceeded need=$2 free=$_qfree $PKG"; finish false ERR_QUOTA; return 1; fi
  return 0; }

# Checksum seal (best-effort): confirm the remote copy matches the local source by hash.
# A backend with no common hash is skipped with an audit note (never a hard fail).
rclone_check_seal() {   # <localdir> <remote:path>; 0 = verified or skipped, 1 = mismatch
  _cso="$(exec_ns "$RCLONE" --config "$SECRETS/rclone.conf" check "$1" "$2" 2>&1)"; _csr=$?
  case "$_cso" in
    *"no common hash"*|*"hash unsupported"*|*"Hash unsupported"*|*"not support hash"*|*"no hashes"*)
      audit "verify seal skipped (remote has no hashes) $PKG"; return 0 ;;
  esac
  return $_csr; }

# Full mode: ship the just-built local backup dir to a remote destination
transfer_full() {
  case "$DTYPE" in rclone|gdrive|telegram) net_guard || return 1 ;; esac
  case "$DTYPE" in
    rclone) [ -n "$DREMOTE" ] || { audit "rclone dest without remote $PKG"; finish false ERR_NO_DEST; return 1; }
            _tneed="$(du_bytes "$DEST")"
            rclone_quota_guard "$DREMOTE:" "$_tneed" || return 1
            _tdst="$DREMOTE:$(remote_pfx)/$PKG/${TS}_${VC}"
            rclone_live transfer 95 copy "$DEST" "$_tdst" \
              || { audit "rclone transfer failed $PKG"; finish false ERR_TRANSFER; return 1; }
            if [ "$VERIFY" != false ]; then
              progx 99 verified "$PKG" "" "" 0 0 ""
              rclone_check_seal "$DEST" "$_tdst" \
                || { audit "rclone checksum seal failed $PKG"; finish false ERR_VERIFY; return 1; }
            fi ;;
    gdrive) companion_ensure || { audit "gdrive companion missing $PKG"; finish false ERR_COMPANION; return 1; }
            drive_ok "$(drive_cmd check)" || { audit "gdrive no consent $PKG"; finish false ERR_DRIVE_CONSENT; return 1; }
            _pfx="$(remote_pfx)/$PKG/${TS}_${VC}"
            # the companion runs as its own app uid and cannot read /data/adb; stage
            # each archive into its sandbox (app-readable), upload, then remove it.
            _stg="$(companion_resdir)/up.$OPID"; exec_ns mkdir -p "$_stg"; companion_own "$_stg" 0700
            for _f in "$DEST"/*; do [ -f "$_f" ] || continue
              _b="$(basename "$_f")"; _sf="$_stg/$_b"
              exec_ns cp "$_f" "$_sf" || { exec_ns rm -rf "$_stg"; audit "gdrive stage failed $_b"; finish false ERR_DRIVE_UPLOAD; return 1; }
              companion_own "$_sf" 0644
              _dr="$(drive_cmd upload -e src "$_sf" -e name "$_pfx/$_b")"
              drive_ok "$_dr" \
                || { exec_ns rm -rf "$_stg"; audit "gdrive upload failed $_b: $(drive_err "$_dr")"; finish false ERR_DRIVE_UPLOAD; return 1; }
              exec_ns rm -f "$_sf"
            done
            exec_ns rm -rf "$_stg" ;;
    telegram) [ -x "$TGBIN" ] || { audit "telegram binary missing $PKG"; finish false ERR_TG_BIN; return 1; }
            tg_authed || { audit "telegram not authenticated $PKG"; finish false ERR_TG_AUTH; return 1; }
            # optional channel config (dest .path): a numeric value pins a specific channel by id
            # (--channel-id), text names the channel on first creation (--title). Empty = auto.
            if [ -z "$DPATH" ]; then tg_cmd init-storage >/dev/null 2>&1
            else case "$DPATH" in *[!0-9-]*) tg_cmd init-storage --title "$DPATH" >/dev/null 2>&1 ;;
                                   *) tg_cmd init-storage --channel-id "$DPATH" >/dev/null 2>&1 ;; esac; fi
            # Telegram stores by message-id, not path: pack the whole backup dir into ONE
            # self-describing archive (name encodes pkg/timestamp/versioncode) so list-remote
            # alone identifies it; the channel is the authoritative index (restorable offsite).
            _tstg="$STATE/staging/tgup.$OPID"; rm -rf "$_tstg"; mkdir -p "$_tstg"
            # packing the backup into one archive needs about its own size free again on /data; name it
            # clearly instead of failing deep in tar. mtproto-store itself chunks any size on upload.
            _tgneed="$(du_bytes "$DEST")"; _tgfree="$(fs_free "$STATE")"
            ngt "$_tgfree" 0 && ngt "${_tgneed:-0}" 0 && ngt "$(nsum "${_tgneed:-0}" 10485760)" "$_tgfree" \
              && { rm -rf "$_tstg"; audit "no staging space for telegram pack $PKG (need ~$_tgneed)"; finish false ERR_NO_SPACE; return 1; }
            exec_ns "$TAR" -C "$DEST" -c -f "$_tstg/${PKG}__${TS}_${VC}.vdb.tar" . \
              || { rm -rf "$_tstg"; audit "telegram pack failed $PKG"; finish false ERR_TRANSFER; return 1; }
            TG_LABEL=""; [ -n "${LABEL:-}" ] && [ "$LABEL" != "$PKG" ] && TG_LABEL="$LABEL"
            tg_ok "$(tg_cmd upload --dir "$_tstg" --opid "$OPID")" \
              || { rm -rf "$_tstg"; audit "telegram upload failed $PKG"; finish false ERR_TRANSFER; return 1; }
            rm -rf "$_tstg" ;;
    local)  if [ -n "$DPATH" ] && [ "$DPATH" != "$BACKUPS" ]; then
              safe_local_dest "$DPATH" || { audit "refused unsafe local dest $DPATH $PKG"; finish false ERR_DEST_UNSAFE; return 1; }
              _lsz="$(du_bytes "$DEST")"; _lfree="$(fs_free "$DPATH")"
              ngt "$_lfree" 0 && ngt "${_lsz:-0}" 0 && ngt "$(nsum "${_lsz:-0}" 10485760)" "$_lfree" \
                && { audit "no space at dest $DPATH $PKG"; finish false ERR_NO_SPACE; return 1; }
              mkdir -p "$(remote_pfx)/$PKG" && cp -a "$DEST" "$(remote_pfx)/$PKG/" \
                || { audit "local transfer failed $PKG"; finish false ERR_TRANSFER; return 1; }; fi ;;
  esac
}

# Snapshot mode: restic repo (incremental + dedup + encrypted; restore via restic)
do_snapshot() {
  [ -n "$DREPO" ] || { finish false ERR_NO_REPO; return; }
  case "$DREPO" in /*) : ;; *) net_guard || return ;; esac   # remote restic repo
  prog 5 freezing "$PKG"; notify backup_start "$PKG"
  freeze "$PKG"
  PATHS="$(item_paths)"
  for a in $(fw pm path --all "$PKG" 2>/dev/null | sed 's/^package://'); do PATHS="$PATHS $a"; done
  # framework state (perms/appops/grants/enabled) so Snapshot restore matches Full's
  # permission fidelity. Stable path, backed up with the data; restore reads
  # it back from the restored tree.
  SNAPMETA="$STATE/snapmeta/$PKG.json"; mkdir -p "$STATE/snapmeta"; fwstate_capture > "$SNAPMETA" 2>/dev/null
  PATHS="$PATHS $SNAPMETA"
  # restic exits 3 ("incomplete snapshot") when a listed source path does not exist, even though the
  # snapshot is still saved. Apps without an Android/data, obb or media dir hit this on every run and
  # were wrongly reported as ERR_RESTIC. Back up only the paths that actually exist (SNAPMETA and the
  # apk paths always exist, so PATHS is never emptied).
  _EP=""; for _p in $PATHS; do exec_ns test -e "$_p" && _EP="$_EP $_p"; done; PATHS="$_EP"
  prog 20 snapshot-init "$PKG"
  export RESTIC_PASSWORD_FILE="$SECRETS/creds/$DESTID.pass"
  mkdir -p "$STATE/cache"; export XDG_CACHE_HOME="$STATE/cache"   # restic cache: / is read-only
  # initialize the repo on first use
  exec_ns "$RESTIC" -r "$DREPO" snapshots >/dev/null 2>&1 || exec_ns "$RESTIC" -r "$DREPO" init >/dev/null 2>&1
  prog 45 snapshot "$PKG"
  exec_ns "$RESTIC" -r "$DREPO" backup --tag "vdbackup,$PKG" $PATHS >/dev/null 2>&1
  rc=$?
  prog 98 verify "$PKG"
  # integrity check of the repo (structure + a sample of the data), unless turned off
  VERIFY="$(jget "$ARGS" '.verify')"; { [ -z "$VERIFY" ] || [ "$VERIFY" = null ]; } && VERIFY="$(cfg .verify)"
  # restic rc 3 = incomplete snapshot: a valid snapshot WAS created, some files just could not be read
  # (the pre-filter above drops MISSING paths; this covers UNREADABLE ones too, a locked/denied subfile).
  # Data read is saved + restorable, so rc 3 is success-with-warning, not ERR_RESTIC (which would wrongly
  # tell the user nothing was backed up).
  if { [ $rc -eq 0 ] || [ $rc -eq 3 ]; } && [ "$VERIFY" != false ]; then
    exec_ns "$RESTIC" -r "$DREPO" check --read-data-subset=5% >/dev/null 2>&1 || { finish false ERR_VERIFY; return; }
  fi
  if [ $rc -eq 0 ] || [ $rc -eq 3 ]; then
    _w=""; [ $rc -eq 3 ] && _w=" (rc3: some files unreadable, snapshot still saved)"
    audit "snapshot $PKG -> $DREPO$_w"; notify backup_done "$PKG"; finish true ERR_NONE
  else finish false ERR_RESTIC; fi
}

# Mirror mode: 1:1 live sync to the destination (rclone sync / rsync --delete)
do_mirror() {
  [ -n "$DREMOTE" ] || [ "$DTYPE" = local ] || { finish false ERR_NO_DEST; return; }
  [ "$DTYPE" = local ] || net_guard || return
  mirror_local_dest || return
  prog 5 freezing "$PKG"; notify backup_start "$PKG"
  freeze "$PKG"
  _bfail=0
  # APK: always compressed, never raw (even in a mirror)
  if echo " $ITEMS " | grep -q ' apk '; then
    prog 18 mirror apk
    apkdir="$STATE/staging/mapk.$OPID"; rm -rf "$apkdir"; mkdir -p "$apkdir"
    for p in $(fw pm path --all "$PKG" 2>/dev/null | sed 's/^package://'); do
      "$ZSTD" -q -T0 -10 -c "$p" > "$apkdir/$(basename "$p").zst"; done
    case "$DTYPE" in
      local)  mkdir -p "$(remote_pfx)/$PKG/apk" && exec_ns "$RSYNC" -a --delete "$apkdir/" "$(remote_pfx)/$PKG/apk/" >/dev/null 2>&1 ;;
      rclone) rclone_live "mirror apk" 18 sync "$apkdir" "$DREMOTE:$(remote_pfx)/$PKG/apk" ;;
    esac || { _bfail=1; audit "mirror sync failed $PKG (apk)"; }
    rm -rf "$apkdir"
  fi
  sync_one() { # <label> <src> <basepct>
    [ -e "$2" ] || return 0
    case "$DTYPE" in
      rclone) rclone_live "mirror $1" "${3:-50}" sync "$2" "$DREMOTE:$(remote_pfx)/$PKG/$1" || { _bfail=1; audit "mirror sync failed $PKG ($1)"; } ;;
      local)  { mkdir -p "$(remote_pfx)/$PKG/$1" && exec_ns "$RSYNC" -a --delete "$2/" "$(remote_pfx)/$PKG/$1/" >/dev/null 2>&1; } || { _bfail=1; audit "mirror sync failed $PKG ($1)"; } ;;
    esac
  }
  prog 30 mirror data;     echo " $ITEMS " | grep -q ' data '     && sync_one data     "/data/user/$U/$PKG" 30
  prog 50 mirror data_de;  echo " $ITEMS " | grep -q ' data_de '  && sync_one data_de  "/data/user_de/$U/$PKG" 50
  prog 65 mirror external; echo " $ITEMS " | grep -q ' external ' && sync_one external "/data/media/$U/Android/data/$PKG" 65
  prog 78 mirror obb;      echo " $ITEMS " | grep -q ' obb '      && sync_one obb      "/data/media/$U/Android/obb/$PKG" 78
  prog 88 mirror media;    echo " $ITEMS " | grep -q ' media '    && sync_one media    "/data/media/$U/Android/media/$PKG" 88
  # framework state (perms/appops/grants/enabled) so Mirror restore matches Full's
  # permission fidelity; a small meta.json beside the mirrored trees.
  # plus the app name and icon, so the Backups list can show them (a mirror has no manifest)
  _mlb=""; _mic=""
  if [ -f "$MODDIR/etc/vdbackup_helper.dex" ]; then
    _mlb="$(LD_LIBRARY_PATH='' app_process -Djava.class.path="$MODDIR/etc/vdbackup_helper.dex" \
        /system/bin ru.vd171.vdbackup.Helper label "$PKG" "$U" 2>/dev/null | "$JQ" -r '.label // empty' 2>/dev/null)"
    _mip="$STATE/staging/mic.$OPID.png"
    LD_LIBRARY_PATH='' app_process -Djava.class.path="$MODDIR/etc/vdbackup_helper.dex" /system/bin \
      ru.vd171.vdbackup.Helper icon "$PKG" "$_mip" "$U" >/dev/null 2>&1
    [ -s "$_mip" ] && _mic="$(base64 < "$_mip" | tr -d '\n')"
    rm -f "$_mip"
  fi
  _mmeta="$STATE/staging/mmeta.$OPID.json"
  fwstate_capture 2>/dev/null | "$JQ" --arg n "$PKG" --arg l "${_mlb:-$PKG}" --arg i "$_mic" \
    '.package += {name:$n, label:$l, icon:$i}' > "$_mmeta" 2>/dev/null
  case "$DTYPE" in
    local)  mkdir -p "$(remote_pfx)/$PKG" && cp "$_mmeta" "$(remote_pfx)/$PKG/meta.json" 2>/dev/null ;;
    rclone) exec_ns "$RCLONE" --config "$SECRETS/rclone.conf" copyto "$_mmeta" "$DREMOTE:$(remote_pfx)/$PKG/meta.json" >/dev/null 2>&1 ;;
  esac
  rm -f "$_mmeta"
  prog 98 verify "$PKG"
  [ "$_bfail" = 0 ] || { audit "mirror $PKG completed with sync errors"; finish false ERR_TRANSFER; return; }
  audit "mirror $PKG -> ${DREMOTE:-$DPATH}"; notify backup_done "$PKG"; finish true ERR_NONE
}

# ----------------------------------------------------------------------
backup() {
  PKG="$(jget "$ARGS" '.package')"
  valid_pkg "$PKG" || { finish false ERR_NO_PACKAGE; return; }
  is_root_manager "$PKG" && { audit "refused root manager backup: $PKG"; finish false ERR_ROOT_MANAGER; return; }
  U="$(jget "$ARGS" '.user // 0')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac
  BACKUPS="$(backups_dir "$U")"
  if ! fw pm path --user "$U" "$PKG" >/dev/null 2>&1 \
     && [ ! -d "/data/user/$U/$PKG" ] && [ ! -d "/data/user_de/$U/$PKG" ]; then
    audit "backup package not installed: $PKG (user $U)"; finish false ERR_PKG_NOT_FOUND; return
  fi
  COMP="$(jget "$ARGS" '.compression')"; { [ -z "$COMP" ] || [ "$COMP" = "null" ]; } && COMP="$(cfg .compression)"; [ -n "$COMP" ] || COMP="zstd:10"
  ENCDATA="$(jget "$ARGS" '.encrypt_data')"; [ "$ENCDATA" = "null" ] && ENCDATA="$(cfg .encrypt_data)"
  ENCAPK="$(jget "$ARGS" '.encrypt_apk')";  [ "$ENCAPK"  = "null" ] && ENCAPK="$(cfg .encrypt_apk)"
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  # no per-backup passphrase + encryption on -> fall back to the app's stored passphrase, else
  # the global default, so a master password need not be retyped every backup.
  if [ -z "$PW" ] && { [ "$ENCDATA" = true ] || [ "$ENCAPK" = true ]; }; then PW="$(default_pass "$PKG")"; fi
  # encryption requested but no passphrase would silently yield a PLAINTEXT backup;
  # refuse instead so the user never thinks data is encrypted when it is not.
  if { [ "$ENCDATA" = true ] || [ "$ENCAPK" = true ]; } && [ -z "$PW" ]; then
    finish false ERR_CRYPTO_PASS; return; fi
  # refuse clearly if encryption was asked for but this install cannot run it
  if { [ "$ENCDATA" = true ] || [ "$ENCAPK" = true ]; } && ! crypto_available; then
    finish false ERR_CRYPTO_UNAVAIL; return; fi
  ITEMS="$(jget "$ARGS" '.items | join(" ")')"; { [ -z "$ITEMS" ] || [ "$ITEMS" = "null" ]; } && ITEMS="apk data data_de obb external media"
  # Per-app item-set override (action-mark): a marked app backs up its chosen set of
  # items in bulk, auto and scheduled runs, so those paths honor the app's intent without
  # per-app deselection. A single interactive backup sends manual:true and keeps whatever
  # the user ticked in the modal. The marks live in config.app_items (package -> items).
  if [ "$(jget "$ARGS" '.manual')" != "true" ] && [ -n "$PKG" ]; then
    _ovr="$("$JQ" -r --arg p "$PKG" '(.app_items[$p] // []) | join(" ")' "$STATE/config.json" 2>/dev/null)"
    [ -n "$_ovr" ] && ITEMS="$_ovr"
  fi
  APKLEVEL=10
  use_data_age() { [ "$ENCDATA" = "true" ] && [ -n "$PW" ]; }
  use_apk_age()  { [ "$ENCAPK"  = "true" ] && [ -n "$PW" ]; }
  VERIFY="$(jget "$ARGS" '.verify')"; { [ -z "$VERIFY" ] || [ "$VERIFY" = null ]; } && VERIFY="$(cfg .verify)"
  case "$VERIFY" in true|false) ;; *) VERIFY=true ;; esac

  # dry-run: compute the plan (item types + on-disk sizes) and report it. Writes and
  # modifies nothing (no force-stop, no archives), returns ok with a plan object.
  DRY="$(jget "$ARGS" '.dry_run')"
  if [ "$DRY" = true ]; then
    # in a batch the per-app plan is not shown; count it as a no-op success and move on
    # (writing the plan here would be the batch op's terminal state and end it after app 1).
    if [ "${IN_BATCH:-0}" = 1 ]; then LAST_OK=true; return; fi
    prog 10 planning "$PKG"; audit "dry-run $PKG"
    PLAN='[]'
    add_plan() { [ -e "$2" ] || return 0
      sz="$(du_bytes "$2")"
      PLAN="$(printf '%s' "$PLAN" | "$JQ" --arg t "$1" --arg p "$2" --argjson b "$sz" '. + [{type:$t,path:$p,bytes:$b}]')"; }
    if echo " $ITEMS " | grep -q ' apk '; then
      asz=0; for p in $(fw pm path --all "$PKG" 2>/dev/null | sed 's/^package://'); do
        s="$(stat -c %s "$p" 2>/dev/null || echo 0)"; asz="$(nsum "$asz" "$s")"; done
      PLAN="$(printf '%s' "$PLAN" | "$JQ" --argjson b "$asz" '. + [{type:"apk",path:"(installed base + splits)",bytes:$b}]')"
    fi
    echo " $ITEMS " | grep -q ' data '     && add_plan data     "/data/user/$U/$PKG"
    echo " $ITEMS " | grep -q ' data_de '  && add_plan data_de  "/data/user_de/$U/$PKG"
    echo " $ITEMS " | grep -q ' external ' && add_plan external "/data/media/$U/Android/data/$PKG"
    echo " $ITEMS " | grep -q ' obb '      && add_plan obb      "/data/media/$U/Android/obb/$PKG"
    echo " $ITEMS " | grep -q ' media '    && add_plan media    "/data/media/$U/Android/media/$PKG"
    TOTAL="$(printf '%s' "$PLAN" | "$JQ" '[.[].bytes] | add // 0')"
    "$JQ" -n --arg opid "$OPID" --arg pkg "$PKG" --argjson plan "$PLAN" --argjson total "$TOTAL" \
      '{opid:$opid,percent:100,phase:"finished",done:true,ok:true,code:"ERR_NONE",dry_run:true,
        plan:{package:$pkg,items:$plan,total_bytes:$total}}' > "$PROG"
    return
  fi

  MODE="$(jget "$ARGS" '.mode')"; { [ -z "$MODE" ] || [ "$MODE" = null ]; } && MODE=full
  resolve_dest
  transport_guard "$MODE" || return
  [ "$MODE" = snapshot ] && { do_snapshot; return; }
  [ "$MODE" = mirror ]   && { do_mirror;   return; }

  prog 2 preparing "$PKG"; audit "backup start $PKG"; notify backup_start "$PKG"

  # metadata (shell)
  # dumpsys output is huge; write to a file and parse the file (mksh has no printf
  # builtin, so `printf '%s' "$HUGE"` would hit the external printf's ARG_MAX limit).
  DUMPF="$STATE/staging/dump.$OPID"; fw dumpsys package "$PKG" > "$DUMPF" 2>/dev/null
  VN="$(sed -n 's/.*versionName=\([^ ]*\).*/\1/p' "$DUMPF" | head -1)"
  VC="$(sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' "$DUMPF" | head -1)"; VC="${VC:-0}"
  ISSYS=false; grep -q 'pkgFlags=\[.*SYSTEM' "$DUMPF" && ISSYS=true
  # privileged (priv-app): restore-as-system mounts it under /system/priv-app, not /system/app
  ISPRIV=false; grep -qE 'privateFlags=\[[^]]*PRIVILEGED|pkgFlags=\[[^]]*PRIVILEGED|codePath=/[^ ]*priv-app' "$DUMPF" && ISPRIV=true
  # install-source and enabled-state fidelity (both Neo-Backup and DataBackup keep these):
  # installerPackageName so a restored app keeps its store attribution; the per-user
  # enabled value so an app disabled before backup is disabled again on restore.
  INSTALLER="$(sed -n 's/.*installerPackageName=\([^ ]*\).*/\1/p' "$DUMPF" | head -1)"
  case "$INSTALLER" in null|"") INSTALLER="" ;; esac
  ENABLED="$(sed -n "/^ *User $U:/s/.*enabled=\([0-9]*\).*/\1/p" "$DUMPF" | head -1)"
  case "$ENABLED" in ''|*[!0-9]*) ENABLED=0 ;; esac
  # app label (localized), stored in the manifest so the UI can show the real name
  # even after the app is uninstalled; falls back to the package name.
  LABEL=""
  [ -f "$MODDIR/etc/vdbackup_helper.dex" ] && LABEL="$(LD_LIBRARY_PATH= app_process -Djava.class.path="$MODDIR/etc/vdbackup_helper.dex" \
      /system/bin ru.vd171.vdbackup.Helper label "$PKG" "$U" 2>/dev/null | "$JQ" -r '.label // empty' 2>/dev/null)"
  [ -n "$LABEL" ] || LABEL="$PKG"
  # app icon (base64 PNG) stored in the manifest too, so the Backups list shows the
  # icon even when the app is no longer installed.
  ICON_B64=""
  if [ -f "$MODDIR/etc/vdbackup_helper.dex" ]; then
    _ic="$STATE/staging/ic.$OPID.png"
    LD_LIBRARY_PATH= app_process -Djava.class.path="$MODDIR/etc/vdbackup_helper.dex" /system/bin \
      ru.vd171.vdbackup.Helper icon "$PKG" "$_ic" "$U" >/dev/null 2>&1
    [ -s "$_ic" ] && ICON_B64="$(base64 < "$_ic" | tr -d '\n')"
    rm -f "$_ic"
  fi

  # a custom local destination must be in user storage, never a system/pre-BFU path
  if [ "$DTYPE" = local ] && [ -n "$DPATH" ] && ! safe_local_dest "$DPATH"; then
    audit "refused unsafe local dest $DPATH $PKG"; finish false ERR_DEST_UNSAFE; return
  fi
  # free-space guard: the live footprint is an upper bound (the backup is compressed), so
  # if it fits uncompressed it surely fits. Refuse up front instead of filling the disk.
  _spneed=0
  for _sp in $(item_paths); do [ -e "$_sp" ] && { _spneed="$(nsum "$_spneed" "$(du_bytes "$_sp")")"; }; done
  if echo " $ITEMS " | grep -q ' apk '; then
    for _sp in $(fw pm path --all "$PKG" 2>/dev/null | sed 's/^package://'); do _spz="$(stat -c %s "$_sp" 2>/dev/null || echo 0)"; _spneed="$(nsum "$_spneed" "$_spz")"; done
  fi
  _spfree="$(fs_free "$BACKUPS")"
  if ngt "$_spfree" 0 && ngt "$_spneed" 0 && ngt "$(nsum "$_spneed" 10485760)" "$_spfree"; then
    audit "insufficient space need=$_spneed free=$_spfree $PKG"; finish false ERR_NO_SPACE; return
  fi

  TS="$(date -u +%Y%m%dT%H%M%SZ)"
  # Build root: a remote-only backup (no local copy kept, see remote_only) is assembled in a
  # root-only staging dir and cleaned on exit (stealth); otherwise it builds in BACKUPS, where it
  # lives and is listed.
  if remote_only; then
    DEST="$(staging_root)/$PKG/${TS}_${VC}"
  else
    DEST="$BACKUPS/$PKG/${TS}_${VC}"; media_own "$BACKUPS"; media_own "$BACKUPS/$PKG"
  fi
  mkdir -p "$DEST"
  # a failed/cancelled backup left a partial DEST (and dump scratch) piling up under
  # /data, keep-local had no cleanup, remote_only cleaned only its staging. One EXIT trap drops
  # both and still runs cleanup (a batch subshell leaves cleanup to the parent); cleared on success.
  BK_FAIL="$DEST"
  trap 'rm -rf "$BK_FAIL" "$STATE/staging/dump.$OPID" 2>/dev/null; _stage_free_all; [ "${IN_BATCH:-0}" = 1 ] || cleanup' EXIT
  IFILE="$DEST/.items.jsonl"; : > "$IFILE"

  emit_item() { # type archive comp enc orig stored sha ctx uid gid
    "$JQ" -n --arg type "$1" --arg archive "$2" --arg compression "$3" --arg encryption "$4" \
      --argjson orig "${5:-0}" --argjson stored "${6:-0}" --arg sha "$7" --arg ctx "$8" \
      --argjson uid "${9:-0}" --argjson gid "${10:-0}" \
      '{type:$type,archive:$archive,compression:$compression,encryption:$encryption,orig_bytes:$orig,stored_bytes:$stored,sha256:$sha,root_context:$ctx,owner_uid:$uid,owner_gid:$gid}' >> "$IFILE"; }

  archive_dir() { # type srcpath
    typ="$1"; src="$2"; [ -e "$src" ] || return 0
    parent="$(dirname "$src")"; base="$(basename "$src")"
    ctx="$(ls -Zd "$src" 2>/dev/null | cut -d' ' -f1)"
    uid="$(stat -c %u "$src" 2>/dev/null || echo 0)"; gid="$(stat -c %g "$src" 2>/dev/null || echo 0)"
    orig="$(du_bytes "$src")"
    ext="$(comp_ext "$COMP")"; out="$DEST/${typ}.${ext}"; enc=none
    # internal app data holds regenerable/unsafe dirs: cache & code_cache are
    # throwaway, no_backup is the app's "do not back this up" marker, and lib is a
    # symlink to the APK-extracted native libs (restoring it can break the app).
    # Exclude them from data/data_de unless the user opts to keep cache.
    EXCL=""
    case "$typ" in
      data|data_de)
        EXCL="--exclude=$base/lib --exclude=$base/no_backup"
        [ "$(cfg .include_cache)" = true ] || EXCL="$EXCL --exclude=$base/cache --exclude=$base/code_cache" ;;
    esac
    # A FATAL tar exit (>1, e.g. an unreadable node) yields a valid-but-short archive that the
    # readback below would pass. A sentinel captures it; a benign exit 1 (live file changed) is
    # ignored. Pairs with the readback, which catches a truncated write.
    rm -f "$DEST/.trc"
    if use_data_age; then out="$out.age"; enc=age
      { exec_ns "$TAR" $TARC $EXCL -C "$parent" -c "$base" 2>/dev/null || { _tc=$?; [ "$_tc" -gt 1 ] && echo "$_tc" > "$DEST/.trc"; }; } | comp "$COMP" | enc_age "$out"
    else
      { exec_ns "$TAR" $TARC $EXCL -C "$parent" -c "$base" 2>/dev/null || { _tc=$?; [ "$_tc" -gt 1 ] && echo "$_tc" > "$DEST/.trc"; }; } | comp "$COMP" > "$out"
    fi
    [ -f "$DEST/.trc" ] && { audit "backup tar aborted (exit $(cat "$DEST/.trc" 2>/dev/null)) $typ $PKG"; rm -f "$DEST/.trc"; finish false ERR_BACKUP_TAR; return 1; }
    # completeness check: GNU tar may exit 1 on live data (file changed) which is
    # fine, so we cannot trust the pipeline rc; instead confirm the written archive
    # reads back as a complete tar (catches a truncated write: disk full, interrupt).
    if [ "$enc" = age ]; then
      dec_age "$out" 2>/dev/null | { case "$COMP" in gzip) "$GZIP" -dc ;; lz4) "$ZSTD" -dq --format=lz4 -c ;; none) cat ;; *) "$ZSTD" -dqc ;; esac; } | exec_ns "$TAR" -t >/dev/null 2>&1 \
        || { audit "backup archive incomplete $typ $PKG"; finish false ERR_BACKUP_INCOMPLETE; return 1; }
    else
      decomp "$out" | exec_ns "$TAR" -t >/dev/null 2>&1 \
        || { audit "backup archive incomplete $typ $PKG"; finish false ERR_BACKUP_INCOMPLETE; return 1; }
    fi
    stored="$(stat -c %s "$out" 2>/dev/null || echo 0)"
    sha="$(sha256sum "$out" 2>/dev/null | cut -d' ' -f1)"
    emit_item "$typ" "$(basename "$out")" "$COMP" "$enc" "$orig" "$stored" "$sha" "${ctx:-}" "$uid" "$gid"
  }

  # ART dexopt profiles: the app's compilation profiles (ref/<pkg> + cur/<u>/<pkg>) so a
  # restored app keeps its warm/optimized state instead of recompiling cold. Optional and
  # best-effort: a failure here never fails the backup (ART regenerates profiles anyway).
  archive_profiles() {
    _pr="/data/misc/profiles"; _mem=""
    [ -e "$_pr/ref/$PKG" ]     && _mem="$_mem ref/$PKG"
    [ -e "$_pr/cur/$U/$PKG" ]  && _mem="$_mem cur/$U/$PKG"
    [ -n "$_mem" ] || return 0
    ext="$(comp_ext "$COMP")"; out="$DEST/profiles.${ext}"; enc=none
    if use_data_age; then out="$out.age"; enc=age
      exec_ns "$TAR" $TARC -C "$_pr" -c $_mem 2>/dev/null | comp "$COMP" | enc_age "$out"
    else
      exec_ns "$TAR" $TARC -C "$_pr" -c $_mem 2>/dev/null | comp "$COMP" > "$out"
    fi
    if [ "$enc" = age ]; then
      dec_age "$out" 2>/dev/null | { case "$COMP" in gzip) "$GZIP" -dc ;; lz4) "$ZSTD" -dq --format=lz4 -c ;; none) cat ;; *) "$ZSTD" -dqc ;; esac; } | exec_ns "$TAR" -t >/dev/null 2>&1 || { rm -f "$out"; return 0; }
    else
      decomp "$out" | exec_ns "$TAR" -t >/dev/null 2>&1 || { rm -f "$out"; return 0; }
    fi
    stored="$(stat -c %s "$out" 2>/dev/null || echo 0)"; sha="$(sha256sum "$out" 2>/dev/null | cut -d' ' -f1)"
    emit_item profiles "$(basename "$out")" "$COMP" "$enc" 0 "$stored" "$sha" "" 0 0
  }

  # count selected items for "N of M" progress (apk + the five data trees)
  ITEMN=0; ITEMOF=0
  for _cit in apk data data_de obb external media; do
    echo " $ITEMS " | grep -q " $_cit " && ITEMOF=$(( ITEMOF + 1 ))
  done

  # APK: always compressed, never raw; crypto only if encrypt_apk
  APKS='[]'
  if echo " $ITEMS " | grep -q ' apk '; then
    ITEMN=$(( ITEMN + 1 )); progx 15 apk "$PKG" "" "" "$ITEMN" "$ITEMOF" apk
    for p in $(fw pm path --all "$PKG" 2>/dev/null | sed 's/^package://'); do
      name="$(basename "$p")"
      if use_apk_age; then
        "$ZSTD" -q -T0 "-$APKLEVEL" -c "$p" | enc_age "$DEST/${name}.zst.age" \
          || { audit "backup apk write failed $PKG ($name)"; finish false ERR_BACKUP_APK; return; }
        an="${name}.zst.age"
      else
        "$ZSTD" -q -T0 "-$APKLEVEL" -c "$p" > "$DEST/${name}.zst" \
          || { audit "backup apk write failed $PKG ($name)"; finish false ERR_BACKUP_APK; return; }
        an="${name}.zst"
      fi
      APKS="$(printf '%s' "$APKS" | "$JQ" --arg a "$an" '. + [$a]')"
    done
  fi

  # freeze app, then archive each data item
  prog 30 freezing "$PKG"; freeze "$PKG"
  echo " $ITEMS " | grep -q ' data '     && { ITEMN=$(( ITEMN + 1 )); progx 40 data     "$PKG" "" "" "$ITEMN" "$ITEMOF" data;     archive_dir data     "/data/user/$U/$PKG" || return; }
  echo " $ITEMS " | grep -q ' data_de '  && { ITEMN=$(( ITEMN + 1 )); progx 55 data_de  "$PKG" "" "" "$ITEMN" "$ITEMOF" data_de;  archive_dir data_de  "/data/user_de/$U/$PKG" || return; }
  echo " $ITEMS " | grep -q ' external ' && { ITEMN=$(( ITEMN + 1 )); progx 65 external "$PKG" "" "" "$ITEMN" "$ITEMOF" external; archive_dir external "/data/media/$U/Android/data/$PKG" || return; }
  echo " $ITEMS " | grep -q ' obb '      && { ITEMN=$(( ITEMN + 1 )); progx 72 obb      "$PKG" "" "" "$ITEMN" "$ITEMOF" obb;      archive_dir obb      "/data/media/$U/Android/obb/$PKG" || return; }
  echo " $ITEMS " | grep -q ' media '    && { ITEMN=$(( ITEMN + 1 )); progx 80 media    "$PKG" "" "" "$ITEMN" "$ITEMOF" media;    archive_dir media    "/data/media/$U/Android/media/$PKG" || return; }
  echo " $ITEMS " | grep -q ' data '     && archive_profiles   # ART profiles ride along with app data (best-effort)

  # framework state (shell)
  prog 86 framework "$PKG"
  # runtime permissions (no awk: toybox lacks it). Slice the runtime section with
  # sed, keep granted= lines, emit "<perm>\t<true|false>", then build JSON via jq.
  # scope to this user's block under "Packages:" first (dumpsys lists runtime permissions
  # per "User N:"; the earlier "Domain verification status:" section has "User N:" lines too)
  PERMS_TSV="$(sed -n '/^Packages:/,/^[^ ]/p' "$DUMPF" | sed -n "/^ *User $U:/,/^ *User [0-9]/p" | sed -n '/runtime permissions:/,/^$/p' | grep 'granted=' | while IFS= read -r ln; do
      nm="${ln%%:*}"; nm="$(printf '%s' "$nm" | tr -d ' \t')"
      case "$ln" in *granted=true*) g=true ;; *) g=false ;; esac
      [ -n "$nm" ] && printf '%s\t%s\n' "$nm" "$g"
    done)"
  PERMS_JSON="$(printf '%s\n' "$PERMS_TSV" | "$JQ" -R -s 'split("\n")|map(select(length>0)|split("\t")|{name:.[0],granted:(.[1]=="true")})')"
  [ -n "$PERMS_JSON" ] || PERMS_JSON='[]'
  # app ops (per user)
  APPOPS_JSON="$(fw cmd appops get --user "$U" "$PKG" 2>/dev/null | "$JQ" -R -s '
      split("\n")|map(select(test(": "))
        |{op:(.|sub("^ +";"")|split(":")[0]), mode:(.|split(": ")[1]|split(";")[0])}
        |select(.op|test("^[A-Z][A-Z0-9_]*$")))')"
  [ -n "$APPOPS_JSON" ] || APPOPS_JSON='[]'
  # uid-mode AppOps (where LineageOS-style permission revocations live); captured cleanly
  # per uid and restored at uid scope. See fwstate_capture for the shared shape.
  AUID="$(stat -c %u "/data/user/$U/$PKG" 2>/dev/null)"; APPOPS_UID_JSON='[]'
  case "$AUID" in ''|*[!0-9]*) : ;; *)
    APPOPS_UID_JSON="$(fw cmd appops get --uid "$AUID" 2>/dev/null | "$JQ" -R -s '
      split("\n")|map(select(test("^[A-Z][A-Z0-9_]+: "))
        |{op:(.|split(": ")[0]), mode:(.|split(": ")[1]|split(";")[0]|sub(" .*";""))}
        |select(.mode|test("^(ignore|deny|foreground)$")))')"; [ -n "$APPOPS_UID_JSON" ] || APPOPS_UID_JSON='[]' ;;
  esac
  # Extra grants that reset on reinstall (captured as state, restored like appops so an
  # automation/accessibility app works again right after restore; Swift Backup does this):
  #   - Doze battery-exemption (deviceidle whitelist)
  #   - notification-listener components this app has enabled
  #   - accessibility-service components this app has enabled
  _pe="$(printf '%s' "$PKG" | sed 's/\./\\./g')"
  DOZE=false; fw dumpsys deviceidle whitelist 2>/dev/null | grep -qE "(^|,)$_pe(,|\$)" && DOZE=true
  NLJSON="$(fw /system/bin/settings --user "$U" get secure enabled_notification_listeners 2>/dev/null | tr ':' '\n' | grep "^$PKG/" | "$JQ" -R -s 'split("\n")|map(select(length>0))')"; [ -n "$NLJSON" ] || NLJSON='[]'
  ACCJSON="$(fw /system/bin/settings --user "$U" get secure enabled_accessibility_services 2>/dev/null | tr ':' '\n' | grep "^$PKG/" | "$JQ" -R -s 'split("\n")|map(select(length>0))')"; [ -n "$ACCJSON" ] || ACCJSON='[]'
  # ssaid: OPT-IN only (.ssaid arg). The device ANDROID_ID is sensitive and its
  # restore rewrites a system file, so we never capture it unless asked.
  SSAID=""; SSF="/data/system/users/$U/settings_ssaid.xml"
  if [ "$(jget "$ARGS" '.ssaid')" = true ] && [ -f "$SSF" ]; then
    if is_abx "$SSF"; then SSTMP="$STATE/staging/ssaid-cap.$OPID.xml"; abx_to_xml "$SSF" "$SSTMP"; SSX="$(cat "$SSTMP" 2>/dev/null)"; rm -f "$SSTMP"
    else SSX="$(cat "$SSF" 2>/dev/null)"; fi
    SSAID="$(printf '%s' "$SSX" | tr '>' '\n' | grep "package=\"$PKG\"" | grep -o 'value="[0-9a-fA-F]*"' | head -1 | sed 's/value="//;s/"//')"
  fi
  # per-app network policy: OPT-IN only (.netpolicy arg). ROM-specific (LineageOS et al.)
  # <uid-policy> in /data/system/netpolicy.xml; its restore rewrites a system file, so it
  # is captured only when asked. Store the policy integer for the app's current uid.
  NETPOL=""
  if [ "$(jget "$ARGS" '.netpolicy')" = true ]; then
    _npau="$(stat -c %u "/data/user/$U/$PKG" 2>/dev/null)"; case "$_npau" in ''|*[!0-9]*) _npau="" ;; esac
    # Framework-first capture: read the LIVE policy via getUidPolicy. The running NPMS keeps the
    # policy in memory and can lag netpolicy.xml, so a UID with an active REJECT_ALL may have no
    # <uid-policy> entry on disk yet, the file capture then records nothing and the restore has
    # nothing to apply (policy active in memory but absent from the file on disk).
    if [ -n "$_npau" ] && [ -f "$MODDIR/etc/vdbackup_helper.dex" ]; then
      _ngr="$(LD_LIBRARY_PATH= app_process -Djava.class.path="$MODDIR/etc/vdbackup_helper.dex" \
          /system/bin ru.vd171.vdbackup.Helper netpolicy-get "$_npau" 2>/dev/null)"
      _ngp="$(printf '%s' "$_ngr" | sed -n 's/.*"policy":\(-\{0,1\}[0-9]\{1,\}\).*/\1/p')"
      case "$_ngp" in ''|-*|0) : ;; *) NETPOL="$_ngp" ;; esac
    fi
    # Fallback: parse netpolicy.xml, only when the framework read gave nothing (ROM without the call).
    if [ -z "$NETPOL" ] && [ -n "$_npau" ] && [ -f /data/system/netpolicy.xml ]; then
      _npx="$STATE/staging/npcap.$OPID.xml"
      if is_abx /data/system/netpolicy.xml; then abx_to_xml /data/system/netpolicy.xml "$_npx" 2>/dev/null; else cp /data/system/netpolicy.xml "$_npx"; fi
      # attribute-order-independent: the ABX->XML decode can emit uid/policy in either order
      # (varies by ROM/version), so match the <uid-policy> element by uid, then pull policy.
      NETPOL="$(grep -oE "<uid-policy [^>]*>" "$_npx" 2>/dev/null | grep "uid=\"$_npau\"" | grep -oE 'policy="[0-9]+"' | grep -oE '[0-9]+' | head -1)"
      rm -f "$_npx"
    fi
  fi

  # manifest
  prog 90 manifest "$PKG"
  FP="$(getprop ro.build.fingerprint)"; SDK="$(getprop ro.build.version.sdk)"
  SEL="$(getenforce 2>/dev/null | tr 'A-Z' 'a-z')"
  ROOTSOL=unknown
  if   [ -d /data/adb/ap ]; then ROOTSOL=APatch
  elif [ -e /data/adb/ksud ] || [ -d /data/adb/ksu ]; then ROOTSOL=KernelSU
  elif [ -d /data/adb/magisk ]; then ROOTSOL=Magisk
  fi
  # manifest: APPEND-ONLY and forever restorable (see ARCHITECTURE.md). format_version
  # gates any change; fields may be added but never removed/renamed/repurposed, and
  # restore reads every field defensively so old backups never stop restoring.
  "$JQ" -n \
    --arg producer "VDBackup $(sed -n 's/^version=//p' "$MODDIR/module.prop")" \
    --arg root "$ROOTSOL" \
    --arg created "$(date -u +%Y-%m-%dT%H:%M:%SZ)" --argjson epoch "$(date +%s)" \
    --arg fp "$FP" --argjson sdk "${SDK:-0}" --arg abi "$abi" --arg sel "${SEL:-unknown}" \
    --argjson user "$U" --arg pkg "$PKG" --arg label "$LABEL" --arg icon "$ICON_B64" --arg vn "${VN:-}" --argjson vc "${VC:-0}" \
    --argjson issys "$ISSYS" --argjson ispriv "$ISPRIV" --argjson apks "$APKS" --slurpfile items "$IFILE" \
    --argjson perms "$PERMS_JSON" --argjson appops "$APPOPS_JSON" --argjson appops_uid "$APPOPS_UID_JSON" --arg ssaid "$SSAID" --arg netpolicy "$NETPOL" \
    --argjson doze "$DOZE" --argjson nl "$NLJSON" --argjson acc "$ACCJSON" \
    --arg installer "$INSTALLER" --argjson enabled "$ENABLED" \
    --argjson cache "$([ "$(cfg .include_cache)" = true ] && echo true || echo false)" \
    '{format_version:1, producer:$producer, created_at:$created, created_epoch:$epoch, mode:"full",
      device:{fingerprint:$fp, sdk:$sdk, abi:$abi, selinux:$sel, root:$root},
      user_id:$user,
      package:{name:$pkg, label:$label, icon:$icon, versionName:$vn, versionCode:$vc, isSystem:$issys, isPriv:$ispriv,
               installer:$installer, enabled:$enabled, apk:{files:$apks}},
      preserve:{selinux:true, uid_gid:true, xattr:true, caps:true, modes:true},
      permissions:{runtime:$perms, appops:$appops, appops_uid:$appops_uid, ssaid:$ssaid, netpolicy:$netpolicy,
                   doze_whitelisted:$doze, notification_listeners:$nl, accessibility_services:$acc},
      summary:{items:($items|length),
               orig_bytes:(([$items[].orig_bytes//0]|add)//0),
               stored_bytes:(([$items[].stored_bytes//0]|add)//0),
               de_data_bytes:(([$items[]|select(.type=="data_de").orig_bytes//0]|add)//0),
               encrypted:([$items[].encryption//"none"]|any(.!="none")),
               cache_included:$cache,
               types:[$items[].type]},
      items:$items}' > "$DEST/manifest.json"
  rm -f "$IFILE"
  sha256sum "$DEST/manifest.json" | cut -d' ' -f1 > "$DEST/manifest.json.sha256"
  media_own -R "$DEST"   # make the finished backup visible under /sdcard/VDBackup

  rm -f "$DUMPF"

  # real verify: re-read each written archive from disk and re-hash it, comparing to
  # the sha256 the manifest recorded at write time (catches truncation / full disk /
  # silent corruption). Gated by .verify arg or cfg .verify, default on for Full.
  if [ "$VERIFY" = true ]; then
    prog 92 verify "$PKG"
    vn="$("$JQ" '.items | length' "$DEST/manifest.json")"; vi=0; VERR=""
    while [ "$vi" -lt "${vn:-0}" ]; do
      varc="$("$JQ" -r ".items[$vi].archive // empty" "$DEST/manifest.json")"
      vwant="$("$JQ" -r ".items[$vi].sha256 // empty" "$DEST/manifest.json")"
      vi=$((vi+1))
      { [ -z "$varc" ] || [ -z "$vwant" ]; } && continue
      vgot="$(sha256sum "$DEST/$varc" 2>/dev/null | cut -d' ' -f1)"
      # a killed/short sha read yields an empty hash; re-read once from disk before calling it a
      # mismatch, so transient resource pressure never fakes a corruption.
      [ -n "$vgot" ] || vgot="$(sha256sum "$DEST/$varc" 2>/dev/null | cut -d' ' -f1)"
      [ "$vgot" = "$vwant" ] || VERR="$VERR $varc"
    done
    if [ -n "$VERR" ]; then audit "verify FAILED $PKG:$VERR"; finish false ERR_VERIFY; return; fi
    audit "verify ok $PKG"
  fi

  # ship the PC recovery guide inside every encrypted backup (openability)
  if use_data_age || use_apk_age; then cp "$MODDIR/etc/RECOVERY.md" "$DEST/RECOVERY.md" 2>/dev/null; fi

  # metadata privacy: an encrypted-data backup must not leak its metadata (permissions,
  # app label/icon, file sizes, SELinux context, the item list) to whoever only holds the files.
  # Keep the full manifest, but encrypted: move it into manifest.full.age (passphrase), leave a
  # NON-SENSITIVE marker in manifest.json so every "a finished backup lives here" loop still finds
  # it, and drop a tiny LISTING stub in two forms, device-key (fast local listing, no passphrase)
  # and passphrase (portable: a moved backup stays identifiable with the passphrase). The package
  # name is the dir name either way (the one accepted residual); every other field is encrypted.
  # Gated on use_data_age only: an APK-only encrypted backup has plaintext data, so hiding its
  # metadata would buy nothing. Runs AFTER verify (which needs the plaintext manifest).
  if use_data_age; then
    # stub = only what the Backups list shows; the package name is already the dir name.
    seal_meta "$DEST" '{format_version, created_at, mode, encrypted:true,
               package:{name:.package.name, label:.package.label, icon:.package.icon,
                        versionName:.package.versionName, versionCode:.package.versionCode},
               types:(.summary.types // [])}' || { finish false ERR_META_ENC; return; }
    media_own -R "$DEST"
  fi

  # transfer the built backup to a remote destination when configured.
  # transfer_full already calls finish false + returns non-zero on failure;
  # do not overwrite that with success.
  prog 95 transfer "$PKG"; transfer_full || return
  # destination-authoritative: an APP backup lives at the dest only, so drop the internal copy.
  # local: list/restore/delete/info are dest-aware
  # via backup_roots. telegram: the channel is the index (list-remote), restore pulls by message-id,
  # delete removes the message, so the internal copy is pure duplication (and double-lists). rclone
  # and gdrive have no remote list/pull yet, so remote_only() excludes them (they keep the internal
  # copy). Done HERE, not in transfer_full: path/special backups share transfer_full but their
  # list/restore are internal-only.
  if remote_only; then rm -rf "$DEST"; fi
  audit "backup done $PKG -> $DEST"; notify backup_done "$PKG"
  BK_FAIL=""   # success: keep the completed backup (the EXIT trap's rm -rf "" is a no-op)
  # opt-in: apply "keep last N" to a manual (non-batch) backup too, so repeated manual backups of one
  # app do not pile up (the batch/auto path already prunes via its own .keep). Uses the tested prune
  # verb: keeps the newest N real backups, never a pinned one, so it can never leave a stale backup.
  if [ "${IN_BATCH:-0}" != 1 ] && [ "$(cfg .manual_keep)" = true ]; then
    _mk="$(cfg .auto_backup_keep)"; case "$_mk" in ''|*[!0-9]*) _mk=5 ;; esac
    [ "$_mk" -ge 1 ] && "$MODDIR/scripts/helper.sh" prune "$("$JQ" -nc --arg p "$PKG" --argjson u "$U" --argjson k "$_mk" '{package:$p,user:$u,keep:$k}' | base64 | tr -d '\n')" >/dev/null 2>&1
  fi
  finish true ERR_NONE
}

# Restore from a restic snapshot: restic restore -> staging, pm install the APKs,
# move the data dirs into place and remap ownership/context.
do_restore_snapshot() {
  DESTID="$(jget "$ARGS" '.dest')"; SNAP="$(jget "$ARGS" '.snapshot')"
  PKG="$(jget "$ARGS" '.package')"; U="$(jget "$ARGS" '.user // 0')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac
  valid_pkg "$PKG" || { finish false ERR_NO_PACKAGE; return; }   # same guard as backup()/restore(): a package with a slash feeds rm -rf "/data/user/$U/$PKG"
  is_root_manager "$PKG" && { audit "refused root manager restore: $PKG"; finish false ERR_ROOT_MANAGER; return; }
  { [ -z "$SNAP" ] || [ "$SNAP" = null ]; } && SNAP=latest
  resolve_dest
  [ -n "$DREPO" ] || { finish false ERR_NO_REPO; return; }
  transport_guard snapshot || return
  case "$DREPO" in /*) : ;; *) net_guard || return ;; esac   # remote restic repo
  export RESTIC_PASSWORD_FILE="$SECRETS/creds/$DESTID.pass"
  mkdir -p "$STATE/cache"; export XDG_CACHE_HOME="$STATE/cache"   # restic cache: / is read-only
  prog 5 fetching "$PKG"; audit "restore-snapshot start $PKG"; notify restore_start "$PKG"
  freeze "$PKG"
  ST="$STATE/staging/restore.$OPID"; rm -rf "$ST"; mkdir -p "$ST"
  prog 30 restoring "$PKG"
  # --tag pins `latest` to THIS package's snapshots: a shared restic repo dedups across
  # apps, so a bare `latest` is whatever app was backed up last, not this one.
  exec_ns "$RESTIC" -r "$DREPO" restore "$SNAP" --tag "vdbackup,$PKG" --target "$ST" \
    --include "/data/user/$U/$PKG" --include "/data/user_de/$U/$PKG" \
    --include "/data/media/$U/Android/data/$PKG" --include "/data/media/$U/Android/obb/$PKG" \
    --include "/data/media/$U/Android/media/$PKG" --include "/data/app" \
    --include "$STATE/snapmeta/$PKG.json" >/dev/null 2>&1 \
    || { audit "restore-snapshot restic failed $PKG"; finish false ERR_RESTORE; return; }
  # install APKs found in the restored tree
  prog 55 installing "$PKG"
  verifier_off
  SESSION="$(fw pm install-create $(pm_install_flags) $(installer_flag "") --user "$U" 2>/dev/null | sed -n 's/.*\[\([0-9]*\)\].*/\1/p')"
  if [ -n "$SESSION" ]; then
    # pm (system_server) cannot read the restic staging under /data/adb (adb_data_file) under
    # strict SELinux; copy each APK to /data/local/tmp (shell_data_file), install-write, clean up.
    _stage_new || { finish false ERR_RESTORE; return; }; _atmp="$STAGE_NEW"
    find "$ST/data/app" -name '*.apk' 2>/dev/null | while IFS= read -r apk; do
      _a="$_atmp/$(basename "$apk")"; cp "$apk" "$_a" 2>/dev/null \
        && fw pm install-write "$SESSION" "$(basename "$apk" .apk)" "$_a" >/dev/null 2>&1
    done
    exec_ns restorecon -R "$_atmp" 2>/dev/null
    fw pm install-commit "$SESSION" >/dev/null 2>&1
    _stage_free "$_atmp"
  fi
  install_ok restore-snapshot || { rm -rf "$ST"; return; }
  wait_datadir "/data/user/$U/$PKG"
  LIVEU="$(stat -c %u "/data/user/$U/$PKG" 2>/dev/null || echo 0)"; LIVEG="$(stat -c %g "/data/user/$U/$PKG" 2>/dev/null || echo 0)"
  LIVECTX="$(exec_ns ls -Zd "/data/user/$U/$PKG" 2>/dev/null | cut -d' ' -f1)"
  prog 75 extracting "$PKG"
  for rel in "data/user/$U/$PKG" "data/user_de/$U/$PKG" "data/media/$U/Android/data/$PKG" \
             "data/media/$U/Android/obb/$PKG" "data/media/$U/Android/media/$PKG"; do
    src="$ST/$rel"; dst="/$rel"; [ -d "$src" ] || continue
    rm -rf "$dst"; mkdir -p "$(dirname "$dst")"
    cp -a "$src" "$dst" || { audit "restore-snapshot copy failed $PKG ($rel)"; finish false ERR_RESTORE; return; }
    case "$rel" in
      data/user/*)       _rt=data ;;
      data/user_de/*)    _rt=data_de ;;
      */Android/data/*)  _rt=external ;;
      */Android/obb/*)   _rt=obb ;;
      */Android/media/*) _rt=media ;;
      *)                 _rt=other ;;
    esac
    remap_restored "$_rt" "$dst"
  done
  prog 90 framework "$PKG"; fwstate_apply "$ST$STATE/snapmeta/$PKG.json"
  rm -rf "$ST"
  prog 97 framework "$PKG"; audit "restore-snapshot done $PKG"; notify restore_done "$PKG"
  finish true ERR_NONE
}

# Restore from a Mirror: pm install the mirrored APKs, rsync the data dirs back, remap.
do_restore_mirror() {
  DESTID="$(jget "$ARGS" '.dest')"; PKG="$(jget "$ARGS" '.package')"; U="$(jget "$ARGS" '.user // 0')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac
  valid_pkg "$PKG" || { finish false ERR_NO_PACKAGE; return; }   # same guard as backup()/restore(): a package with a slash feeds rm -rf / rsync --delete on "/data/user/$U/$PKG"
  is_root_manager "$PKG" && { audit "refused root manager restore: $PKG"; finish false ERR_ROOT_MANAGER; return; }
  resolve_dest
  transport_guard mirror || return
  [ "$DTYPE" = local ] || net_guard || return
  mirror_local_dest || return
  prog 5 fetching "$PKG"; audit "restore-mirror start $PKG"; notify restore_start "$PKG"
  if [ "$DTYPE" = local ]; then SRC="$(remote_pfx)/$PKG"
  else SRC="$STATE/staging/mrestore.$OPID"; rm -rf "$SRC"; mkdir -p "$SRC"
       # a partial/failed download must abort BEFORE the rsync --delete below, or --delete
       # against an incomplete source wipes live files that the full backup still holds.
       exec_ns "$RCLONE" --config "$SECRETS/rclone.conf" copy "$DREMOTE:$(remote_pfx)/$PKG" "$SRC" >/dev/null 2>&1 \
         || { audit "restore-mirror fetch failed $PKG"; finish false ERR_TRANSFER; return; }; fi
  [ -d "$SRC" ] || { finish false ERR_NO_BACKUP; return; }
  freeze "$PKG"
  prog 35 installing "$PKG"
  verifier_off
  SESSION="$(fw pm install-create $(pm_install_flags) $(installer_flag "") --user "$U" 2>/dev/null | sed -n 's/.*\[\([0-9]*\)\].*/\1/p')"
  if [ -n "$SESSION" ] && [ -d "$SRC/apk" ]; then
    _stage_new || { finish false ERR_RESTORE; return; }; TMP="$STAGE_NEW"   # /data/local/tmp (shell_data_file): pm (system_server) cannot read /data/adb (adb_data_file) under strict SELinux
    for af in "$SRC"/apk/*.zst; do [ -e "$af" ] || continue
      bn="$(basename "$af" .zst)"; "$ZSTD" -dqc "$af" > "$TMP/$bn"
      fw pm install-write "$SESSION" "${bn%.apk}" "$TMP/$bn" >/dev/null 2>&1; done
    exec_ns restorecon -R "$TMP" 2>/dev/null
    fw pm install-commit "$SESSION" >/dev/null 2>&1; _stage_free "$TMP"
  fi
  install_ok restore-mirror || { [ "$DTYPE" = local ] || rm -rf "$SRC"; return; }
  wait_datadir "/data/user/$U/$PKG"
  LIVEU="$(stat -c %u "/data/user/$U/$PKG" 2>/dev/null || echo 0)"; LIVEG="$(stat -c %g "/data/user/$U/$PKG" 2>/dev/null || echo 0)"
  LIVECTX="$(exec_ns ls -Zd "/data/user/$U/$PKG" 2>/dev/null | cut -d' ' -f1)"
  prog 70 extracting "$PKG"
  _mfail=0
  restore_one() { # <label> <dst>
    # Gate ONLY on the component dir's presence, never on it being non-empty. A present-but-empty
    # component is legitimate (the live source was empty at backup time, and a failed mirror backup
    # finishes false instead of being kept), so Mirror must still run rsync --delete to empty the
    # live dir and keep its 1:1 contract. An ABSENT component (source did not exist at backup) is
    # skipped. Do NOT add a non-empty guard here: it silently retains stale live data.
    [ -d "$SRC/$1" ] || return 0
    mkdir -p "$2"
    exec_ns "$RSYNC" -a --delete "$SRC/$1/" "$2/" >/dev/null 2>&1 || { _mfail=1; audit "restore-mirror rsync failed $PKG ($1)"; }
    remap_restored "$1" "$2"
  }
  restore_one data     "/data/user/$U/$PKG"
  restore_one data_de  "/data/user_de/$U/$PKG"
  restore_one external "/data/media/$U/Android/data/$PKG"
  restore_one obb      "/data/media/$U/Android/obb/$PKG"
  restore_one media    "/data/media/$U/Android/media/$PKG"
  prog 90 framework "$PKG"; [ -f "$SRC/meta.json" ] && fwstate_apply "$SRC/meta.json"
  [ "$DTYPE" = local ] || rm -rf "$SRC"
  prog 97 framework "$PKG"
  [ "$_mfail" = 0 ] || { audit "restore-mirror completed with rsync errors $PKG"; finish false ERR_RESTORE; return; }
  audit "restore-mirror done $PKG"; notify restore_done "$PKG"
  finish true ERR_NONE
}

# ----------------------------------------------------------------------
restore() {
  [ "$(jget "$ARGS" '.mode')" = snapshot ] && { do_restore_snapshot; return; }
  [ "$(jget "$ARGS" '.mode')" = mirror ]   && { do_restore_mirror;   return; }
  REF="$(jget "$ARGS" '.ref')"
  ASSYS="$(jget "$ARGS" '.as_system')"; DATAONLY="$(jget "$ARGS" '.data_only')"
  [ -n "$REF" ] && [ -d "$REF" ] || { finish false ERR_NO_BACKUP; return; }
  M="$REF/manifest.json"
  [ -f "$M" ] || { finish false ERR_NO_MANIFEST; return; }
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  _enc=0; ls "$REF"/*.age >/dev/null 2>&1 && _enc=1
  # an encrypted-data backup keeps its real manifest in manifest.full.age; manifest.json is a
  # non-sensitive marker (no package/perms/items). Resolve the package from the path, decrypt the
  # full manifest with the passphrase, then read everything from the plaintext exactly as before.
  _encmani=0; [ -f "$REF/manifest.full.age" ] && _encmani=1
  # selective restore: .items limits what is restored (empty/absent = everything)
  RITEMS="$(jget "$ARGS" '.items | join(" ")')"; [ "$RITEMS" = null ] && RITEMS=""
  want_item() { [ -z "$RITEMS" ] && return 0; case " $RITEMS " in *" $1 "*) return 0 ;; *) return 1 ;; esac; }
  # integrity: verify the marker before trusting it.
  if [ -f "$M.sha256" ]; then
    want="$(cat "$M.sha256")"; got="$(sha256sum "$M" | cut -d' ' -f1)"
    [ "$want" = "$got" ] || { finish false ERR_MANIFEST_SHA; return; }
  fi
  if [ "$_encmani" = 1 ]; then
    # package from the path (<backups_dir>/<pkg>/<TS_VC>); needed to find the stored passphrase
    PKG="$(basename "$(dirname "$REF")")"
    [ -z "$PW" ] && PW="$(default_pass "$PKG")"
    [ -n "$PW" ] || { finish false ERR_CRYPTO_PASS; return; }
    crypto_available || { finish false ERR_CRYPTO_UNAVAIL; return; }
    _pm="$STATE/staging/manifest.$OPID"
    dec_age "$REF/manifest.full.age" > "$_pm" 2>/dev/null
    if [ ! -s "$_pm" ]; then
      # wrong default -> a batch may supply one shared passphrase; try it before giving up
      _bpw="$(jget "$ARGS" '.batch_password')"
      if [ -n "$_bpw" ]; then PW="$_bpw"; dec_age "$REF/manifest.full.age" > "$_pm" 2>/dev/null; fi
      [ -s "$_pm" ] || { rm -f "$_pm"; finish false ERR_CRYPTO_PASS; return; }
    fi
    # integrity of the decrypted manifest (sha of the plaintext, recorded at backup time)
    if [ -f "$REF/manifest.full.age.sha256" ]; then
      [ "$(cat "$REF/manifest.full.age.sha256")" = "$(sha256sum "$_pm" | cut -d' ' -f1)" ] \
        || { rm -f "$_pm"; finish false ERR_MANIFEST_SHA; return; }
    fi
    M="$_pm"   # read the real manifest from here on; the passphrase is already proven
  fi
  PKG="$("$JQ" -r '.package.name' "$M")"; U="$("$JQ" -r '.user_id // 0' "$M")"
  is_root_manager "$PKG" && { audit "refused root manager restore: $PKG"; finish false ERR_ROOT_MANAGER; return; }
  case "$U" in ""|*[!0-9]*) U=0 ;; esac
  valid_pkg "$PKG" || { finish false ERR_NO_PACKAGE; return; }
  # encrypted DATA archives need the passphrase. For an encrypted-manifest backup it is
  # already proven (the manifest decrypted above), so skip the re-check. For an older encrypted
  # backup with a plaintext manifest, resolve the stored default (the app's OWN pass.app.<pkg> if
  # set, else the global) and verify it up front so a wrong one prompts cleanly instead of failing
  # partway through. A wrong age scrypt passphrase decrypts to nothing.
  [ "$_enc" = 1 ] && [ -z "$PW" ] && PW="$(default_pass "$PKG")"
  if [ "$_enc" = 1 ] && [ "$_encmani" = 0 ]; then
    [ -n "$PW" ] || { finish false ERR_CRYPTO_PASS; return; }           # nothing stored to try
    crypto_available || { finish false ERR_CRYPTO_UNAVAIL; return; }
    _vt="$(ls -S "$REF"/*.age 2>/dev/null | tail -n1)"
    if [ -n "$_vt" ] && [ -z "$(dec_age "$_vt" 2>/dev/null | head -c1)" ]; then
      # a batch restore may supply one shared password (for older backups made with a different
      # passphrase); try it before giving up, so a mixed batch completes with it entered once.
      _bpw="$(jget "$ARGS" '.batch_password')"
      if [ -n "$_bpw" ]; then _opw="$PW"; PW="$_bpw"
        [ -n "$(dec_age "$_vt" 2>/dev/null | head -c1)" ] || { PW="$_opw"; finish false ERR_CRYPTO_PASS; return; }
      else finish false ERR_CRYPTO_PASS; return; fi
    fi
  fi

  # restore-test: extract every archive into a temp dir under the state dir and report
  # whether each extracts cleanly and its sha256 matches the manifest. Touches no live
  # app dir (/data/data, /data/user_de, ...), no install, no force-stop. Temp removed.
  if [ "$(jget "$ARGS" '.test')" = true ]; then
    prog 5 testing "$PKG"; audit "restore-test start $PKG"
    TDIR="$STATE/staging/rtest.$OPID"; rm -rf "$TDIR"; mkdir -p "$TDIR"
    TERR=""; TTOTAL=0; TFAIL=0
    n="$("$JQ" '.items | length' "$M")"; i=0
    while [ "$i" -lt "${n:-0}" ]; do
      arc="$("$JQ" -r ".items[$i].archive // empty" "$M")"
      want="$("$JQ" -r ".items[$i].sha256 // empty" "$M")"
      i=$((i+1))
      [ -n "$arc" ] || continue
      TTOTAL=$((TTOTAL+1)); af="$REF/$arc"
      [ -s "$af" ] || { TFAIL=$((TFAIL+1)); TERR="$TERR missing:$arc"; continue; }
      if [ -n "$want" ]; then
        got="$(sha256sum "$af" 2>/dev/null | cut -d' ' -f1)"
        [ "$got" = "$want" ] || { TFAIL=$((TFAIL+1)); TERR="$TERR sha:$arc"; continue; }
      fi
      sub="$TDIR/item$i"; mkdir -p "$sub"
      _tenc=none; echo "$arc" | grep -q '\.age$' && _tenc=age
      archive_safe "$af" "$_tenc" || { TFAIL=$((TFAIL+1)); TERR="$TERR unsafe:$arc"; continue; }
      if echo "$arc" | grep -q '\.age$'; then
        if [ -z "$PW" ]; then TFAIL=$((TFAIL+1)); TERR="$TERR nopass:$arc"; continue; fi
        dec_age "$af" | { case "$arc" in
            *.tar.gz*) "$GZIP" -dc ;; *.tar.lz4*) "$ZSTD" -dq --format=lz4 -c ;;
            *.tar.zst*) "$ZSTD" -dqc ;; *) cat ;; esac; } | exec_ns "$TAR" $NAN -x -C "$sub" 2>/dev/null \
          || { TFAIL=$((TFAIL+1)); TERR="$TERR extract:$arc"; }
      else
        decomp "$af" | exec_ns "$TAR" $NAN -x -C "$sub" 2>/dev/null || { TFAIL=$((TFAIL+1)); TERR="$TERR extract:$arc"; }
      fi
    done
    rm -rf "$TDIR"
    TERR="$(printf '%s' "$TERR" | sed 's/^ *//')"
    audit "restore-test done $PKG ok=$([ "$TFAIL" = 0 ] && echo true || echo false) failed=$TFAIL"
    # in a batch, record the per-app result instead of writing the op's terminal state.
    if [ "${IN_BATCH:-0}" = 1 ]; then if [ "$TFAIL" -eq 0 ]; then LAST_OK=true; else LAST_OK=false; fi; return; fi
    "$JQ" -n --arg opid "$OPID" --arg pkg "$PKG" --argjson total "$TTOTAL" --argjson failed "$TFAIL" --arg errs "$TERR" \
      '{opid:$opid,percent:100,phase:"finished",done:true, ok:($failed==0),
        code:(if $failed==0 then "ERR_NONE" else "ERR_RESTORE_TEST" end),
        restore_test:true, package:$pkg, archives:$total, failed:$failed,
        errors:($errs|split(" ")|map(select(length>0)))}' > "$PROG"
    return
  fi

  # an uninstalled target can only be restored by (re)installing its APK first: the data
  # dirs do not exist yet, so data/obb/media have nowhere to land. Force the APK in even
  # if the selection omitted it; with no APK in the backup the app cannot be restored.
  APK_PRESENT=false; ls "$REF"/base*.apk.zst* >/dev/null 2>&1 && APK_PRESENT=true
  INSTALLED=false; fw pm path --user "$U" "$PKG" >/dev/null 2>&1 && INSTALLED=true
  if [ "$INSTALLED" = false ]; then
    [ "$APK_PRESENT" = true ] || { audit "restore: $PKG not installed and backup has no APK"; finish false ERR_INSTALL; return; }
    [ -n "$RITEMS" ] && case " $RITEMS " in *" apk "*) : ;; *) RITEMS="apk $RITEMS" ;; esac
  fi

  prog 3 fetching "$PKG"; audit "restore start $PKG"; notify restore_start "$PKG"

  freeze "$PKG"

  # restore as a system app: mount the backed-up APK(s) in /system (no pm-install, so PMS
  # scans it as a real system app at next boot) and defer the data restore to that boot,
  # when the app finally has a uid and data dir. Encrypted data is not deferred (the
  # passphrase is not persisted): mount only, the user restores that data after the reboot.
  if [ "$ASSYS" = true ]; then
    prog 25 installing "$PKG"
    [ "$APK_PRESENT" = true ] || { finish false ERR_INSTALL; return; }
    _stage_new || { finish false ERR_INSTALL; return; }; _as="$STAGE_NEW"; _asbase=""; _assplits=""
    for af in "$REF"/base*.apk.zst* "$REF"/split_*.apk.zst*; do
      [ -e "$af" ] || continue
      outname="$(basename "$af" | sed 's/\.zst\(\.age\)\{0,1\}$//')"
      if echo "$af" | grep -q '\.age$'; then
        [ -n "$PW" ] || { finish false ERR_CRYPTO_PASS; _stage_free "$_as"; return; }
        dec_age "$af" | "$ZSTD" -dqc > "$_as/$outname" || { finish false ERR_INSTALL; _stage_free "$_as"; return; }
      else "$ZSTD" -dqc "$af" > "$_as/$outname" || { finish false ERR_INSTALL; _stage_free "$_as"; return; }; fi
      case "$outname" in base*) _asbase="$_as/$outname" ;; *) _assplits="$_assplits $_as/$outname" ;; esac
    done
    [ -n "$_asbase" ] || { finish false ERR_INSTALL; _stage_free "$_as"; return; }
    _spj="$(for s in $_assplits; do printf '%s\n' "$s"; done | "$JQ" -R -s 'split("\n")|map(select(length>0))')"
    _ispriv="$("$JQ" -r '.package.isPriv // false' "$M" 2>/dev/null)"
    _margs="$(printf '{"apk":"%s","splits":%s,"priv":%s,"package":"%s"}' "$_asbase" "$_spj" "$_ispriv" "$PKG" | base64 | tr -d '\n')"
    _mres="$("$MODDIR/scripts/helper.sh" sysmount-apk "$_margs" 2>/dev/null)"
    _stage_free "$_as"
    if ! printf '%s' "$_mres" | grep -q '"ok":true'; then
      _mc="$(printf '%s' "$_mres" | "$JQ" -r '.code // "ERR_SYSMOUNT"' 2>/dev/null)"
      audit "restore-as-system mount failed $PKG: ${_mc:-ERR_SYSMOUNT}"; finish false "${_mc:-ERR_SYSMOUNT}"; return
    fi
    _enc="$("$JQ" -r '[.items[].encryption//"none"]|any(.!="none")' "$M" 2>/dev/null)"; _pd=false
    if [ "$_enc" != true ]; then
      mkdir -p "$STATE/pending_sysrestore"
      "$JQ" -nc --arg ref "$REF" --argjson user "$U" --arg pkg "$PKG" '{ref:$ref,user:$user,package:$pkg}' > "$STATE/pending_sysrestore/$PKG.json"
      _pd=true
    fi
    audit "restore-as-system mounted $PKG pending_data=$_pd"
    "$JQ" -nc --arg opid "$OPID" --arg pkg "$PKG" --argjson pd "$_pd" \
      '{opid:$opid,percent:100,phase:"finished",done:true,ok:true,code:"ERR_NONE",as_system:true,reboot_needed:true,pending_data:$pd,package:$pkg}' > "$PROG"
    return
  fi

  if [ "$DATAONLY" != true ]; then
  # install APKs (decompress to /data/local/tmp, never leave raw behind)
  prog 25 installing "$PKG"
  _stage_new || { finish false ERR_RESTORE; return; }; TMP="$STAGE_NEW"
  [ "${IN_BATCH:-0}" = 1 ] || verifier_off   # a batch turns it off once in the parent (see restore_batch)
  RINST="$("$JQ" -r '.package.installer // empty' "$M" 2>/dev/null)"
  SESSION=""; want_item apk && SESSION="$(fw pm install-create $(pm_install_flags) $(installer_flag "$RINST") --user "$U" 2>/dev/null | sed -n 's/.*\[\([0-9]*\)\].*/\1/p')"
  if [ -n "$SESSION" ]; then
    for af in "$REF"/base*.apk.zst* "$REF"/split_*.apk.zst*; do
      [ -e "$af" ] || continue
      outname="$(basename "$af" | sed 's/\.zst\(\.age\)\{0,1\}$//')"
      if echo "$af" | grep -q '\.age$'; then
        [ -n "$PW" ] || { finish false ERR_CRYPTO_PASS; _stage_free "$TMP"; return; }
        dec_age "$af" | "$ZSTD" -dqc > "$TMP/$outname"
      else
        "$ZSTD" -dqc "$af" > "$TMP/$outname"
      fi
      fw pm install-write "$SESSION" "${outname%.apk}" "$TMP/$outname" >/dev/null 2>&1
    done
    exec_ns restorecon -R "$TMP" 2>/dev/null
    CMT="$(fw pm install-commit "$SESSION" 2>&1)"
  fi
  _stage_free "$TMP"

  # verify the APK actually installed when it was part of this restore: a silent pm
  # failure (broken binder call, rejected session) must never be reported as success,
  # or data is restored into a package that is not there.
  if want_item apk && [ "$APK_PRESENT" = true ]; then
    if [ -z "$SESSION" ] || ! fw pm path --user "$U" "$PKG" >/dev/null 2>&1; then
      audit "restore: APK install failed for $PKG: $(printf '%s' "${CMT:-no session}" | tr '\n' ' ' | cut -c1-200)"
      finish false ERR_INSTALL; return
    fi
  fi
  fi   # end of the APK-install phase (skipped on a data-only boot-apply)

  # live owner of the freshly installed data dir (uid differs per device)
  wait_datadir "/data/user/$U/$PKG"
  LIVEU="$(stat -c %u "/data/user/$U/$PKG" 2>/dev/null || echo 0)"
  LIVEG="$(stat -c %g "/data/user/$U/$PKG" 2>/dev/null || echo 0)"
  # live SELinux context of the freshly installed dir: it carries THIS install's per-app
  # MCS categories (c<n>,...). restorecon only applies the base file_contexts label and
  # does not recompute the seapp_contexts categories on some ROMs, so the backup's stale
  # categories would persist and the app gets EACCES on its own data. Captured
  # BEFORE the wipe; /data/user and /data/user_de share the same per-app categories.
  LIVECTX="$(exec_ns ls -Zd "/data/user/$U/$PKG" 2>/dev/null | cut -d' ' -f1)"

  # restore each data item + remap ownership/context
  prog 55 extracting "$PKG"
  n="$("$JQ" '.items | length' "$M")"; i=0
  while [ "$i" -lt "${n:-0}" ]; do
    typ="$("$JQ" -r ".items[$i].type" "$M")"
    want_item "$typ" || { i=$((i+1)); continue; }   # selective restore
    arc="$("$JQ" -r ".items[$i].archive" "$M")"
    ctx="$("$JQ" -r ".items[$i].root_context // empty" "$M")"
    case "$typ" in
      data)     parent="/data/user/$U";                 target="/data/user/$U/$PKG" ;;
      data_de)  parent="/data/user_de/$U";            target="/data/user_de/$U/$PKG" ;;
      external) parent="/data/media/$U/Android/data"; target="/data/media/$U/Android/data/$PKG" ;;
      obb)      parent="/data/media/$U/Android/obb";  target="/data/media/$U/Android/obb/$PKG" ;;
      media)    parent="/data/media/$U/Android/media";target="/data/media/$U/Android/media/$PKG" ;;
      profiles) parent="/data/misc/profiles"; target="/data/misc/profiles" ;;   # 2 members (ref+cur); never wiped as a whole
      *) i=$((i+1)); continue ;;
    esac
    mkdir -p "$parent"
    af="$REF/$arc"
    [ -s "$af" ] || { i=$((i+1)); continue; }
    # integrity FIRST: verify the archive against the manifest sha BEFORE the
    # destructive wipe, so a corrupt/truncated archive never costs the live data.
    want="$("$JQ" -r ".items[$i].sha256 // empty" "$M")"
    if [ -n "$want" ]; then
      got="$(sha256sum "$af" 2>/dev/null | cut -d' ' -f1)"
      [ "$want" = "$got" ] || { audit "restore sha mismatch $arc"; finish false ERR_VERIFY; return; }
    fi
    # anti-traversal: reject a tampered archive BEFORE the destructive wipe, so a
    # crafted member can never escape into the filesystem and no live data is lost.
    _renc=none; echo "$arc" | grep -q '\.age$' && _renc=age
    archive_safe "$af" "$_renc" || { audit "restore unsafe archive $arc"; finish false ERR_UNSAFE_ARCHIVE; return; }
    # faithful restore: reproduce the backed-up state exactly (wipe then extract),
    # so files created after the backup do not linger. Extraction is checked; a
    # failure after the wipe is reported (never a silent success).
    # gate the passphrase BEFORE the destructive wipe, so a missing PW never loses live data
    _rage=no; echo "$arc" | grep -q '\.age$' && _rage=yes
    [ "$_rage" = yes ] && [ -z "$PW" ] && { finish false ERR_CRYPTO_PASS; return; }
    [ "$typ" = profiles ] || exec_ns rm -rf "$target" 2>/dev/null   # profiles target is the shared dir; extract overwrites just its members
    if [ "$_rage" = yes ]; then
      dec_age "$af" | { case "$arc" in
          *.tar.gz*) "$GZIP" -dc ;; *.tar.lz4*) "$ZSTD" -dq --format=lz4 -c ;;
          *.tar.zst*) "$ZSTD" -dqc ;; *) cat ;; esac; } | exec_ns "$TAR" $TARX -x -C "$parent" 2>/dev/null
    else
      decomp "$af" | exec_ns "$TAR" $TARX -x -C "$parent" 2>/dev/null
    fi
    [ $? -eq 0 ] || { audit "restore extract failed $arc"; finish false ERR_RESTORE; return; }
    # Portability (universal restore): app-data ownership and SELinux context are
    # re-derived from the TARGET, never copied from the source. chown to the freshly
    # installed app's LIVE uid/gid (differs per device/user), and restorecon to re-derive
    # the context from this device's policy; the stored context carries the source's
    # per-install seinfo categories, which are wrong on another device/user and would stop
    # the app reading its own data. (The stored root context $ctx is kept in the manifest
    # for reference/audit only, not applied.)
    case "$typ" in
      profiles)
        # ref/<pkg> is system(1000):<app shared gid>; cur/<u>/<pkg> is the app uid. The
        # context (user_profile_data_file) carries no per-install category, so restorecon
        # re-derives it portably. ART ignores a profile it cannot trust, so this is safe.
        if [ "$LIVEU" != 0 ]; then
          _sgid=$(( LIVEU - U * 100000 + 40000 ))   # app shared gid (50000 + appid)
          exec_ns chown -R "1000:$_sgid" "/data/misc/profiles/ref/$PKG" 2>/dev/null
          exec_ns chown -R "$LIVEU:$LIVEU" "/data/misc/profiles/cur/$U/$PKG" 2>/dev/null
        fi
        exec_ns restorecon -R "/data/misc/profiles/ref/$PKG" "/data/misc/profiles/cur/$U/$PKG" 2>/dev/null ;;
      *) remap_restored "$typ" "$target" ;;
    esac
    i=$((i+1))
  done

  # restore runtime permissions / appops / Doze / listener+accessibility grants / enabled
  # flag: shared helper so Full, Snapshot and Mirror restore identically.
  # install-source attribution is applied at install time via install-create -i (see
  # installer_flag); pm set-installer is rejected for uid 0, so nothing to do here.
  prog 90 framework "$PKG"
  fwstate_apply "$M"
  # deep install-source spoof (OPT-IN per-op): also forge initiatingPackageName +
  # packageSource in packages.xml so the app looks fully Play-installed. Reboot required.
  if want_item apk && [ "$(jget "$ARGS" '.deep_spoof')" = true ]; then
    DSP="$(cfg .spoof_installer_pkg)"; { [ -z "$DSP" ] || [ "$DSP" = null ]; } && DSP=com.android.vending
    deep_spoof_installer "$PKG" "$DSP" || true
  fi
  want_item apk && verify_install_source   # record/verify the live install source post-install
  # ssaid: OPT-IN only (.ssaid arg). Rewrites the device ANDROID_ID file; applies
  # after the next reboot (the settings provider caches it). Edit is validated by a
  # decode round-trip before the live file is overwritten; any failure leaves it untouched.
  SS="$("$JQ" -r '.permissions.ssaid // empty' "$M" 2>/dev/null)"
  # A single restore passes .ssaid=true (whole op); a batch restore passes .ssaid_pkgs, the apps
  # the user ticked for SSAID, so the device ID is applied per-app, not broadly.
  _want_ssaid=false
  [ "$(jget "$ARGS" '.ssaid')" = true ] && _want_ssaid=true
  [ "$_want_ssaid" = true ] || { jget "$ARGS" '.ssaid_pkgs[]?' 2>/dev/null | grep -qxF "$PKG" && _want_ssaid=true; }
  if [ "$_want_ssaid" = true ]; then
    case "$SS" in ''|null|*[!0-9a-fA-F]*) : ;; *) ssaid_restore "$PKG" "$U" "$SS" ;; esac
  elif [ -n "$SS" ] && [ "$SS" != null ]; then
    audit "ssaid present in backup but not opted in $PKG"
  fi
  # per-app network policy: OPT-IN only (.netpolicy). Applied live via NetworkPolicyManager
  # for the new uid, falling back to rewriting /data/system/netpolicy.xml. ROM-specific.
  NP="$("$JQ" -r '.permissions.netpolicy // empty' "$M" 2>/dev/null)"
  if [ "$(jget "$ARGS" '.netpolicy')" = true ]; then
    case "$NP" in ''|null|0|*[!0-9]*) : ;; *) netpolicy_restore "$PKG" "$U" "$NP" ;; esac
  elif [ -n "$NP" ] && [ "$NP" != null ] && [ "$NP" != 0 ]; then
    audit "netpolicy present in backup but not opted in $PKG"
  fi
  prog 97 framework "$PKG"
  audit "restore done $PKG"; notify restore_done "$PKG"
  finish true ERR_NONE
}

# Import a backup from another app (Neo-Backup / DataBackup) and restore it through our pipeline.
do_import() {
  FROM="$(jget "$ARGS" '.from')"; REF="$(jget "$ARGS" '.ref')"; U="$(jget "$ARGS" '.user // 0')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac
  case "$FROM" in neo) do_import_neo ;; databackup) do_import_databackup ;; *) finish false ERR_IMPORT_FROM ;; esac
}

# DataBackup (XayahSuSuSu) layout: <ref=apps/<pkg>/user_N>/ with apk.tar.zst (./base.apk,
# ./split_*.apk), user.tar.zst (data, entries <pkg>/...), user_de.tar.zst, data.tar.zst
# (external), obb/media.tar.zst, and package_restore_config.json. No encryption.
do_import_databackup() {
  PKG="$(basename "$(dirname "$REF")")"
  [ -d "$REF" ] || { finish false ERR_NO_BACKUP; return; }
  valid_pkg "$PKG" || { finish false ERR_NO_PACKAGE; return; }
  prog 5 fetching "$PKG"; audit "import-db start $PKG"; notify restore_start "$PKG"
  freeze "$PKG"
  prog 30 installing "$PKG"
  if [ -f "$REF/apk.tar.zst" ]; then
    archive_safe "$REF/apk.tar.zst" none || { audit "import-db unsafe apk archive $PKG"; finish false ERR_UNSAFE_ARCHIVE; return; }
    _stage_new || { finish false ERR_RESTORE; return; }; TMP="$STAGE_NEW"   # /data/local/tmp: pm (system_server) cannot read /data/adb under strict SELinux
    "$ZSTD" -dqc "$REF/apk.tar.zst" | exec_ns "$TAR" $NAN -x -C "$TMP" 2>/dev/null
    verifier_off
    SESSION="$(fw pm install-create $(pm_install_flags) $(installer_flag "") --user "$U" 2>/dev/null | sed -n 's/.*\[\([0-9]*\)\].*/\1/p')"
    if [ -n "$SESSION" ]; then
      for apk in "$TMP"/*.apk; do [ -e "$apk" ] || continue
        fw pm install-write "$SESSION" "$(basename "$apk" .apk)" "$apk" >/dev/null 2>&1; done
      exec_ns restorecon -R "$TMP" 2>/dev/null
      fw pm install-commit "$SESSION" >/dev/null 2>&1
    fi
    _stage_free "$TMP"
  fi
  install_ok import-db || return
  wait_datadir "/data/user/$U/$PKG"
  LIVEU="$(stat -c %u "/data/user/$U/$PKG" 2>/dev/null || echo 0)"; LIVEG="$(stat -c %g "/data/user/$U/$PKG" 2>/dev/null || echo 0)"
  LIVECTX="$(exec_ns ls -Zd "/data/user/$U/$PKG" 2>/dev/null | cut -d' ' -f1)"
  prog 60 extracting "$PKG"
  db_item() { # <archive> <parent> <target> <type>
    f="$REF/$1"; [ -f "$f" ] || return 0
    archive_safe "$f" none || { audit "import-db unsafe archive $1 $PKG"; finish false ERR_UNSAFE_ARCHIVE; return 1; }
    exec_ns rm -rf "$3" 2>/dev/null                   # faithful: wipe then extract (migration)
    mkdir -p "$2"; decomp "$f" | exec_ns "$TAR" $TARX -x -C "$2" 2>/dev/null
    [ $? -eq 0 ] || { audit "import-db extract failed $1 $PKG"; finish false ERR_RESTORE; return 1; }
    remap_restored "$4" "$3"
  }
  db_item user.tar.zst    "/data/user/$U"                 "/data/user/$U/$PKG"              data     || return
  db_item user_de.tar.zst "/data/user_de/$U"            "/data/user_de/$U/$PKG"        data_de  || return
  db_item data.tar.zst    "/data/media/$U/Android/data" "/data/media/$U/Android/data/$PKG" external || return
  db_item obb.tar.zst     "/data/media/$U/Android/obb"  "/data/media/$U/Android/obb/$PKG"  obb      || return
  db_item media.tar.zst   "/data/media/$U/Android/media" "/data/media/$U/Android/media/$PKG" media    || return
  # runtime permissions + appops from package_restore_config.json
  prog 90 framework "$PKG"
  CFG="$REF/package_restore_config.json"
  if [ -f "$CFG" ]; then
    # recursive descent so it works regardless of where DataBackup nests the array
    "$JQ" -r '[.. | objects | select(.isGranted==true and (.name!=null))] | .[].name' "$CFG" 2>/dev/null | while IFS= read -r perm; do
      [ -n "$perm" ] && fw pm grant --user "$U" "$PKG" "$perm" 2>/dev/null
    done
    # appops: mode int (0 allow,1 ignore,2 deny,3 default) -> name; op may be a name or code
    fw cmd appops reset --user "$U" "$PKG" 2>/dev/null
    "$JQ" -r '[.. | objects | select(.op!=null and .mode!=null)] | .[] | "\(.op)\t\(.mode)"' "$CFG" 2>/dev/null | while IFS="$(printf '\t')" read -r op mode; do
      case "$mode" in 0) m=allow ;; 1) m=ignore ;; 2) m=deny ;; 3) m=default ;; *) continue ;; esac
      [ -n "$op" ] && fw cmd appops set --user "$U" "$PKG" "$op" "$m" 2>/dev/null
    done
  fi
  prog 97 framework "$PKG"; audit "import-db done $PKG"; notify restore_done "$PKG"
  finish true ERR_NONE
}

# Neo-Backup layout: <ref>.properties (JSON) + <ref>/ (data folder with base.apk/split_*.apk
# and <item>.tar.<zst|gz> where item = data|device_protected_files|external_files|obb_files|media_files).
do_import_neo() {
  PROP="$REF.properties"; [ -f "$PROP" ] || { finish false ERR_NO_MANIFEST; return; }
  PKG="$("$JQ" -r '.packageName' "$PROP")"
  valid_pkg "$PKG" || { finish false ERR_NO_PACKAGE; return; }
  # The real encryption signal is the per-file .enc suffix, NOT metadata cipherType/iv:
  # recent Neo writes cipherType/iv even when a given backup's archives are left plain.
  ENC=no; ls "$REF"/*.enc >/dev/null 2>&1 && ENC=yes
  COMP="$("$JQ" -r '.compressionType // "zst"' "$PROP")"
  prog 5 fetching "$PKG"; audit "import-neo start $PKG"; notify restore_start "$PKG"
  # Neo AES-256-GCM (PBKDF2-HmacSHA256 iter 2020). Decryption is a real Java Cipher,
  # done by the dex helper (openssl enc has no proper GCM). Password via env (not argv).
  if [ "$ENC" = yes ]; then
    PASS="$(jget "$ARGS" '.password')"; [ "$PASS" = null ] && PASS=""
    SALT="$(jget "$ARGS" '.salt')"; { [ -z "$SALT" ] || [ "$SALT" = null ]; } && SALT="oandbackupx"
    IV="$("$JQ" -c '.iv' "$PROP" 2>/dev/null)"
    { [ -n "$PASS" ] && [ -f "$MODDIR/etc/vdbackup_helper.dex" ] && [ -n "$IV" ]; } \
      || { finish false ERR_IMPORT_ENCRYPTED; return; }
  fi
  # decrypt a Neo .enc archive to stdout-equivalent temp (plaintext = compressed tar)
  neo_decrypt_to() { # <enc-file> <out-file>  -> 0 on success
    VDB_NEO_PASS="$PASS" LD_LIBRARY_PATH= app_process -Djava.class.path="$MODDIR/etc/vdbackup_helper.dex" \
      /system/bin ru.vd171.vdbackup.Helper neo-decrypt "$1" "$2" - "$SALT" "$IV" 2>/dev/null \
      | grep -q '"ok":true'
  }
  freeze "$PKG"
  # install APKs if the backup carries them (data-only Neo backups have none)
  prog 30 installing "$PKG"
  _stage_new || { finish false ERR_RESTORE; return; }; APKTMP="$STAGE_NEW"   # /data/local/tmp: pm (system_server) cannot read /data/adb under strict SELinux
  if ls "$REF"/base*.apk "$REF"/base*.apk.enc >/dev/null 2>&1; then
    verifier_off
    SESSION="$(fw pm install-create $(pm_install_flags) $(installer_flag "") --user "$U" 2>/dev/null | sed -n 's/.*\[\([0-9]*\)\].*/\1/p')"
    if [ -n "$SESSION" ]; then
      mkdir -p "$APKTMP"
      for apk in "$REF"/base*.apk "$REF"/split_*.apk "$REF"/base*.apk.enc "$REF"/split_*.apk.enc; do
        [ -e "$apk" ] || continue
        src="$apk"
        case "$apk" in
          *.enc) [ "$ENC" = yes ] || continue
                 src="$APKTMP/$(basename "${apk%.enc}")"; neo_decrypt_to "$apk" "$src" || { rm -f "$src"; continue; } ;;
        esac
        fw pm install-write "$SESSION" "$(basename "${src%.apk}")" "$src" >/dev/null 2>&1
      done
      exec_ns restorecon -R "$APKTMP" 2>/dev/null
      fw pm install-commit "$SESSION" >/dev/null 2>&1
    fi
  fi
  _stage_free "$APKTMP"
  install_ok import-neo || return
  wait_datadir "/data/user/$U/$PKG"
  LIVEU="$(stat -c %u "/data/user/$U/$PKG" 2>/dev/null || echo 0)"; LIVEG="$(stat -c %g "/data/user/$U/$PKG" 2>/dev/null || echo 0)"
  LIVECTX="$(exec_ns ls -Zd "/data/user/$U/$PKG" 2>/dev/null | cut -d' ' -f1)"
  prog 60 extracting "$PKG"
  neo_item() { # <neo-archive-base> <dest-data-dir> <type>
    for ext in "tar.$COMP" tar.zst tar.gz tar; do
      f="$REF/$1.$ext"; src="$f"
      if [ -f "$f.enc" ]; then                       # encrypted archive: decrypt via dex
        src="$STATE/staging/neo.$OPID.$1"; neo_decrypt_to "$f.enc" "$src" || { rm -f "$src"; continue; }
      elif [ -f "$f" ]; then :                        # plain archive
      else continue; fi
      # anti-traversal: reject a tampered archive BEFORE the wipe (decrypted temp has
      # no suffix, so decompress by $ext, not by filename).
      if ! { case "$ext" in *.zst) "$ZSTD" -dqc "$src" ;; *.gz) "$GZIP" -dc "$src" ;; *) cat "$src" ;; esac; } \
           | exec_ns "$TAR" -t 2>/dev/null | scan_members; then
        [ "$src" != "$f" ] && rm -f "$src"
        audit "import-neo unsafe archive $1 $PKG"; finish false ERR_UNSAFE_ARCHIVE; return 1; fi
      exec_ns rm -rf "$2" 2>/dev/null                 # faithful: wipe then extract (migration)
      mkdir -p "$2"                                    # Neo archives are ./-relative (dir contents)
      { case "$ext" in *.zst) "$ZSTD" -dqc "$src" ;; *.gz) "$GZIP" -dc "$src" ;; *) cat "$src" ;; esac; } \
        | exec_ns "$TAR" $TARX -x -C "$2" 2>/dev/null
      _erc=$?
      [ "$src" != "$f" ] && rm -f "$src"
      [ "$_erc" -eq 0 ] || { audit "import-neo extract failed $1 $PKG"; finish false ERR_RESTORE; return 1; }
      remap_restored "$3" "$2"
      return 0
    done
  }
  neo_item data                   "/data/user/$U/$PKG"                   data     || return
  neo_item device_protected_files "/data/user_de/$U/$PKG"             data_de  || return
  neo_item external_files         "/data/media/$U/Android/data/$PKG"  external || return
  neo_item obb_files              "/data/media/$U/Android/obb/$PKG"   obb      || return
  neo_item media_files            "/data/media/$U/Android/media/$PKG" media    || return
  # runtime permissions from Neo's properties (array of permission name strings)
  prog 90 framework "$PKG"
  "$JQ" -r '(.permissions // [])[]' "$PROP" 2>/dev/null | while IFS= read -r perm; do
    perm="$(printf '%s' "$perm" | tr -d ' ')"
    case "$perm" in android.permission.*|*.permission.*) fw pm grant --user "$U" "$PKG" "$perm" 2>/dev/null ;; esac
  done
  prog 97 framework "$PKG"; audit "import-neo done $PKG"; notify restore_done "$PKG"
  finish true ERR_NONE
}

# ----------------------------------------------------------------------
# Special (system-wide) backups: messages (SMS/MMS), contacts + call log, Wi-Fi,
# Bluetooth. Raw mode archives the owning data/misc paths faithfully (SELinux/xattr
# via $TARC). Restore is same-device/same-ROM faithful. A portable content:// export
# sidecar is produced separately by the dex helper. Restore is reboot-required and
# gated behind heavy UI friction (it overwrites live system state).
special_candidates() {   # <category>; echoes every path the category owns, one per line
  case "$1" in
    messages)  set -- "/data/user/${U:-0}/com.android.providers.telephony" "/data/user_de/${U:-0}/com.android.providers.telephony" ;;
    rcs)       set -- "/data/user/${U:-0}/com.google.android.apps.messaging" "/data/user_de/${U:-0}/com.google.android.apps.messaging" ;;   # RCS lives in Google Messages' own data (bugle_db), not the telephony provider
    contacts)  set -- "/data/user/${U:-0}/com.android.providers.contacts"  "/data/user_de/${U:-0}/com.android.providers.contacts" ;;
    wifi)      set -- /data/misc/wifi /data/misc/apexdata/com.android.wifi ;;          # device-level, not per-user
    bluetooth) set -- /data/misc/bluedroid /data/misc/bluetooth "/data/user/${U:-0}/com.android.bluetooth" ;;
    calendar)  set -- "/data/user/${U:-0}/com.android.providers.calendar" "/data/user_de/${U:-0}/com.android.providers.calendar" ;;
    wallpaper) set -- "/data/system/users/${U:-0}/wallpaper" "/data/system/users/${U:-0}/wallpaper_lock" "/data/system/users/${U:-0}/wallpaper_info.xml" ;;
    *) return 1 ;;
  esac
  printf '%s\n' "$@"
}
special_paths() {   # <category>; echoes each existing owned path, one per line
  special_candidates "$1" | while IFS= read -r _p; do [ -e "$_p" ] && printf '%s\n' "$_p"; done
}

# Portable export sidecar for special backups: read the provider SQLite dbs with the
# bundled sqlite3 (-json, robust against commas/newlines in message bodies, unlike the
# `content` CLI, and no ActivityThread which hangs on A16) and write openable JSON next
# to the raw archives. Reads a COPY of each db so the live one is never locked. The raw
# archive stays the source of truth; this is the cross-device/openable layer.
special_export() {   # <category> <dest-dir>
  _cat="$1"; _ed="$2"
  command -v "$SQLITE" >/dev/null 2>&1 || { audit "portable export: no sqlite3"; return 0; }
  _stg="$STATE/staging/sqx.$OPID"; mkdir -p "$_stg"
  _copy() { exec_ns cp "$1" "$_stg/" 2>/dev/null; }   # copy db (rollback-journal mode: .db alone is consistent)
  _jexport() {  # <db> <sql> <outfile>
    [ -f "$1" ] || return 0
    "$SQLITE" -readonly -json "$1" "$2" > "$3" 2>/dev/null || { "$SQLITE" -json "$1" "$2" > "$3" 2>/dev/null; }
    [ -s "$3" ] || { rm -f "$3"; return 0; }
    # sidecars hold plaintext message bodies/contacts: encrypt them too when the
    # backup is encrypted, so the portable copy never leaks what the archive protects.
    # If encryption fails, DROP the plaintext (never leak) rather than leave it behind.
    if use_special_age; then
      if enc_age "$3.age" < "$3"; then rm -f "$3"
      else rm -f "$3" "$3.age"; audit "portable sidecar encryption failed, dropped ${3##*/}"; fi
    fi
  }
  case "$_cat" in
    messages)
      _db=/data/data/com.android.providers.telephony/databases/mmssms.db
      exec_ns test -f "$_db" && { _copy "$_db"; _jexport "$_stg/mmssms.db" \
        "SELECT _id,thread_id,address,person,date,date_sent,protocol,read,status,type,subject,body,service_center FROM sms ORDER BY date;" \
        "$_ed/sms.json"; } ;;
    rcs)
      # Google Messages (Bugle): bugle_db holds RCS + the app's SMS/MMS, told apart by message_protocol.
      # WAL mode -> copy the -wal/-shm too so recent messages are included. Timestamps are Bugle epoch
      # (microseconds). Body text lives in `parts`, sender in `participants`.
      _db=/data/data/com.google.android.apps.messaging/databases/bugle_db
      exec_ns test -f "$_db" && { _copy "$_db"; _copy "$_db-wal"; _copy "$_db-shm"; _jexport "$_stg/bugle_db" \
        "SELECT m._id,m.conversation_id,m.message_protocol,CASE m.message_protocol WHEN 3 THEN 'RCS' WHEN 0 THEN 'SMS/MMS' ELSE 'other('||m.message_protocol||')' END AS kind,m.sent_timestamp,m.received_timestamp,m.read,(SELECT send_destination FROM participants WHERE _id=m.sender_id) AS sender,(SELECT group_concat(text,char(10)) FROM parts WHERE message_id=m._id AND text IS NOT NULL AND text<>'') AS text FROM messages m ORDER BY COALESCE(NULLIF(m.received_timestamp,0),m.sent_timestamp);" \
        "$_ed/rcs.json"; } ;;
    contacts)
      _cl=/data/data/com.android.providers.contacts/databases/calllog.db
      exec_ns test -f "$_cl" && { _copy "$_cl"; _jexport "$_stg/calllog.db" \
        "SELECT _id,number,date,duration,type,name,countryiso,geocoded_location FROM calls ORDER BY date;" \
        "$_ed/calls.json"; }
      _cc=/data/data/com.android.providers.contacts/databases/contacts2.db
      exec_ns test -f "$_cc" && { _copy "$_cc"; _jexport "$_stg/contacts2.db" \
        "SELECT rc._id AS contact_id, (SELECT d1.data1 FROM data d1 WHERE d1.raw_contact_id=rc._id AND d1.mimetype_id=(SELECT _id FROM mimetypes WHERE mimetype='vnd.android.cursor.item/name') LIMIT 1) AS name, (SELECT group_concat(d2.data1,';') FROM data d2 WHERE d2.raw_contact_id=rc._id AND d2.mimetype_id=(SELECT _id FROM mimetypes WHERE mimetype='vnd.android.cursor.item/phone_v2')) AS phones, (SELECT group_concat(d3.data1,';') FROM data d3 WHERE d3.raw_contact_id=rc._id AND d3.mimetype_id=(SELECT _id FROM mimetypes WHERE mimetype='vnd.android.cursor.item/email_v2')) AS emails FROM raw_contacts rc WHERE rc.deleted=0;" \
        "$_ed/contacts.json"; } ;;
    calendar)
      _cdb=/data/data/com.android.providers.calendar/databases/calendar.db
      exec_ns test -f "$_cdb" && { _copy "$_cdb"; _jexport "$_stg/calendar.db" \
        "SELECT _id,calendar_id,title,eventLocation,description,dtstart,dtend,eventTimezone,allDay,rrule,duration FROM Events ORDER BY dtstart;" \
        "$_ed/calendar.json"; } ;;
  esac
  exec_ns rm -rf "$_stg" 2>/dev/null
}

# Settings-based special categories (dns, system_settings) are NOT path-based: they
# are read and re-applied through the framework `settings` tool (an app_process
# wrapper, so clear LD_LIBRARY_PATH or the bundled Termux libs shadow ART's libs,
# same hazard as abx2xml). `settings put` is idempotent (overwrite), so a re-restore
# never duplicates anything. DEST/IFILE/use_special_age/emit_special_settings come
# from do_special_backup; REF from do_special_restore.
sget() { fw /system/bin/settings "$@"; }
# encrypt a settings sidecar in place when the backup is encrypted; drop the
# plaintext (never leak) if encryption fails. Mirrors special_export's _jexport.
enc_sidecar() {   # <plaintext-file>
  use_special_age || return 0
  if enc_age "$1.age" < "$1"; then rm -f "$1"
  else rm -f "$1" "$1.age"; audit "settings sidecar encryption failed ${1##*/}"; fi
}
special_dns_export() {   # private DNS (mode + specifier) -> dns.json, no raw archive
  _m="$(sget get global private_dns_mode 2>/dev/null)"; case "$_m" in null) _m="" ;; esac
  _s="$(sget get global private_dns_specifier 2>/dev/null)"; case "$_s" in null) _s="" ;; esac
  "$JQ" -n --arg mode "$_m" --arg specifier "$_s" '{mode:$mode,specifier:$specifier}' > "$DEST/dns.json" || return 0
  enc_sidecar "$DEST/dns.json"
  emit_special_settings dns '["dns.json"]'
}
special_sys_export() {   # full system/global/secure settings dump (opt-in, sensitive)
  _files='[]'
  for _ns in system global secure; do
    sget list "$_ns" > "$DEST/settings_$_ns.txt" 2>/dev/null
    if [ -s "$DEST/settings_$_ns.txt" ]; then
      enc_sidecar "$DEST/settings_$_ns.txt"
      _files="$(printf '%s' "$_files" | "$JQ" --arg f "settings_$_ns.txt" '. + [$f]')"
    else rm -f "$DEST/settings_$_ns.txt"; fi
  done
  emit_special_settings system_settings "$_files"
}
# read a settings sidecar (decrypting when the item is encrypted) to stdout
special_sidecar_cat() {   # <basename-without-age> <enc>
  if [ "$2" = age-scrypt ]; then dec_age "$REF/$1.age"
  else cat "$REF/$1" 2>/dev/null; fi
}
special_dns_restore() {   # <enc>; put mode+specifier back (idempotent), audit old->new
  _tmp="$STATE/staging/dns.$OPID.json"
  special_sidecar_cat dns.json "$1" > "$_tmp" 2>/dev/null
  [ -s "$_tmp" ] || { rm -f "$_tmp"; return 0; }
  _m="$("$JQ" -r '.mode // empty' "$_tmp" 2>/dev/null)"
  _s="$("$JQ" -r '.specifier // empty' "$_tmp" 2>/dev/null)"
  _om="$(sget get global private_dns_mode 2>/dev/null)"; _os="$(sget get global private_dns_specifier 2>/dev/null)"
  { [ -n "$_m" ] && [ "$_m" != null ]; } && sget put global private_dns_mode "$_m" 2>/dev/null
  { [ -n "$_s" ] && [ "$_s" != null ]; } && sget put global private_dns_specifier "$_s" 2>/dev/null
  audit "dns-restore mode=${_om}->${_m} specifier=${_os}->${_s}"
  rm -f "$_tmp"
}
special_sys_restore() {   # <enc>; re-apply each namespace line by line (idempotent put)
  for _ns in system global secure; do
    _tmp="$STATE/staging/set.$OPID.$_ns"
    special_sidecar_cat "settings_$_ns.txt" "$1" > "$_tmp" 2>/dev/null
    [ -s "$_tmp" ] || { rm -f "$_tmp"; continue; }
    while IFS= read -r _ln; do
      case "$_ln" in *=*) : ;; *) continue ;; esac
      _k="${_ln%%=*}"; _v="${_ln#*=}"; [ -n "$_k" ] || continue
      _ov="$(sget get "$_ns" "$_k" 2>/dev/null)"
      sget put "$_ns" "$_k" "$_v" 2>/dev/null
      audit "system_settings put $_ns $_k ${_ov}->${_v}"
    done < "$_tmp"
    rm -f "$_tmp"
  done
}

do_special_backup() {
  U="$(jget "$ARGS" '.user // 0')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac   # per-user providers (SMS/contacts/calendar/wallpaper); wifi/bluetooth are device-level
  CATS="$(jget "$ARGS" '.categories | join(" ")')"; { [ -z "$CATS" ] || [ "$CATS" = null ]; } && { finish false ERR_NO_CATEGORY; return; }
  COMP="$(jget "$ARGS" '.compression')"; { [ -z "$COMP" ] || [ "$COMP" = null ]; } && COMP="$(cfg .compression)"; [ -n "$COMP" ] || COMP="zstd:10"
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  PORTABLE="$(jget "$ARGS" '.portable')"   # also emit openable JSON sidecars (default on)
  # system_settings is opt-in + sensitive (it overwrites device settings on restore),
  # gated by an explicit .system_settings flag exactly like ssaid; default OFF.
  SYSSET="$(jget "$ARGS" '.system_settings')"
  use_special_age() { [ -n "$PW" ]; }
  if use_special_age && ! crypto_available; then finish false ERR_CRYPTO_UNAVAIL; return; fi
  prog 2 preparing "special"; audit "special-backup start $CATS"; notify backup_start "special"
  BK="$(backups_dir "$U")/.special"; TS="$(date -u +%Y%m%dT%H%M%SZ)"; DEST="$BK/$TS"
  media_own "$(backups_dir "$U")"; media_own "$BK"; mkdir -p "$DEST"
  IFILE="$DEST/.items.jsonl"; : > "$IFILE"
  emit_special() {  # <cat> <archive> <srcpath> <ctx> <sha>
    "$JQ" -n --arg category "$1" --arg archive "$2" --arg path "$3" --arg ctx "$4" --arg sha "$5" \
      --arg enc "$(use_special_age && echo age-scrypt || echo none)" --arg comp "$COMP" \
      '{category:$category,kind:"path",archive:$archive,source_path:$path,root_context:$ctx,sha256:$sha,encryption:$enc,compression:$comp}' >> "$IFILE"; }
  emit_special_settings() {  # <cat> <files-json-array>
    "$JQ" -n --arg category "$1" --argjson files "$2" \
      --arg enc "$(use_special_age && echo age-scrypt || echo none)" \
      '{category:$category,kind:"settings",files:$files,encryption:$enc}' >> "$IFILE"; }
  pct=10; nc=0; for _c in $CATS; do nc=$((nc+1)); done; [ "$nc" -gt 0 ] || nc=1
  done_c=0
  for cat in $CATS; do
    case "$cat" in
      dns)             special_dns_export ;;
      system_settings) if [ "$SYSSET" = true ]; then special_sys_export
                       else audit "special-backup skip system_settings (not opted in)"; fi ;;
      *)
        idx=0
        special_paths "$cat" | while IFS= read -r src; do
          [ -e "$src" ] || continue
          idx=$((idx+1))
          parent="$(dirname "$src")"; base="$(basename "$src")"
          ctx="$(ls -Zd "$src" 2>/dev/null | cut -d' ' -f1)"
          ext="$(comp_ext "$COMP")"; arc="$cat.$idx.$ext"; use_special_age && arc="$arc.age"
          # same completeness checks as archive_dir: a fatal tar exit (>1) via the .trc sentinel,
          # then the written archive must read back as a complete tar. A failure marks the whole
          # backup failed (.sfail; this loop is a subshell) instead of silently dropping the path.
          rm -f "$DEST/.trc"; _sok=true
          if use_special_age; then
            { exec_ns "$TAR" $TARC -C "$parent" -c "$base" 2>/dev/null || { _tc=$?; [ "$_tc" -gt 1 ] && echo "$_tc" > "$DEST/.trc"; }; } | comp "$COMP" | enc_age "$DEST/$arc" \
              && dec_age "$DEST/$arc" 2>/dev/null | { case "$COMP" in gzip) "$GZIP" -dc ;; lz4) "$ZSTD" -dq --format=lz4 -c ;; none) cat ;; *) "$ZSTD" -dqc ;; esac; } | exec_ns "$TAR" -t >/dev/null 2>&1 || _sok=false
          else
            { exec_ns "$TAR" $TARC -C "$parent" -c "$base" 2>/dev/null || { _tc=$?; [ "$_tc" -gt 1 ] && echo "$_tc" > "$DEST/.trc"; }; } | comp "$COMP" > "$DEST/$arc" \
              && decomp "$DEST/$arc" | exec_ns "$TAR" -t >/dev/null 2>&1 || _sok=false
          fi
          if [ "$_sok" != true ] || [ -f "$DEST/.trc" ]; then
            audit "special archive failed $cat:$src"; rm -f "$DEST/$arc" "$DEST/.trc"; : > "$DEST/.sfail"; continue
          fi
          sha="$(sha256sum "$DEST/$arc" 2>/dev/null | cut -d' ' -f1)"
          emit_special "$cat" "$arc" "$src" "$ctx" "$sha"
        done
        [ "$PORTABLE" != false ] && special_export "$cat" "$DEST" ;;
    esac
    # a selected category that produced nothing (no provider path on this device, or every
    # archive failed) is a failed backup, not an empty success.
    if [ "$cat" != system_settings ] || [ "$SYSSET" = true ]; then
      "$JQ" -e --arg c "$cat" 'select(.category == $c)' "$IFILE" >/dev/null 2>&1 \
        || { audit "special-backup: nothing backed up for $cat"; : > "$DEST/.sfail"; }
    fi
    done_c=$((done_c+1)); prog $(( 10 + done_c * 80 / nc )) archiving "$cat"
  done
  if [ -f "$DEST/.sfail" ]; then
    case "$DEST" in "$BK"/?*) rm -rf "$DEST" ;; esac
    finish false ERR_BACKUP; return
  fi
  prog 92 manifest "special"
  FP="$(getprop ro.build.fingerprint)"; SDK="$(getprop ro.build.version.sdk)"; SEL="$(getenforce 2>/dev/null | tr 'A-Z' 'a-z')"
  "$JQ" -n --arg producer "VDBackup $(sed -n 's/^version=//p' "$MODDIR/module.prop")" \
    --arg created "$(date -u +%Y-%m-%dT%H:%M:%SZ)" --argjson epoch "$(date +%s)" \
    --arg fp "$FP" --argjson sdk "${SDK:-0}" --arg abi "$abi" --arg sel "${SEL:-unknown}" \
    --arg cats "$CATS" --slurpfile items "$IFILE" \
    '{format_version:1, kind:"special", producer:$producer, created_at:$created, created_epoch:$epoch,
      device:{fingerprint:$fp, sdk:$sdk, abi:$abi, selinux:$sel},
      categories:($cats|split(" ")), items:$items}' > "$DEST/manifest.json"
  rm -f "$IFILE"
  sha256sum "$DEST/manifest.json" | cut -d' ' -f1 > "$DEST/manifest.json.sha256"
  media_own -R "$DEST"
  [ -s "$DEST/manifest.json" ] || { finish false ERR_BACKUP_INCOMPLETE; return; }
  # seal the metadata when encrypted, like the Full app backup, the list shows the categories
  # from the device-key stub; an attacker with the files reads neither manifest nor stub.
  if use_special_age; then
    seal_meta "$DEST" '{format_version, created_at, encrypted:true, kind, categories:(.categories // [])}' || { finish false ERR_META_ENC; return; }
    cp "$MODDIR/etc/RECOVERY.md" "$DEST/RECOVERY.md" 2>/dev/null; media_own -R "$DEST"
  fi
  audit "special-backup done $CATS -> $DEST"; notify backup_done "special"
  finish true ERR_NONE
}

do_special_restore() {
  REF="$(jget "$ARGS" '.ref')"
  case "$REF" in /data/media/*/VDBackup/.special/*) : ;; *) finish false ERR_BAD_REF; return ;; esac
  U="$(printf '%s' "$REF" | sed -n 's#^/data/media/\([0-9][0-9]*\)/VDBackup/.*#\1#p')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac   # restore to the user that owns this backup
  M="$REF/manifest.json"; [ -f "$M" ] || { finish false ERR_NO_BACKUP; return; }
  if [ -f "$M.sha256" ]; then   # manifest lives on user-writable /sdcard: reject a tampered one before trusting source_path for rm -rf (same check main/path restore do)
    want="$(cat "$M.sha256")"; got="$(sha256sum "$M" | cut -d' ' -f1)"
    [ "$want" = "$got" ] || { finish false ERR_MANIFEST_SHA; return; }
  fi
  [ "$(jget "$ARGS" '.confirm')" = true ] || { finish false ERR_CONFIRM; return; }   # heavy-friction gate
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  # encrypted-manifest -> decrypt the real manifest with the passphrase before reading its fields
  if [ -f "$REF/manifest.full.age" ]; then
    [ -n "$PW" ] || { finish false ERR_CRYPTO_PASS; return; }
    crypto_available || { finish false ERR_CRYPTO_UNAVAIL; return; }
    _pm="$STATE/staging/mani.$OPID"; reveal_mani "$REF" "$_pm"; _rr=$?
    [ "$_rr" = 1 ] && { finish false ERR_CRYPTO_PASS; return; }
    [ "$_rr" = 2 ] && { finish false ERR_MANIFEST_SHA; return; }
    M="$_pm"
  fi
  if "$JQ" -e '[.items[]?|select(.encryption=="age-scrypt")]|length>0' "$M" >/dev/null 2>&1 && [ -z "$PW" ]; then
    finish false ERR_CRYPTO_PASS; return; fi
  if "$JQ" -e '[.items[]?|select(.encryption=="age-scrypt")]|length>0' "$M" >/dev/null 2>&1 && ! crypto_available; then
    finish false ERR_CRYPTO_UNAVAIL; return; fi
  WANTC="$(jget "$ARGS" '.categories | join(" ")')"; [ "$WANTC" = null ] && WANTC=""
  want_cat() { [ -z "$WANTC" ] && return 0; case " $WANTC " in *" $1 "*) return 0 ;; *) return 1 ;; esac; }
  SYSSET="$(jget "$ARGS" '.system_settings')"
  prog 5 preparing "special"; audit "special-restore start $REF"; notify restore_start "special"
  # Raw (path-based) categories restore with REPLACE semantics: the provider dir is
  # wiped then re-extracted, so a re-restore never merges or duplicates rows. The
  # settings categories (dns/system_settings) re-apply with idempotent `settings put`.
  n="$("$JQ" '.items | length' "$M")"; i=0
  while [ "$i" -lt "${n:-0}" ]; do
    cat="$("$JQ" -r ".items[$i].category // empty" "$M")"
    kind="$("$JQ" -r ".items[$i].kind // \"path\"" "$M")"
    arc="$("$JQ" -r ".items[$i].archive // empty" "$M")"
    src="$("$JQ" -r ".items[$i].source_path // empty" "$M")"
    enc="$("$JQ" -r ".items[$i].encryption // \"none\"" "$M")"
    i=$((i+1))
    if [ "$kind" = settings ]; then
      want_cat "$cat" || continue
      prog $(( 10 + i * 80 / (n>0?n:1) )) applying "$cat"
      case "$cat" in
        dns)             special_dns_restore "$enc" ;;
        system_settings) if [ "$SYSSET" = true ]; then special_sys_restore "$enc"
                         else audit "special-restore skip system_settings (not opted in)"; fi ;;
      esac
      continue
    fi
    { [ -z "$arc" ] || [ -z "$src" ]; } && continue
    want_cat "$cat" || continue
    case "$src" in *..*) audit "special-restore skip traversal $src"; continue ;; /data/*) : ;; *) audit "special-restore skip unsafe path $src"; continue ;; esac
    # the manifest sits on /sdcard: only restore into a path this category owns
    special_candidates "$cat" | grep -qxF "$src" || { audit "special-restore skip foreign path $cat:$src"; continue; }
    parent="$(dirname "$src")"; base="$(basename "$src")"
    prog $(( 10 + i * 80 / (n>0?n:1) )) extracting "$cat"
    # integrity + anti-traversal BEFORE the destructive wipe (same order as restore())
    want="$("$JQ" -r ".items[$((i-1))].sha256 // empty" "$M")"
    if [ -n "$want" ]; then
      got="$(sha256sum "$REF/$arc" 2>/dev/null | cut -d' ' -f1)"
      [ "$want" = "$got" ] || { audit "special-restore sha mismatch $cat:$arc"; finish false ERR_VERIFY; return; }
    fi
    _senc=none; [ "$enc" = age-scrypt ] && _senc=age
    archive_safe "$REF/$arc" "$_senc" || { audit "special-restore unsafe archive $cat:$arc"; finish false ERR_UNSAFE_ARCHIVE; return; }
    exec_ns rm -rf "$src" 2>/dev/null
    mkdir -p "$parent"
    # the encrypted archive must be decompressed from the dec_age STREAM (stdin): `decomp "$arc"`
    # reads a bare relative name from cwd (nonexistent) and ignores the pipe, extracting nothing
    # after the wipe. Decompress by $arc's suffix off stdin (same inline codec as path/adb restore).
    if [ "$enc" = age-scrypt ]; then dec_age "$REF/$arc" | { case "$arc" in
        *.tar.gz*) "$GZIP" -dc ;; *.tar.lz4*) "$ZSTD" -dq --format=lz4 -c ;;
        *.tar.zst*) "$ZSTD" -dqc ;; *) cat ;; esac; } | exec_ns "$TAR" $TARX -x -C "$parent" 2>/dev/null
    else decomp "$REF/$arc" | exec_ns "$TAR" $TARX -x -C "$parent" 2>/dev/null; fi
    [ $? -eq 0 ] || { audit "special-restore extract failed $cat:$arc"; finish false ERR_RESTORE; return; }
    exec_ns restorecon -R "$src" 2>/dev/null
  done
  prog 97 framework "special"; audit "special-restore done $REF (reboot required)"; notify restore_done "special"
  finish true ERR_NONE
}

# on-demand fetch of the large cloud binaries (rclone + restic) for the lite edition.
# Downloads the per-ABI addon named in etc/cloud_addons.json, verifies it against the
# sha256 baked into the module (mandatory, the binary runs as root), then extracts it
# into $CLOUD. Nothing else is ever downloaded; the full editions ship these embedded.
do_cloud_fetch() {
  prog 2 preparing "cloud"
  [ -f "$CLOUD_MANIFEST" ] || { finish false ERR_NO_CLOUD; return; }
  url="$("$JQ" -r --arg a "$BINABI" '.[$a].url // empty' "$CLOUD_MANIFEST" 2>/dev/null)"
  sha="$("$JQ" -r --arg a "$BINABI" '.[$a].sha256 // empty' "$CLOUD_MANIFEST" 2>/dev/null)"
  case "$url" in https://*) : ;; *) audit "cloud-fetch: bad url"; finish false ERR_FETCH; return ;; esac
  case "$sha" in [0-9a-f][0-9a-f]*) : ;; *) audit "cloud-fetch: no sha256"; finish false ERR_FETCH; return ;; esac
  [ -x "$CURL" ] || [ "$CURL" = curl ] || { finish false ERR_FETCH; return; }
  _total="$("$JQ" -r --arg a "$BINABI" '.[$a].size // 0' "$CLOUD_MANIFEST" 2>/dev/null)"
  case "$_total" in ''|*[!0-9]*) _total=0 ;; esac
  mkdir -p "$STATE/staging" "$CLOUD"
  _tmp="$STATE/staging/cloud-$BINABI.tar.zst"; rm -f "$_tmp"
  prog 10 downloading "cloud"
  # download in the background and drive the progress bar off bytes-so-far vs the known
  # total, so the UI shows real download progress (mapped into the 10-80% band).
  "$CURL" -fsSL --retry 2 -o "$_tmp" "$url" 2>/dev/null & _cpid=$!
  while kill -0 "$_cpid" 2>/dev/null; do
    if [ "$_total" -gt 0 ] && [ -f "$_tmp" ]; then
      _sz="$(stat -c%s "$_tmp" 2>/dev/null || echo 0)"
      # jq (64-bit) not mksh $(( )): a lite cloud addon is ~60 MB and 70*_sz overflows 32-bit
      _pct="$("$JQ" -n "(10 + 70 * ${_sz:-0} / $_total)|floor" 2>/dev/null)"
      case "$_pct" in ''|*[!0-9]*) _pct=10 ;; *) [ "$_pct" -gt 80 ] && _pct=80 ;; esac
      prog "$_pct" downloading "cloud"
    fi
    sleep 1
  done
  wait "$_cpid" 2>/dev/null || { audit "cloud-fetch: download failed"; rm -f "$_tmp"; finish false ERR_FETCH; return; }
  [ -s "$_tmp" ] || { audit "cloud-fetch: empty download"; rm -f "$_tmp"; finish false ERR_FETCH; return; }
  prog 80 verifying "cloud"
  _got="$(sha256sum "$_tmp" 2>/dev/null | cut -d' ' -f1)"
  [ "$_got" = "$sha" ] || { audit "cloud-fetch: sha256 mismatch want=$sha got=$_got"; rm -f "$_tmp"; finish false ERR_FETCH_VERIFY; return; }
  prog 90 installing "cloud"
  "$ZSTD" -dc "$_tmp" 2>/dev/null | "$TAR" -x -C "$CLOUD" -f - 2>/dev/null \
    || { audit "cloud-fetch: extract failed"; rm -f "$_tmp"; finish false ERR_FETCH; return; }
  chmod 0755 "$CLOUD/rclone" "$CLOUD/restic" 2>/dev/null
  rm -f "$_tmp"
  if [ -x "$CLOUD/rclone" ] && [ -x "$CLOUD/restic" ]; then audit "cloud-fetch ok ($BINABI)"; finish true ERR_NONE
  else audit "cloud-fetch: missing binary after extract"; finish false ERR_FETCH; fi
}

# ----------------------------------------------------------------------
# Standalone folder/file backup (not per-app): tar.zst any absolute path under
# shared storage or /data into .paths/<sanitized>_<ts>/ with its own manifest, and
# ship it to the resolved destination via the same transfer path as a full backup.
do_path_backup() {
  U="$(jget "$ARGS" '.user // 0')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac
  SRCP="$(jget "$ARGS" '.path')"
  case "$SRCP" in ''|null) finish false ERR_BAD_PATH; return ;; /*) : ;; *) finish false ERR_BAD_PATH; return ;; esac
  case "$SRCP" in *..*) finish false ERR_BAD_PATH; return ;; esac   # never allow traversal in the source
  # shared storage, or any /data path (root can read all); reject anything else.
  case "$SRCP" in /storage/emulated/*|/data/media/*|/sdcard/*|/data/*) : ;; *) finish false ERR_BAD_PATH; return ;; esac
  exec_ns test -e "$SRCP" || { finish false ERR_NO_PATH; return; }
  COMP="$(jget "$ARGS" '.compression')"; { [ -z "$COMP" ] || [ "$COMP" = null ]; } && COMP="$(cfg .compression)"; [ -n "$COMP" ] || COMP="zstd:10"
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  ENCDATA="$(jget "$ARGS" '.encrypt_data')"; [ "$ENCDATA" = null ] && ENCDATA="$(cfg .encrypt_data)"
  if [ "$ENCDATA" = true ] && [ -z "$PW" ]; then finish false ERR_CRYPTO_PASS; return; fi
  if [ "$ENCDATA" = true ] && ! crypto_available; then finish false ERR_CRYPTO_UNAVAIL; return; fi
  use_data_age() { [ "$ENCDATA" = true ] && [ -n "$PW" ]; }
  resolve_dest
  # Telegram stores one archive per app backup and telegram-pull restores only those, so a
  # folder backup there could never come back: refuse it up front, before any work.
  [ "$DTYPE" = telegram ] && { finish false ERR_TG_KIND; return; }
  transport_guard full || return
  prog 2 preparing "path"; audit "path-backup start $SRCP"; notify backup_start "path"
  SAFE="$(printf '%s' "$SRCP" | sed -e 's#^/##' -e 's#[^A-Za-z0-9._-]#_#g')"; [ -n "$SAFE" ] || SAFE=path
  BACKUPS="$(backups_dir "$U")"; BK="$BACKUPS/.paths"; TS="$(date -u +%Y%m%dT%H%M%SZ)"; DEST="$BK/${SAFE}_${TS}"
  media_own "$BACKUPS"; media_own "$BK"; mkdir -p "$DEST"
  parent="$(dirname "$SRCP")"; base="$(basename "$SRCP")"
  ctx="$(ls -Zd "$SRCP" 2>/dev/null | cut -d' ' -f1)"
  uid="$(stat -c %u "$SRCP" 2>/dev/null || echo 0)"; gid="$(stat -c %g "$SRCP" 2>/dev/null || echo 0)"
  ext="$(comp_ext "$COMP")"; enc=none; arc="data.$ext"
  prog 20 archiving "path"
  if use_data_age; then enc=age; arc="$arc.age"
    exec_ns "$TAR" $TARC -C "$parent" -c "$base" 2>/dev/null | comp "$COMP" | enc_age "$DEST/$arc" \
      || { audit "path-backup archive failed $SRCP"; finish false ERR_BACKUP_TAR; return; }
  else
    exec_ns "$TAR" $TARC -C "$parent" -c "$base" 2>/dev/null | comp "$COMP" > "$DEST/$arc" \
      || { audit "path-backup archive failed $SRCP"; finish false ERR_BACKUP_TAR; return; }
  fi
  # completeness check: the written archive reads back as a full tar (catches truncation)
  if [ "$enc" = age ]; then
    dec_age "$DEST/$arc" | { case "$COMP" in gzip) "$GZIP" -dc ;; lz4) "$ZSTD" -dq --format=lz4 -c ;; none) cat ;; *) "$ZSTD" -dqc ;; esac; } | exec_ns "$TAR" -t >/dev/null 2>&1 \
      || { audit "path-backup incomplete $SRCP"; finish false ERR_BACKUP_INCOMPLETE; return; }
  else
    decomp "$DEST/$arc" | exec_ns "$TAR" -t >/dev/null 2>&1 \
      || { audit "path-backup incomplete $SRCP"; finish false ERR_BACKUP_INCOMPLETE; return; }
  fi
  sha="$(sha256sum "$DEST/$arc" 2>/dev/null | cut -d' ' -f1)"
  prog 90 manifest "path"
  FP="$(getprop ro.build.fingerprint)"; SDK="$(getprop ro.build.version.sdk)"; SEL="$(getenforce 2>/dev/null | tr 'A-Z' 'a-z')"
  "$JQ" -n --arg producer "VDBackup $(sed -n 's/^version=//p' "$MODDIR/module.prop")" \
    --arg created "$(date -u +%Y-%m-%dT%H:%M:%SZ)" --argjson epoch "$(date +%s)" \
    --arg fp "$FP" --argjson sdk "${SDK:-0}" --arg abi "$abi" --arg sel "${SEL:-unknown}" \
    --arg src "$SRCP" --arg archive "$arc" --arg comp "$COMP" --arg enc "$enc" \
    --arg ctx "${ctx:-}" --argjson uid "${uid:-0}" --argjson gid "${gid:-0}" --argjson user "$U" --arg sha "$sha" \
    '{format_version:1, kind:"path", producer:$producer, created_at:$created, created_epoch:$epoch,
      device:{fingerprint:$fp, sdk:$sdk, abi:$abi, selinux:$sel}, user_id:$user,
      source:$src, archive:$archive, compression:$comp, encryption:$enc,
      root_context:$ctx, owner_uid:$uid, owner_gid:$gid, sha256:$sha}' > "$DEST/manifest.json"
  sha256sum "$DEST/manifest.json" | cut -d' ' -f1 > "$DEST/manifest.json.sha256"
  use_data_age && cp "$MODDIR/etc/RECOVERY.md" "$DEST/RECOVERY.md" 2>/dev/null
  media_own -R "$DEST"
  [ -s "$DEST/manifest.json" ] || { finish false ERR_BACKUP_INCOMPLETE; return; }
  # seal the metadata when encrypted. The listing shows the source from the device-key stub.
  if use_data_age; then
    seal_meta "$DEST" '{format_version, created_at, encrypted:true, kind, source:(.source // "")}' || { finish false ERR_META_ENC; return; }
    media_own -R "$DEST"
  fi
  # reuse the full-backup transfer path (namespaced under .paths/<sanitized>)
  PKG=".paths/$SAFE"; VC="$TS"
  prog 95 transfer "path"; transfer_full || return
  audit "path-backup done $SRCP -> $DEST"; notify backup_done "path"
  finish true ERR_NONE
}

# Restore a standalone path backup: verify, anti-traversal guard, wipe the original
# path and extract the archive back into place, restoring ownership/context.
# The restore target comes from a manifest on /sdcard and is wiped before extraction: refuse a
# whole user/storage root (or /data/<dir> itself) and the root manager's /data/adb.
path_restore_ok() {   # <abs path>; 0 = may be replaced
  _p="${1%/}"
  case "$_p" in
    /data/adb|/data/adb/*) return 1 ;;
    /data/user/*/*|/data/user_de/*/*|/data/media/*/*|/storage/emulated/*/*|/sdcard/?*) return 0 ;;
    /data/user/*|/data/user_de/*|/data/media/*|/storage/emulated/*) return 1 ;;
    /data/*/*) return 0 ;;
  esac
  return 1
}
do_path_restore() {
  REF="$(jget "$ARGS" '.ref')"
  case "$REF" in /data/media/*/VDBackup/.paths/*) : ;; *) finish false ERR_BAD_REF; return ;; esac
  case "$REF" in *..*) finish false ERR_BAD_REF; return ;; esac
  M="$REF/manifest.json"; [ -f "$M" ] || { finish false ERR_NO_BACKUP; return; }
  [ "$(jget "$ARGS" '.confirm')" = true ] || { finish false ERR_CONFIRM; return; }   # heavy-friction gate
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  if [ -f "$M.sha256" ]; then
    want="$(cat "$M.sha256")"; got="$(sha256sum "$M" | cut -d' ' -f1)"
    [ "$want" = "$got" ] || { finish false ERR_MANIFEST_SHA; return; }
  fi
  # encrypted-manifest -> decrypt the real manifest with the passphrase before reading its fields
  if [ -f "$REF/manifest.full.age" ]; then
    [ -n "$PW" ] || { finish false ERR_CRYPTO_PASS; return; }
    crypto_available || { finish false ERR_CRYPTO_UNAVAIL; return; }
    _pm="$STATE/staging/mani.$OPID"; reveal_mani "$REF" "$_pm"; _rr=$?
    [ "$_rr" = 1 ] && { finish false ERR_CRYPTO_PASS; return; }
    [ "$_rr" = 2 ] && { finish false ERR_MANIFEST_SHA; return; }
    M="$_pm"
  fi
  SRCP="$("$JQ" -r '.source // empty' "$M")"
  arc="$("$JQ" -r '.archive // empty' "$M")"
  enc="$("$JQ" -r '.encryption // "none"' "$M")"
  ctx="$("$JQ" -r '.root_context // empty' "$M")"
  uid="$("$JQ" -r '.owner_uid // 0' "$M")"; gid="$("$JQ" -r '.owner_gid // 0' "$M")"
  case "$SRCP" in /storage/emulated/*|/data/media/*|/sdcard/*|/data/*) : ;; *) finish false ERR_BAD_PATH; return ;; esac
  case "$SRCP" in *..*) finish false ERR_BAD_PATH; return ;; esac
  path_restore_ok "$SRCP" || { audit "path-restore refused $SRCP"; finish false ERR_BAD_PATH; return; }
  { [ -n "$arc" ] && [ "$arc" != null ]; } || { finish false ERR_NO_BACKUP; return; }
  if [ "$enc" = age ] && [ -z "$PW" ]; then finish false ERR_CRYPTO_PASS; return; fi
  if [ "$enc" = age ] && ! crypto_available; then finish false ERR_CRYPTO_UNAVAIL; return; fi
  prog 5 preparing "path"; audit "path-restore start $REF -> $SRCP"; notify restore_start "path"
  # anti-traversal: reject a tampered archive BEFORE the destructive wipe
  _renc=none; [ "$enc" = age ] && _renc=age
  archive_safe "$REF/$arc" "$_renc" || { audit "path-restore unsafe archive $arc"; finish false ERR_UNSAFE_ARCHIVE; return; }
  # integrity before the destructive restore
  want="$("$JQ" -r '.sha256 // empty' "$M")"
  if [ -n "$want" ] && [ "$want" != null ]; then
    got="$(sha256sum "$REF/$arc" 2>/dev/null | cut -d' ' -f1)"
    [ "$want" = "$got" ] || { audit "path-restore sha mismatch $arc"; finish false ERR_VERIFY; return; }
  fi
  parent="$(dirname "$SRCP")"; mkdir -p "$parent"
  prog 40 extracting "path"
  exec_ns rm -rf "$SRCP" 2>/dev/null
  if [ "$enc" = age ]; then
    dec_age "$REF/$arc" | { case "$arc" in
        *.tar.gz*) "$GZIP" -dc ;; *.tar.lz4*) "$ZSTD" -dq --format=lz4 -c ;;
        *.tar.zst*) "$ZSTD" -dqc ;; *) cat ;; esac; } | exec_ns "$TAR" $TARX -x -C "$parent" 2>/dev/null
  else
    decomp "$REF/$arc" | exec_ns "$TAR" $TARX -x -C "$parent" 2>/dev/null
  fi
  [ $? -eq 0 ] || { audit "path-restore extract failed $arc"; finish false ERR_RESTORE; return; }
  case "$uid" in ''|*[!0-9]*) uid=0 ;; esac; case "$gid" in ''|*[!0-9]*) gid=0 ;; esac
  [ "$uid" != 0 ] && exec_ns chown -hR "$uid:$gid" "$SRCP" 2>/dev/null
  if [ -n "$ctx" ] && [ "$ctx" != null ]; then exec_ns chcon -hR "$ctx" "$SRCP" 2>/dev/null || exec_ns restorecon -R "$SRCP" 2>/dev/null
  else exec_ns restorecon -R "$SRCP" 2>/dev/null; fi
  prog 97 finalizing "path"; audit "path-restore done $SRCP"; notify restore_done "path"
  finish true ERR_NONE
}

# Back up a selection of the /data/adb tree (total, or chosen sub-paths). Unlike do_path_backup
# this relies on tar's PER-FILE SELinux/xattr/owner preservation (TARC), a single blanket
# chcon -R on restore would flatten the heterogeneous contexts across modules and break root,
# so no root_context is stored; the contexts live inside the archive. A verbose file index is
# kept (also the completeness check) so a restore can be selective. Self-reference: the module's
# own in-progress staging, and the destination if it sits under /data/adb, are excluded, so a
# backup never contains itself or a prior backup. The user controls everything else.
do_adb_backup() {
  COMP="$(jget "$ARGS" '.compression')"; { [ -z "$COMP" ] || [ "$COMP" = null ]; } && COMP="$(cfg .compression)"; [ -n "$COMP" ] || COMP="zstd:10"
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  ENCDATA="$(jget "$ARGS" '.encrypt_data')"; [ "$ENCDATA" = null ] && ENCDATA="$(cfg .encrypt_data)"
  if [ "$ENCDATA" = true ] && [ -z "$PW" ]; then finish false ERR_CRYPTO_PASS; return; fi
  if [ "$ENCDATA" = true ] && ! crypto_available; then finish false ERR_CRYPTO_UNAVAIL; return; fi
  use_data_age() { [ "$ENCDATA" = true ] && [ -n "$PW" ]; }
  U=0   # /data/adb is system-wide, not per-user
  resolve_dest
  [ "$DTYPE" = telegram ] && { finish false ERR_TG_KIND; return; }   # app backups only (see do_path_backup)
  transport_guard full || return
  prog 2 preparing "adb"; audit "adb-backup start"; notify backup_start "adb"
  BACKUPS="$(backups_dir "$U")"; BK="$BACKUPS/.adb"; TS="$(date -u +%Y%m%dT%H%M%SZ)"; DEST="$BK/$TS"
  media_own "$BACKUPS"; media_own "$BK"; mkdir -p "$DEST"
  _st="$STATE/staging"; mkdir -p "$_st"; _lst="$_st/adb.$OPID.list"; _exl="$_st/adb.$OPID.excl"; : > "$_lst"; : > "$_exl"
  # include list: validated chosen relpaths (no leading / and no traversal, must exist), or "." total
  _hadpaths="$(printf '%s' "$ARGS" | "$JQ" -r '(.paths // []) | length' 2>/dev/null)"; case "$_hadpaths" in ''|*[!0-9]*) _hadpaths=0 ;; esac
  printf '%s\n' "$(printf '%s' "$ARGS" | "$JQ" -r '.paths[]? // empty' 2>/dev/null)" | while IFS= read -r _p; do
    [ -n "$_p" ] || continue; case "$_p" in /*|*..*|-*) continue ;; esac   # no abs/traversal, no leading - (tar -T option injection)
    exec_ns test -e "/data/adb/$_p" || continue
    printf '%s\n' "$_p" >> "$_lst"
  done
  # a NON-empty .paths that all got rejected must fail, not silently back up everything
  if [ -s "$_lst" ]; then _mode=selective
  elif [ "$_hadpaths" -gt 0 ]; then rm -f "$_lst" "$_exl"; audit "adb-backup: all selected paths invalid"; finish false ERR_BAD_PATH; return
  else printf '.\n' > "$_lst"; _mode=total; fi
  # self-reference excludes + user excludes (all relative to /data/adb)
  # self-reference + volatile module state: staging (in-progress archive), logs (stale pids/progress
  # that would confuse list-ops on restore), and the regenerable icon cache.
  printf 'vdbackup/staging\nvdbackup/logs\nvdbackup/iconcache\n' >> "$_exl"
  case "$DEST" in /data/adb/*) printf '%s\n' "${DEST#/data/adb/}" >> "$_exl" ;; esac
  printf '%s\n' "$(printf '%s' "$ARGS" | "$JQ" -r '.exclude[]? // empty' 2>/dev/null)" | while IFS= read -r _x; do
    [ -n "$_x" ] || continue; case "$_x" in /*|*..*) continue ;; esac; printf '%s\n' "$_x" >> "$_exl"
  done
  ext="$(comp_ext "$COMP")"; enc=none; arc="data.$ext"
  # pipefail is off + comp/enc is the pipe's last element, so tar's exit is masked. A sentinel file
  # captures a FATAL tar-creation exit (>1, e.g. an unreadable node) so a valid-but-short archive is
  # not reported as success (a benign exit 1 "file changed as we read it" is ignored). Pairs with the
  # readback-exit check below, which catches truncation.
  _trc="$_st/adb.$OPID.trc"; rm -f "$_trc"
  prog 20 archiving "adb"
  if use_data_age; then enc=age; arc="$arc.age"
    { exec_ns "$TAR" $TARC -C /data/adb --exclude-from="$_exl" -c -T "$_lst" 2>/dev/null || { _tc=$?; [ "$_tc" -gt 1 ] && echo "$_tc" > "$_trc"; }; } | comp "$COMP" | enc_age "$DEST/$arc" \
      || { audit "adb-backup archive failed"; rm -f "$_lst" "$_exl" "$_trc"; finish false ERR_BACKUP_TAR; return; }
  else
    { exec_ns "$TAR" $TARC -C /data/adb --exclude-from="$_exl" -c -T "$_lst" 2>/dev/null || { _tc=$?; [ "$_tc" -gt 1 ] && echo "$_tc" > "$_trc"; }; } | comp "$COMP" > "$DEST/$arc" \
      || { audit "adb-backup archive failed"; rm -f "$_lst" "$_exl" "$_trc"; finish false ERR_BACKUP_TAR; return; }
  fi
  [ -f "$_trc" ] && { audit "adb-backup: tar aborted (exit $(cat "$_trc" 2>/dev/null)), archive incomplete"; rm -f "$_lst" "$_exl" "$_trc"; finish false ERR_BACKUP_TAR; return; }
  prog 80 manifest "adb"
  # verbose index; this read-back doubles as the completeness check (a truncated archive fails tar)
  if [ "$enc" = age ]; then
    dec_age "$DEST/$arc" | { case "$COMP" in gzip) "$GZIP" -dc ;; lz4) "$ZSTD" -dq --format=lz4 -c ;; none) cat ;; *) "$ZSTD" -dqc ;; esac; } | exec_ns "$TAR" -tv > "$DEST/index.txt" 2>/dev/null; _irc=$?
  else decomp "$DEST/$arc" | exec_ns "$TAR" -tv > "$DEST/index.txt" 2>/dev/null; _irc=$?; fi
  # gate on the readback tar's exit (last in the pipe, so its status survives pipefail-off): a
  # truncated archive makes tar -tv fail, which a non-empty-index check alone would pass as success.
  { [ "$_irc" -eq 0 ] && [ -s "$DEST/index.txt" ]; } || { audit "adb-backup incomplete/index failed"; rm -f "$_lst" "$_exl"; finish false ERR_BACKUP_INCOMPLETE; return; }
  "$GZIP" -f "$DEST/index.txt" 2>/dev/null
  sha="$(sha256sum "$DEST/$arc" 2>/dev/null | cut -d' ' -f1)"
  _paths="$("$JQ" -R -s -c 'split("\n")|map(select(length>0))' < "$_lst")"
  FP="$(getprop ro.build.fingerprint)"; SDK="$(getprop ro.build.version.sdk)"; SEL="$(getenforce 2>/dev/null | tr 'A-Z' 'a-z')"
  "$JQ" -n --arg producer "VDBackup $(sed -n 's/^version=//p' "$MODDIR/module.prop")" \
    --arg created "$(date -u +%Y-%m-%dT%H:%M:%SZ)" --argjson epoch "$(date +%s)" \
    --arg fp "$FP" --argjson sdk "${SDK:-0}" --arg abi "$abi" --arg sel "${SEL:-unknown}" \
    --argjson paths "$_paths" --arg mode "$_mode" --arg archive "$arc" --arg comp "$COMP" --arg enc "$enc" --arg sha "$sha" \
    '{format_version:1, kind:"adb", producer:$producer, created_at:$created, created_epoch:$epoch,
      device:{fingerprint:$fp, sdk:$sdk, abi:$abi, selinux:$sel}, root:"/data/adb", mode:$mode,
      paths:$paths, archive:$archive, index:"index.txt.gz", compression:$comp, encryption:$enc, sha256:$sha}' > "$DEST/manifest.json"
  sha256sum "$DEST/manifest.json" | cut -d' ' -f1 > "$DEST/manifest.json.sha256"
  use_data_age && cp "$MODDIR/etc/RECOVERY.md" "$DEST/RECOVERY.md" 2>/dev/null
  media_own -R "$DEST"; rm -f "$_lst" "$_exl" "$_trc"
  [ -s "$DEST/manifest.json" ] || { finish false ERR_BACKUP_INCOMPLETE; return; }
  # seal the metadata AND the file index, the listing of every /data/adb path (modules, configs)
  # is the biggest leak; it must not sit in clear beside an encrypted archive.
  if use_data_age; then
    seal_index "$DEST" index.txt.gz || { finish false ERR_META_ENC; return; }
    seal_meta "$DEST" '{format_version, created_at, encrypted:true, kind, mode:(.mode // ""), paths:(.paths // [])}' || { finish false ERR_META_ENC; return; }
    media_own -R "$DEST"
  fi
  PKG=".adb/$TS"; VC="$TS"
  prog 95 transfer "adb"; transfer_full || return
  audit "adb-backup done -> $DEST ($_mode)"; notify backup_done "adb"
  finish true ERR_NONE
}

# Restore files from an /data/adb backup, total, or only chosen sub-paths. Extracts OVER the
# live tree: it NEVER wipes /data/adb (a blanket rm would delete the running root environment),
# relying on tar's per-file SELinux/xattr/owner restoration (TARX) instead of a blanket chcon.
# The user picks total or a subset; we confirm + audit, never silently overwrite.
do_adb_restore() {
  REF="$(jget "$ARGS" '.ref')"
  case "$REF" in /data/media/*/VDBackup/.adb/*) : ;; *) finish false ERR_BAD_REF; return ;; esac
  case "$REF" in *..*) finish false ERR_BAD_REF; return ;; esac
  M="$REF/manifest.json"; [ -f "$M" ] || { finish false ERR_NO_BACKUP; return; }
  [ "$(jget "$ARGS" '.confirm')" = true ] || { finish false ERR_CONFIRM; return; }   # heavy-friction gate
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  if [ -f "$M.sha256" ]; then
    want="$(cat "$M.sha256")"; got="$(sha256sum "$M" | cut -d' ' -f1)"
    [ "$want" = "$got" ] || { finish false ERR_MANIFEST_SHA; return; }
  fi
  # encrypted-manifest -> decrypt the real manifest with the passphrase before reading its fields
  if [ -f "$REF/manifest.full.age" ]; then
    [ -n "$PW" ] || { finish false ERR_CRYPTO_PASS; return; }
    crypto_available || { finish false ERR_CRYPTO_UNAVAIL; return; }
    _pm="$STATE/staging/mani.$OPID"; reveal_mani "$REF" "$_pm"; _rr=$?
    [ "$_rr" = 1 ] && { finish false ERR_CRYPTO_PASS; return; }
    [ "$_rr" = 2 ] && { finish false ERR_MANIFEST_SHA; return; }
    M="$_pm"
  fi
  arc="$("$JQ" -r '.archive // empty' "$M")"; enc="$("$JQ" -r '.encryption // "none"' "$M")"
  { [ -n "$arc" ] && [ "$arc" != null ]; } || { finish false ERR_NO_BACKUP; return; }
  if [ "$enc" = age ] && [ -z "$PW" ]; then finish false ERR_CRYPTO_PASS; return; fi
  if [ "$enc" = age ] && ! crypto_available; then finish false ERR_CRYPTO_UNAVAIL; return; fi
  prog 5 preparing "adb"; audit "adb-restore start $REF"; notify restore_start "adb"
  # a wrong passphrase otherwise surfaces late as ERR_RESTORE (empty decrypt -> empty extract); probe
  # once here so the user gets a clear ERR_CRYPTO_PASS. One scrypt KDF, cheap next to a real restore.
  if [ "$enc" = age ] && [ "$(dec_age "$REF/$arc" 2>/dev/null | head -c 1 | wc -c)" -lt 1 ]; then
    audit "adb-restore: wrong passphrase"; finish false ERR_CRYPTO_PASS; return; fi
  _renc=none; [ "$enc" = age ] && _renc=age
  archive_safe "$REF/$arc" "$_renc" || { audit "adb-restore unsafe archive"; finish false ERR_UNSAFE_ARCHIVE; return; }   # anti-traversal BEFORE writing
  want="$("$JQ" -r '.sha256 // empty' "$M")"
  if [ -n "$want" ] && [ "$want" != null ]; then
    got="$(sha256sum "$REF/$arc" 2>/dev/null | cut -d' ' -f1)"
    [ "$want" = "$got" ] || { audit "adb-restore sha mismatch"; finish false ERR_VERIFY; return; }
  fi
  _st="$STATE/staging"; mkdir -p "$_st"; _sel="$_st/adbr.$OPID.list"; : > "$_sel"
  _hadpaths="$(printf '%s' "$ARGS" | "$JQ" -r '(.paths // []) | length' 2>/dev/null)"; case "$_hadpaths" in ''|*[!0-9]*) _hadpaths=0 ;; esac
  printf '%s\n' "$(printf '%s' "$ARGS" | "$JQ" -r '.paths[]? // empty' 2>/dev/null)" | while IFS= read -r _p; do
    [ -n "$_p" ] || continue; case "$_p" in /*|*..*|-*) continue ;; esac; printf '%s\n' "$_p" >> "$_sel"
  done
  # a NON-empty .paths that all got rejected must NOT fall through to a FULL restore over the live tree
  if [ ! -s "$_sel" ] && [ "$_hadpaths" -gt 0 ]; then rm -f "$_sel"; audit "adb-restore: all selected paths invalid"; finish false ERR_BAD_PATH; return; fi
  _decode() { if [ "$enc" = age ]; then dec_age "$REF/$arc" | { case "$arc" in *.tar.gz*) "$GZIP" -dc ;; *.tar.lz4*) "$ZSTD" -dq --format=lz4 -c ;; *.tar.zst*) "$ZSTD" -dqc ;; *) cat ;; esac; }; else decomp "$REF/$arc"; fi; }
  # SAFETY 2nd factor: /data/adb is the live root environment and this restore overwrites it in place,
  # which can brick root if the backup is bad or old. Before writing a single file, snapshot the CURRENT
  # state of exactly the paths this restore will overwrite (full SELinux/xattr fidelity via $TARC) to a
  # rollback archive OUTSIDE /data/adb, so the op is reversible; if the snapshot cannot be taken, ABORT
  # rather than overwrite unrecoverably. Rollback snapshots are never auto-removed (ssaid-backup doctrine).
  _rbdir="${REF%/.adb/*}/.adb_rollback"; mkdir -p "$_rbdir" 2>/dev/null
  _rb="$_rbdir/${OPID}.tar.zst"; _rbl="$_st/adbrb.$OPID"; _rbx="$_st/adbrbx.$OPID"; : > "$_rbl"; : > "$_rbx"
  if [ -s "$_sel" ]; then cp "$_sel" "$_rbl"
  else _decode | exec_ns "$TAR" -tf - 2>/dev/null | sed -e 's#^\./##' -e 's#/.*##' | sort -u | grep -v '^$' > "$_rbl"; fi
  while IFS= read -r _rp; do case "$_rp" in ''|/*|*..*) continue ;; esac; [ -e "/data/adb/$_rp" ] && printf '%s\n' "$_rp" >> "$_rbx"; done < "$_rbl"
  if [ -s "$_rbx" ]; then
    exec_ns "$TAR" $TARC -C /data/adb -c -T "$_rbx" 2>/dev/null | "$ZSTD" -q -T0 -c > "$_rb" 2>/dev/null
    [ -s "$_rb" ] || { rm -f "$_rb" "$_rbl" "$_rbx"; audit "adb-restore: rollback snapshot FAILED - aborting before any overwrite"; finish false ERR_RESTORE; return; }
    audit "adb-restore: wrote rollback snapshot $_rb ($(grep -c . "$_rbx") live paths) before overwrite"
  fi
  rm -f "$_rbl" "$_rbx"
  prog 40 extracting "adb"
  if [ -s "$_sel" ]; then _decode | exec_ns "$TAR" $TARX -x -C /data/adb -T "$_sel" 2>/dev/null
  else _decode | exec_ns "$TAR" $TARX -x -C /data/adb 2>/dev/null; fi
  _rc=$?; rm -f "$_sel"
  [ "$_rc" -eq 0 ] || { audit "adb-restore extract failed"; finish false ERR_RESTORE; return; }
  prog 97 finalizing "adb"; audit "adb-restore done $REF"; notify restore_done "adb"
  finish true ERR_NONE
}

# --- batch backup / restore -------------------------------------------------------------
# One detached worker drives the WHOLE list, so closing the WebUI or the root manager never
# stops it. The WebUI used to chain per-app in JavaScript (trackOp.onDone -> next), which
# died with the webview and left a bulk backup half-done. Each app reuses the
# single-app backup()/restore() unchanged; finish() records the per-app result (IN_BATCH)
# instead of ending the op, and progx reports the app position (n of N).
#
# Each item runs in a WATCHDOG'd background subshell so one app that hangs, a VPN whose kill
# wedges the networking stack, a stuck mount, an unkillable archive, can never freeze the whole
# batch (separate from the disk-full cause). Past the per-app budget the subshell AND its
# whole process tree (tar/zstd/...) are killed and the app is recorded ERR_TIMEOUT, then the
# batch moves on. Budget via config .batch_app_timeout (default 1800s, generous for a big app);
# 0 disables the watchdog.
_killtree() {   # <pid>: kill a pid and every descendant, children first (/proc-walked; no awk/pgrep -P)
  for _ktp in /proc/[0-9]*; do
    [ -r "$_ktp/status" ] || continue
    [ "$(grep -E '^PPid:' "$_ktp/status" 2>/dev/null | cut -f2)" = "$1" ] && _killtree "${_ktp##*/}"
  done
  kill -9 "$1" 2>/dev/null
}
_run_item() {   # <fn> <rcf> <label>: run fn (backup|restore) in a background subshell; result -> rcf
  : > "$2"
  ( LAST_OK=false; LAST_CODE=ERR_UNKNOWN; "$1"; printf '%s %s' "$LAST_OK" "$LAST_CODE" > "$2" ) &
  _rip=$!; _rit=0
  while kill -0 "$_rip" 2>/dev/null; do
    [ "${_BTO:-0}" -gt 0 ] && [ "$_rit" -ge "$_BTO" ] && {
      audit "batch: $3 exceeded ${_BTO}s, killing its process tree and skipping"
      _killtree "$_rip"; printf 'false ERR_TIMEOUT' > "$2"; break; }
    sleep 5; _rit=$((_rit + 5))
  done
  wait "$_rip" 2>/dev/null
}
# Thermal governor: between batch items, cool the device down if the SoC is near its own
# critical trip, so a long unattended run cannot cook it (scheduled ops have a pre-flight gate,
# but nothing adapted mid-run and interactive runs had no thermal awareness at all). Reads only
# sysfs, no binder. Echoes "" (fine) | warm (>=90% of a zone's critical trip) | hot (>=100%);
# per-zone fallback critical = 85C, same zone-walk as the scheduler's sched_too_hot.
thermal_level() {
  _tl_worst=0
  for _tz in /sys/class/thermal/thermal_zone*/temp; do
    [ -r "$_tz" ] || continue
    _tzv="$(cat "$_tz" 2>/dev/null)"; case "$_tzv" in ''|*[!0-9]*) continue ;; esac
    # Ignore bogus sensors: a connector/USB NTC idles at a ~125C sentinel (not real heat), and
    # nothing below 60C is an overheat however low its own trip sits.
    { [ "$_tzv" -ge 120000 ] || [ "$_tzv" -lt 60000 ]; } && continue
    _tzc=85000; _tzd="${_tz%/temp}"
    for _tp in "$_tzd"/trip_point_*_type; do
      [ -r "$_tp" ] || continue
      case "$(cat "$_tp" 2>/dev/null)" in
        critical|hot)
          _tpv="$(cat "${_tp%_type}_temp" 2>/dev/null)"
          case "$_tpv" in ''|*[!0-9]*) ;; *) _tzc="$_tpv"; break ;; esac ;;
      esac
    done
    [ "$_tzc" -gt 0 ] || continue
    _tlr=$(( _tzv * 100 / _tzc )); [ "$_tlr" -gt "$_tl_worst" ] && _tl_worst="$_tlr"
  done
  if [ "$_tl_worst" -ge 100 ]; then echo hot
  elif [ "$_tl_worst" -ge 90 ]; then echo warm; fi
}
# Pace the batch by temperature: a short breather when warm, pause-until-cool when hot, capped
# at ~10min so a device that never cools (charging, hot ambient) still finishes. The pause emits
# a `cooling` progress so the UI shows an intentional wait, never a frozen bar (would look like
# a hang). Toggle cfg .thermal_throttle (default on); off/false/0 disables.
thermal_pace() {
  case "$(cfg .thermal_throttle)" in off|false|0) return 0 ;; esac
  _tpl="$(thermal_level)"; [ -n "$_tpl" ] || return 0
  [ "$_tpl" = warm ] && { sleep 5; return 0; }
  audit "thermal: HOT, pausing batch to cool before ${BATCH_CUR:-next}"
  _tpw=0
  while [ "$(thermal_level)" = hot ]; do
    [ "$_tpw" -ge 600 ] && { audit "thermal: still hot after ${_tpw}s, proceeding anyway"; break; }
    _tpct=0; [ "${BATCH_N:-0}" -gt 0 ] && _tpct=$(( ${BATCH_I:-0} * 100 / BATCH_N ))
    progx "$_tpct" cooling "${BATCH_CUR:-}" "" "" 0 0 ""
    sleep 20; _tpw=$(( _tpw + 20 ))
  done
}
# One retry is worth it for a transient resource/IO failure (a write truncated under memory
# pressure, a killed sha, a flaky remote); a deterministic refusal or a hang never clears.
_transient_code() {
  case "$1" in
    ERR_VERIFY|ERR_BACKUP|ERR_BACKUP_TAR|ERR_BACKUP_INCOMPLETE|ERR_BACKUP_APK|ERR_TRANSFER|ERR_WORKER_DIED|ERR_UNKNOWN) return 0 ;;
    *) return 1 ;;
  esac
}
# A refusal or not-applicable outcome is a SKIP, not a failure: the app was never going to be
# backed up (it is the root manager, or is not installed), so no retry or free space fixes it.
# ERR_NO_PACKAGE (a malformed package name) is deliberately NOT a skip: in a backup it is a bad
# entry and in a restore it means a corrupt/tampered manifest, both of which must surface as a
# failure rather than be silently counted as skipped.
_skip_code() {
  case "$1" in ERR_ROOT_MANAGER|ERR_PKG_NOT_FOUND) return 0 ;; *) return 1 ;; esac
}
# Read an item's result into _lok/_lcode. An EMPTY rc file means the subshell was killed before it
# could report (LMK / signal); that is ERR_WORKER_DIED, distinct from a non-empty "false
# ERR_UNKNOWN" (a real in-app gap), so no outcome is ever a blind ERR_UNKNOWN again.
_read_rc() {
  _lok=false; _lcode=""; read -r _lok _lcode < "$1" 2>/dev/null
  [ "$_lok" = true ] || _lok=false
  [ -n "$_lcode" ] || { [ -s "$1" ] && _lcode=ERR_UNKNOWN || _lcode=ERR_WORKER_DIED; }
}
batch_finish() {  # <ok_count> <total> <fail_count> <fails_json> <free_bytes> <failed_json>
  # `fails` names WHY apps failed (a {code:count} tally) so a partial result is never a blind
  # "something went wrong", e.g. {"ERR_NO_SPACE":24} says the destination filled.
  # `failed` names WHICH apps failed ([{pkg,code}]) so the UI can list them by name.
  # `free` is the bytes left on the backups filesystem, so the UI can say how much space remains.
  printf '{"opid":"%s","percent":100,"phase":"finished","done":true,"ok":%s,"code":"%s","n":%s,"of":%s,"skipped":%s,"fails":%s,"failed":%s,"free":%s}\n' \
    "$OPID" "$([ "$3" -eq 0 ] && echo true || echo false)" \
    "$([ "$3" -eq 0 ] && echo ERR_NONE || echo ERR_BATCH_PARTIAL)" "$1" "$2" "${7:-0}" "$4" "${6:-[]}" "$5" > "$PROG"; }
backup_batch() {
  _lst="$STATE/staging/batch.$OPID"; _rcf="$STATE/staging/batchrc.$OPID"; mkdir -p "$STATE/staging"
  jget "$ARGS" '.packages[]?' > "$_lst"
  BATCH_N="$(grep -c . "$_lst" 2>/dev/null)"; case "$BATCH_N" in ''|*[!0-9]*) BATCH_N=0 ;; esac
  [ "$BATCH_N" -gt 0 ] || { rm -f "$_lst"; finish false ERR_NO_PACKAGE; return; }
  audit "batch backup start: $BATCH_N apps"
  _base="$ARGS"; IN_BATCH=1; BATCH_I=0; _bok=0; _bfail=0; _bskip=0; _bcodes=""; _bff="$STATE/staging/batchfail.$OPID"; rm -f "$_bff"
  _bu="$(jget "$_base" '.user // 0')"; case "$_bu" in ''|*[!0-9]*) _bu=0 ;; esac
  _BTO="$(cfg .batch_app_timeout)"; case "$_BTO" in ''|null|*[!0-9]*) _BTO=1800 ;; esac
  # scheduled/auto batches carry .keep: prune each app to <keep> finished backups (helper.sh
  # prune) only after ITS backup succeeded, so a failed run never costs an older good backup.
  _bkeep="$(jget "$_base" '.keep // empty')"; case "$_bkeep" in *[!0-9]*) _bkeep="" ;; esac
  # Pre-run space check: a batch to LOCAL storage keeps every app's archive, so a big
  # run can fill the disk partway and end with a bare partial deep in. For a local destination,
  # sum the uncompressed app data (data + data_de, the always-present core footprint) up front;
  # if that alone already exceeds the destination's free space it cannot fit even before
  # compression, so stop here with a clear message instead of failing app-by-app. The message
  # points at streaming destinations and the toggle, since compression may still fit a borderline
  # case (the per-app guard still refuses apps that truly do not fit). Toggle .space_preflight
  # (default on). Skipped for streaming remotes (each app is sent out, one app's temp space only).
  resolve_dest
  if [ "$DTYPE" = local ] && [ "$(cfg .space_preflight)" != false ]; then
    _pfneed=0
    while IFS= read -r _pfp; do
      [ -n "$_pfp" ] || continue
      for _pfd in "/data/user/$_bu/$_pfp" "/data/user_de/$_bu/$_pfp"; do
        [ -d "$_pfd" ] && { _pfneed="$(nsum "$_pfneed" "$(du_bytes "$_pfd")")"; }
      done
    done < "$_lst"
    _pfdir="$DPATH"; [ -n "$_pfdir" ] || _pfdir="$(backups_dir "$_bu")"
    _pffree="$(fs_free "$_pfdir")"
    if ngt "$_pffree" 0 && ngt "$_pfneed" "$_pffree"; then
      rm -f "$_lst" "$_rcf"
      audit "space preflight abort: estimate=$_pfneed free=$_pffree at $_pfdir (batch of $BATCH_N)"
      printf '{"opid":"%s","percent":0,"phase":"finished","done":true,"ok":false,"code":"ERR_NO_SPACE","n":0,"of":%s,"fails":{},"failed":[],"free":%s,"need":%s}\n' \
        "$OPID" "$BATCH_N" "$_pffree" "$_pfneed" > "$PROG"
      return
    fi
  fi
  # read the list on FD 3: backup() (am/pm/app_process) must not consume the loop's stdin,
  # which would swallow the remaining packages and stop the batch after the first app.
  # Each app runs in a SUBSHELL so its fds / shell state are reclaimed per app (the batch
  # stays robust for ANY app count), and its result (ok + the failure code) comes back through
  # a tiny status file. The failure codes are tallied so the finished result NAMES why apps
  # failed instead of a blind partial.
  _ema=0; BATCH_ETA=""
  while IFS= read -r _p <&3; do
    [ -n "$_p" ] || continue
    BATCH_I=$((BATCH_I + 1)); BATCH_CUR="$_p"; _t0="$(date +%s)"
    ARGS="$("$JQ" -nc --argjson b "$_base" --arg p "$_p" '$b + {package:$p} | del(.packages)')"
    thermal_pace
    _run_item backup "$_rcf" "$_p"; _read_rc "$_rcf"
    if [ "$_lok" != true ] && _transient_code "$_lcode"; then
      audit "batch: $_p failed $_lcode, retrying once"
      _run_item backup "$_rcf" "$_p"; _read_rc "$_rcf"
    fi
    _batch_eta "$(( $(date +%s) - _t0 ))"
    if [ "$_lok" = true ]; then _bok=$((_bok + 1))
    elif _skip_code "$_lcode"; then _bskip=$((_bskip + 1))
    else _bfail=$((_bfail + 1)); _bcodes="$_bcodes $_lcode"; printf '%s %s\n' "$_p" "$_lcode" >> "$_bff"; fi
    [ "$_lok" = true ] && [ -n "$_bkeep" ] && "$MODDIR/scripts/helper.sh" prune \
      "$("$JQ" -nc --arg p "$_p" --argjson u "$_bu" --argjson k "$_bkeep" '{package:$p,user:$u,keep:$k}' | base64 | tr -d '\n')" >/dev/null 2>&1
  done 3< "$_lst"
  rm -f "$_lst" "$_rcf"; ARGS="$_base"; IN_BATCH=0
  _bfails="$(printf '%s\n' $_bcodes | "$JQ" -R -s -c 'split("\n")|map(select(length>0))|group_by(.)|map({key:.[0],value:length})|from_entries' 2>/dev/null)"
  case "$_bfails" in ''|null) _bfails='{}' ;; esac
  _bfailed="$("$JQ" -R -s -c 'split("\n")|map(select(length>0)|split(" ")|{pkg:.[0],code:.[1]})' "$_bff" 2>/dev/null)"
  case "$_bfailed" in ''|null) _bfailed='[]' ;; esac
  rm -f "$_bff"
  _bfree="$(fs_free "$(backups_dir "$_bu")" 2>/dev/null)"; case "$_bfree" in ''|*[!0-9]*) _bfree=0 ;; esac
  audit "batch backup done: $_bok ok, $_bfail failed, fails=$_bfails failed=$_bfailed free=$_bfree"
  batch_finish "$_bok" "$BATCH_N" "$_bfail" "$_bfails" "$_bfree" "$_bfailed" "$_bskip"; }
restore_batch() {
  _lst="$STATE/staging/batch.$OPID"; _rcf="$STATE/staging/batchrc.$OPID"; mkdir -p "$STATE/staging"
  jget "$ARGS" '.refs[]?' > "$_lst"
  BATCH_N="$(grep -c . "$_lst" 2>/dev/null)"; case "$BATCH_N" in ''|*[!0-9]*) BATCH_N=0 ;; esac
  [ "$BATCH_N" -gt 0 ] || { rm -f "$_lst"; finish false ERR_NO_REF; return; }
  audit "batch restore start: $BATCH_N backups"
  _base="$ARGS"; IN_BATCH=1; BATCH_I=0; _bok=0; _bfail=0; _bskip=0; _bcodes=""
  _bu="$(jget "$_base" '.user // 0')"; case "$_bu" in ''|*[!0-9]*) _bu=0 ;; esac
  _BTO="$(cfg .batch_app_timeout)"; case "$_BTO" in ''|null|*[!0-9]*) _BTO=1800 ;; esac
  # the verifier is switched off here, once, and put back by the parent: a subshell runs no
  # EXIT trap, so per-item verifier_off would save "0" as the old value and never restore it.
  verifier_off
  # each restore runs in a SUBSHELL (fds / shell state reclaimed per item) and reports back
  # through a status file; failure codes are tallied so a partial names why, as in backup.
  _ema=0; BATCH_ETA=""
  while IFS= read -r _r <&3; do
    [ -n "$_r" ] || continue
    BATCH_I=$((BATCH_I + 1)); BATCH_CUR="$_r"; _t0="$(date +%s)"
    ARGS="$("$JQ" -nc --argjson b "$_base" --arg r "$_r" '$b + {ref:$r} | del(.refs)')"
    thermal_pace
    _run_item restore "$_rcf" "$_r"; _read_rc "$_rcf"
    if [ "$_lok" != true ] && _transient_code "$_lcode"; then
      audit "batch: $_r failed $_lcode, retrying once"
      _run_item restore "$_rcf" "$_r"; _read_rc "$_rcf"
    fi
    _batch_eta "$(( $(date +%s) - _t0 ))"
    if [ "$_lok" = true ]; then _bok=$((_bok + 1))
    elif _skip_code "$_lcode"; then _bskip=$((_bskip + 1))
    else _bfail=$((_bfail + 1)); _bcodes="$_bcodes $_lcode"; fi
  done 3< "$_lst"
  rm -f "$_lst" "$_rcf"; ARGS="$_base"; IN_BATCH=0; verifier_restore
  _bfails="$(printf '%s\n' $_bcodes | "$JQ" -R -s -c 'split("\n")|map(select(length>0))|group_by(.)|map({key:.[0],value:length})|from_entries' 2>/dev/null)"
  case "$_bfails" in ''|null) _bfails='{}' ;; esac
  _bfree="$(fs_free "$(backups_dir "$_bu")" 2>/dev/null)"; case "$_bfree" in ''|*[!0-9]*) _bfree=0 ;; esac
  audit "batch restore done: $_bok ok, $_bfail failed, fails=$_bfails"
  batch_finish "$_bok" "$BATCH_N" "$_bfail" "$_bfails" "$_bfree" "[]" "$_bskip"; }

# --- portable config export / import ----------------------------------------------------
# Carry the module's own state (config + jobs + destinations + credentials + keys) to a new
# device. Encrypted with a passphrase because it holds credentials; the same portable age
# format as backups, so it also opens on a PC.
config_export() {
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  [ -n "$PW" ] || { finish false ERR_CRYPTO_PASS; return; }   # carries credentials
  crypto_available || { finish false ERR_CRYPTO_UNAVAIL; return; }  # the export is always encrypted
  secrets_init || { finish false ERR_LOCKED; return; }        # creds/keys live on CE storage
  prog 20 exporting ""
  _xdir="/data/media/0/VDBackup/.export"; exec_ns mkdir -p "$_xdir"
  media_own "/data/media/0/VDBackup"; media_own "$_xdir"
  _xout="$_xdir/vdbackup-config-$(date -u +%Y%m%dT%H%M%SZ).tar.zst.age"
  prog 50 exporting ""
  # config/jobs/dests come from the DE state tree; creds/keys/rclone.conf from CE secrets.
  _rc=""; [ -f "$SECRETS/rclone.conf" ] && _rc="rclone.conf"
  "$TAR" -c -C "$STATE" config.json jobs dests -C "$SECRETS" creds keys $_rc 2>/dev/null \
    | comp "zstd:19" | enc_age "$_xout" \
    || { audit "config export failed"; finish false ERR_TRANSFER; return; }
  exec_ns restorecon "$_xout" 2>/dev/null; media_own "$_xout"
  audit "config exported -> $_xout"
  printf '{"opid":"%s","percent":100,"phase":"finished","done":true,"ok":true,"code":"ERR_NONE","path":"%s"}\n' \
    "$OPID" "$(jstr "$_xout")" > "$PROG"
}
config_import() {
  PW="$(jget "$ARGS" '.password')"; [ "$PW" = null ] && PW=""
  IREF="$(jget "$ARGS" '.ref')"
  { [ -n "$IREF" ] && [ -f "$IREF" ]; } || { finish false ERR_NO_REF; return; }
  [ -n "$PW" ] || { finish false ERR_CRYPTO_PASS; return; }
  crypto_available || { finish false ERR_CRYPTO_UNAVAIL; return; }  # decrypt needs the same pty helper
  secrets_init || { finish false ERR_LOCKED; return; }        # creds/keys land on CE storage
  prog 30 importing ""
  _itmp="$STATE/staging/import.$OPID"; rm -rf "$_itmp"; mkdir -p "$_itmp"
  dec_age "$IREF" | "$ZSTD" -dc 2>/dev/null | "$TAR" -C "$_itmp" -x 2>/dev/null
  if [ ! -f "$_itmp/config.json" ]; then rm -rf "$_itmp"; audit "config import: bad archive or passphrase"; finish false ERR_CRYPTO_PASS; return; fi
  prog 70 importing ""
  # merge config (never blind-overwrite); jobs/dests go to the DE tree, creds/keys/rclone.conf
  # to CE secrets (an older export may still carry them under the archive root).
  "$JQ" -s '.[0] * .[1] | .format_version = (.format_version // 1)' "$STATE/config.json" "$_itmp/config.json" > "$STATE/config.json.new" 2>/dev/null \
    && mv "$STATE/config.json.new" "$STATE/config.json"
  for _id in jobs dests; do [ -d "$_itmp/$_id" ] && { mkdir -p "$STATE/$_id"; cp -a "$_itmp/$_id/." "$STATE/$_id/" 2>/dev/null; }; done
  for _id in creds keys; do [ -d "$_itmp/$_id" ] && { mkdir -p "$SECRETS/$_id"; cp -a "$_itmp/$_id/." "$SECRETS/$_id/" 2>/dev/null; }; done
  [ -f "$_itmp/rclone.conf" ] && cp -a "$_itmp/rclone.conf" "$SECRETS/rclone.conf" 2>/dev/null
  chmod 700 "$STATE/jobs" "$STATE/dests" "$SECRETS/creds" "$SECRETS/keys" 2>/dev/null
  chmod 600 "$STATE/config.json" 2>/dev/null
  for _f in "$SECRETS/creds"/* "$SECRETS/keys"/* "$SECRETS/rclone.conf"; do [ -f "$_f" ] && chmod 600 "$_f" 2>/dev/null; done
  rm -rf "$_itmp"
  audit "config imported from $IREF"
  finish true ERR_NONE
}

# Detached-engine survival: move this worker, and so every child it forks,
# out of the manager app's cgroup into the root cgroup, where root daemons run. Android's
# cached-app freezer (cgroup.freeze on /apps/uid_<app>) and the phantom-process killer act
# per app cgroup, so a worker left there is paused or killed when the WebUI/manager app is
# backgrounded or closed, the backup then stalls until it is reopened and never finishes
# unattended. Done here, before any heavy child is forked. Best-effort: a kernel that
# refuses the move leaves the worker where it was, no worse than before.
echo $$ > /sys/fs/cgroup/cgroup.procs 2>/dev/null || true

# mark the operation live immediately, before any (possibly slow) validation, so the
# UI never sits on a stale "starting" while the first guard/dumpsys runs.
do_telegram_pull() {   # download a backup from Telegram into local storage; it then restores via the normal flow
  MID="$(jget "$ARGS" '.message_id')"; case "$MID" in ''|*[!0-9-]*) finish false ERR_INVALID_REF; return ;; esac
  NAME="$(jget "$ARGS" '.name')"
  U="$(jget "$ARGS" '.user // 0')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac
  case "$NAME" in *__*.vdb.tar) : ;; *) finish false ERR_INVALID_REF; return ;; esac
  _rest="${NAME%.vdb.tar}"; PKG="${_rest%%__*}"; _tsvc="${_rest#*__}"
  valid_pkg "$PKG" || { finish false ERR_NO_PACKAGE; return; }
  case "$_tsvc" in ''|*/*|*..*|*' '*) finish false ERR_INVALID_REF; return ;; esac   # feeds a backups path
  net_guard || return
  [ -x "$TGBIN" ] || { finish false ERR_TG_BIN; return; }
  tg_authed || { finish false ERR_TG_AUTH; return; }
  BACKUPS="$(backups_dir "$U")"; _ddir="$BACKUPS/$PKG/$_tsvc"
  _dl="$STATE/staging/tgpull.$OPID"; rm -rf "$_dl"; mkdir -p "$_dl"
  prog 10 fetching "$PKG"; audit "telegram-pull start $PKG msg $MID"
  tg_ok "$(tg_cmd download --ref "$MID" --out "$_dl/$NAME" --opid "$OPID")" \
    || { rm -rf "$_dl"; audit "telegram-pull download failed $PKG"; finish false ERR_DOWNLOAD; return; }
  prog 75 extracting "$PKG"
  media_own "$BACKUPS"; media_own "$BACKUPS/$PKG"; rm -rf "$_ddir"; mkdir -p "$_ddir"
  exec_ns "$TAR" -C "$_ddir" -x -f "$_dl/$NAME" \
    || { rm -rf "$_dl" "$_ddir"; audit "telegram-pull extract failed $PKG"; finish false ERR_RESTORE; return; }
  rm -rf "$_dl"; media_own -R "$_ddir"
  prog 97 done "$PKG"; audit "telegram-pull done $PKG -> $_ddir"
  finish true ERR_NONE
}
do_rclone_pull() {   # download an rclone remote-only backup into local storage; it then restores via the normal flow
  _rref="$(jget "$ARGS" '.rref')"
  U="$(jget "$ARGS" '.user // 0')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac
  case "$_rref" in ''|/*|*..*) finish false ERR_INVALID_REF; return ;; esac
  PKG="${_rref%%/*}"; _tsvc="${_rref#*/}"
  valid_pkg "$PKG" || { finish false ERR_NO_PACKAGE; return; }
  case "$_tsvc" in ''|*/*|*' '*) finish false ERR_INVALID_REF; return ;; esac
  resolve_dest
  { [ "$DTYPE" = rclone ] && [ -n "$DREMOTE" ]; } || { finish false ERR_INVALID_REF; return; }
  net_guard || return
  need_cloud_bin rclone || return
  BACKUPS="$(backups_dir "$U")"; _ddir="$BACKUPS/$PKG/$_tsvc"
  prog 10 fetching "$PKG"; audit "rclone-pull start $PKG from $DESTID:$_rref"
  media_own "$BACKUPS"; media_own "$BACKUPS/$PKG"; rm -rf "$_ddir"; mkdir -p "$_ddir"
  rclone_live fetching 90 copy "$DREMOTE:$(remote_pfx)/$PKG/$_tsvc" "$_ddir" \
    || { rm -rf "$_ddir"; audit "rclone-pull download failed $PKG"; finish false ERR_DOWNLOAD; return; }
  [ -f "$_ddir/manifest.json" ] || { rm -rf "$_ddir"; audit "rclone-pull no manifest $PKG"; finish false ERR_NO_BACKUP; return; }
  media_own -R "$_ddir"
  prog 97 done "$PKG"; audit "rclone-pull done $PKG -> $_ddir"
  finish true ERR_NONE
}
do_gdrive_pull() {   # download a gdrive remote-only backup (its Drive folder) into local storage; then restores via the normal flow
  _rref="$(jget "$ARGS" '.rref')"; _gfolder="$(jget "$ARGS" '.folder')"
  U="$(jget "$ARGS" '.user // 0')"; case "$U" in ""|*[!0-9]*) U=0 ;; esac
  case "$_rref" in ''|/*|*..*) finish false ERR_INVALID_REF; return ;; esac
  PKG="${_rref%%/*}"; _tsvc="${_rref#*/}"
  valid_pkg "$PKG" || { finish false ERR_NO_PACKAGE; return; }
  case "$_tsvc" in ''|*/*|*' '*) finish false ERR_INVALID_REF; return ;; esac
  case "$_gfolder" in ''|*[!A-Za-z0-9_-]*) finish false ERR_INVALID_REF; return ;; esac   # Drive file-id charset
  resolve_dest
  [ "$DTYPE" = gdrive ] || { finish false ERR_INVALID_REF; return; }
  net_guard || return
  companion_ensure || { finish false ERR_COMPANION; return; }
  drive_ok "$(drive_cmd check)" || { finish false ERR_DRIVE_CONSENT; return; }
  prog 10 fetching "$PKG"; audit "gdrive-pull start $PKG from $DESTID:$_rref"
  _lf="$(drive_cmd list-folder -e id "$_gfolder")"
  drive_ok "$_lf" || { audit "gdrive-pull list failed $PKG: $(drive_err "$_lf")"; finish false ERR_DOWNLOAD; return; }
  _n="$(printf '%s' "$_lf" | "$JQ" -r '.data.files | length' 2>/dev/null)"; case "$_n" in ''|*[!0-9]*) _n=0 ;; esac
  [ "$_n" -gt 0 ] || { audit "gdrive-pull empty folder $PKG"; finish false ERR_NO_BACKUP; return; }
  BACKUPS="$(backups_dir "$U")"; _ddir="$BACKUPS/$PKG/$_tsvc"
  media_own "$BACKUPS"; media_own "$BACKUPS/$PKG"; rm -rf "$_ddir"; mkdir -p "$_ddir"
  _dl="$(companion_resdir)/dl.$OPID"; exec_ns rm -rf "$_dl"; exec_ns mkdir -p "$_dl"; companion_own "$_dl" 0700
  _k=0
  while [ "$_k" -lt "$_n" ]; do
    _fid="$(printf '%s' "$_lf" | "$JQ" -r ".data.files[$_k].id // empty" 2>/dev/null)"
    _fnm="$(printf '%s' "$_lf" | "$JQ" -r ".data.files[$_k].name // empty" 2>/dev/null)"
    _k=$((_k+1))
    case "$_fnm" in ''|*/*|*..*|.) continue ;; esac   # the file name feeds the local backup path
    case "$_fid" in ''|*[!A-Za-z0-9_-]*) continue ;; esac
    exec_ns rm -f "$_dl/$_fnm"
    _dd="$(drive_cmd download -e id "$_fid" -e dst "$_dl/$_fnm")"
    drive_ok "$_dd" \
      || { exec_ns rm -rf "$_dl"; rm -rf "$_ddir"; audit "gdrive-pull download failed $_fnm: $(drive_err "$_dd")"; finish false ERR_DOWNLOAD; return; }
    exec_ns cp "$_dl/$_fnm" "$_ddir/$_fnm" \
      || { exec_ns rm -rf "$_dl"; rm -rf "$_ddir"; audit "gdrive-pull stage failed $_fnm"; finish false ERR_DOWNLOAD; return; }
    exec_ns rm -f "$_dl/$_fnm"
  done
  exec_ns rm -rf "$_dl"
  [ -f "$_ddir/manifest.json" ] || { rm -rf "$_ddir"; audit "gdrive-pull no manifest $PKG"; finish false ERR_NO_BACKUP; return; }
  media_own -R "$_ddir"
  prog 97 done "$PKG"; audit "gdrive-pull done $PKG -> $_ddir"
  finish true ERR_NONE
}
# Set or clear an app's install source (packages.xml). Standalone, applies after reboot.
do_install_source() {
  _isp="$(jget "$ARGS" '.package')"
  _ismd="$(jget "$ARGS" '.mode')"; case "$_ismd" in clear|store) ;; *) _ismd=clear ;; esac
  _isin="$(jget "$ARGS" '.installer')"; { [ -z "$_isin" ] || [ "$_isin" = null ]; } && _isin=com.android.vending
  valid_pkg "$_isp" || { finish false ERR_BAD_PKG; return; }
  if install_source_set "$_isp" "$_ismd" "$_isin"; then finish true ERR_NONE; else finish false ERR_INSTALL_SOURCE; fi
}
case "$VERB" in backup|backup-batch|restore|restore-batch|import|special-backup|special-restore|cloud-fetch|path-backup|path-restore|config-export|config-import|telegram-pull|rclone-pull|gdrive-pull) prog 2 preparing "" ;; esac
case "$VERB" in
  backup)          backup ;;
  backup-batch)    backup_batch ;;
  restore)         restore ;;
  restore-batch)   restore_batch ;;
  config-export)   config_export ;;
  config-import)   config_import ;;
  import)          do_import ;;
  special-backup)  do_special_backup ;;
  special-restore) do_special_restore ;;
  cloud-fetch)     do_cloud_fetch ;;
  path-backup)     do_path_backup ;;
  path-restore)    do_path_restore ;;
  adb-backup)      do_adb_backup ;;
  adb-restore)     do_adb_restore ;;
  telegram-pull)   do_telegram_pull ;;
  rclone-pull)     do_rclone_pull ;;
  gdrive-pull)     do_gdrive_pull ;;
  install-source)  do_install_source ;;
  *)               finish false ERR_UNKNOWN_VERB ;;
esac
