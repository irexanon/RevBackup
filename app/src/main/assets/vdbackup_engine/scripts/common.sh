#!/system/bin/sh
# ======================================================================
#  VD BACKUP  ::  shared backend library (VD-Kit COMMON SSOT)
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
#  Vendored from VD-Kit (templates/scripts/common.sh); the region between the
#  markers is fleet-canonical (tooling/common-parity.sh enforces it byte-for-byte).
#  MODDIR must be set before sourcing; STATE + VDTOOL are the only lines outside
#  the region a module may change.
STATE=/data/adb/vdbackup
VDTOOL=vdbackup

# >>> VD-KIT COMMON SSOT >>>  (common-parity: byte-identical to templates/scripts/common.sh)
LOGS="$STATE/logs"
STAGING="$STATE/staging"
CONFIG="$STATE/config.json"
STAGEREG="$STATE/.staging"
_STAGE_ROOTS=""

# --- resolve ABI and bundled-binary PATH --------------------------------
abi="$(getprop ro.product.cpu.abi)"
case "$abi" in
  arm64-v8a)   BINABI=arm64-v8a   ;;
  armeabi-v7a) BINABI=armeabi-v7a ;;
  x86_64)      BINABI=x86_64      ;;
  x86)         BINABI=x86         ;;
  *)           BINABI=arm64-v8a   ;;
esac
BIN="$MODDIR/bin/$BINABI"
export PATH="$BIN:$PATH"
export LD_LIBRARY_PATH="$BIN/lib:${LD_LIBRARY_PATH:-}"
JQ="$BIN/jq"

mkdir -p "$LOGS" "$STAGING" 2>/dev/null

# pm/dumpsys are app_process based: run them with a CLEAN env, or the bundled Termux libs on
# LD_LIBRARY_PATH shadow ART's and binder marshalling fails on some ROMs. These wrappers shadow
# the bare calls; bundled binaries keep LD_LIBRARY_PATH via their full $BIN path.
pm()      { /system/bin/env -u LD_LIBRARY_PATH -u LD_PRELOAD PATH=/system/bin:/system_ext/bin:/vendor/bin:/product/bin /system/bin/pm "$@"; }
dumpsys() { /system/bin/env -u LD_LIBRARY_PATH -u LD_PRELOAD PATH=/system/bin:/system_ext/bin:/vendor/bin:/product/bin /system/bin/dumpsys "$@"; }
cmd()     { /system/bin/env -u LD_LIBRARY_PATH -u LD_PRELOAD PATH=/system/bin:/system_ext/bin:/vendor/bin:/product/bin /system/bin/cmd "$@"; }

# Every write-path shell enters init's mount namespace, matching the manager's own view.
# The `--` ends toybox nsenter's option parsing so the command after it is verbatim.
if command -v nsenter >/dev/null 2>&1; then exec_ns() { nsenter --mount=/proc/1/ns/mnt -- "$@"; }
else exec_ns() { "$@"; }; fi
fw() { exec_ns /system/bin/env -u LD_LIBRARY_PATH -u LD_PRELOAD PATH=/system/bin:/system_ext/bin:/vendor/bin:/product/bin "$@"; }

# --- JSON + logging helpers ---------------------------------------------
jstr() { printf '%s' "$1" | "$JQ" -Rsa . | sed -e 's/^"//' -e 's/"$//'; }
ok()   { if [ -n "$1" ]; then printf '{"ok":true,%s}\n' "$1"; else printf '{"ok":true}\n'; fi; }
err()  { printf '{"ok":false,"code":"%s","message":"%s"}\n' "$1" "$(jstr "$2")"; }
jget() { printf '%s' "$1" | "$JQ" -r "$2" 2>/dev/null; }
cfg()  { "$JQ" -r "$1 // empty" "$CONFIG" 2>/dev/null; }
valid_pkg() { case "$1" in ''|null|.*|*.|*..*|*[!A-Za-z0-9._]*) return 1 ;; *.*) return 0 ;; *) return 1 ;; esac; }
SMMOD=/data/adb/modules/vdsysmount
_sysmount_seed() {
  [ -f "$SMMOD/module.prop" ] && return 0
  mkdir -p "$SMMOD"
  printf 'id=vdsysmount\nname=System app mounts\nversion=v1.0\nversionCode=1\nauthor=VD\ndescription=Systemless system-app mounts. Never changes the real /system partition.\n' > "$SMMOD/module.prop"
}
_sysmount_meta() {
  mkdir -p "$SMMOD/.vdmeta/$1" 2>/dev/null
  printf 'by=%s\nts=%s\n' "$VDTOOL" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$SMMOD/.vdmeta/$1/$2" 2>/dev/null
}
_sysmount_prune_if_empty() {
  [ -d "$SMMOD" ] || return 0
  for _spd in "$SMMOD"/system/app/* "$SMMOD"/system/priv-app/*; do [ -d "$_spd" ] && return 0; done
  rm -rf "$SMMOD"; audit_line '"msg":"sysmount-prune removed vdsysmount"'; return 1
}
# Already mounted? echo "<by> <sub>" and return 0 if <pkg> has a .vdmeta marker (either sub), else 1.
# by = the tool that mounted it (vdinstaller or vdbackup); the collision guard warns before a re-mount.
_sysmount_collision() {   # <pkg>
  for _csub in app priv-app; do
    [ -f "$SMMOD/.vdmeta/$_csub/$1" ] || continue
    _cby="$(sed -n 's/^by=//p' "$SMMOD/.vdmeta/$_csub/$1" 2>/dev/null)"; [ -n "$_cby" ] || _cby=unknown
    printf '%s %s' "$_cby" "$_csub"; return 0
  done
  return 1
}
# Cross-tool mutex for the shared vdsysmount module (VDInstaller and VDBackup both mutate it). The lock dir
# lives OUTSIDE the mounted module so it never leaks into /system. A SIGKILLed holder cannot release it, so a
# lock older than 30s is stolen (a reboot can power the device off, so waiting for the boot-sweep is not acceptable).
SMLOCK=/data/adb/.vdsysmount.lock
_SM_HELD=0
_sysmount_lock() {
  _sl=0
  until mkdir "$SMLOCK" 2>/dev/null; do
    _slm="$(stat -c %Y "$SMLOCK" 2>/dev/null)"
    case "$_slm" in ''|*[!0-9]*) : ;; *) [ "$(( $(date +%s) - _slm ))" -gt 30 ] && rmdir "$SMLOCK" 2>/dev/null && continue ;; esac
    _sl=$((_sl+1)); [ "$_sl" -ge 50 ] && return 1
    sleep 0.2
  done
  _SM_HELD=1; return 0
}
_sysmount_unlock() { rmdir "$SMLOCK" 2>/dev/null; _SM_HELD=0; }
new_opid() { printf 'op-%s-%s' "$(date +%s)" "$$"; }
# audit_line: stamp ts, append one JSON line to the audit log. The caller composes the
# JSON body (jstr-escaped values); each module layers its own audit() wrapper on top.
audit_line() { printf '{"ts":"%s",%s}\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$1" >> "$LOGS/audit.jsonl" 2>/dev/null; }
# Keep only the newest <keep> *.bak in <dir>; prune the rest (XML backups accumulate otherwise).
prune_backups() {   # <dir> <keep>
  _pk="${2:-10}"
  ls -1t "$1"/*.bak 2>/dev/null | tail -n +"$((_pk+1))" | while IFS= read -r _f; do rm -f "$_f"; done
}

# Opaque, fully random /data/local/tmp staging. A fixed name is a learnable tell and /data/local/tmp is
# syscall-readable user-side, so the dir name is never constant. A dotless marker is registered under the
# root-only registry BEFORE the mkdir, so a boot-sweep reclaims the dir even after a crash between the two.
_stage_new() {   # sets STAGE_NEW to the new dir; call in the CURRENT shell (never via $(...)) so the
  STAGE_NEW=""    # _STAGE_ROOTS registration survives for cleanup()'s _stage_free_all on a trapped exit.
  mkdir -p "$STAGEREG" 2>/dev/null; chmod 700 "$STAGEREG" 2>/dev/null
  _tok="$(tr -dc 'a-z0-9' </dev/urandom 2>/dev/null | head -c "$((8 + ${RANDOM:-$$} % 13))")"
  [ -n "$_tok" ] || _tok="s$(tr -dc 'a-z0-9' </dev/urandom 2>/dev/null | head -c 14)$$"
  : > "$STAGEREG/$_tok" 2>/dev/null
  _sp="/data/local/tmp/.$_tok"; rm -rf "$_sp" 2>/dev/null
  mkdir -p "$_sp" 2>/dev/null || { rm -f "$STAGEREG/$_tok" 2>/dev/null; return 1; }
  _STAGE_ROOTS="$_STAGE_ROOTS $_sp"
  STAGE_NEW="$_sp"
}
_stage_free() { [ -n "$1" ] || return 0; rm -rf "$1" 2>/dev/null; rm -f "$STAGEREG/${1##*/.}" 2>/dev/null; }
_stage_free_all() { for _sr in $_STAGE_ROOTS; do _stage_free "$_sr"; done; _STAGE_ROOTS=""; }

# --- ABX-aware system-XML editing (SSAID, packages.xml, netpolicy ...) ---
# HARD house rule: EVERY Android XML the module touches is checked for ABX (ABX\0 magic) and
# decoded before edit / re-encoded after. Primary = the device's AOSP abx2xml/xml2abx
# (app_process wrappers, so clear LD_LIBRARY_PATH or Termux libs shadow ART's libz); fallback =
# the bundled standalone converter (bin/<abi>, no app_process) for pre-A12 / where app_process fails.
is_abx() { [ "$(head -c3 "$1" 2>/dev/null)" = ABX ]; }
abx_to_xml() {
  if [ -x /system/bin/abx2xml ] && /system/bin/env -u LD_LIBRARY_PATH -u LD_PRELOAD PATH=/system/bin:/system_ext/bin:/vendor/bin:/product/bin /system/bin/abx2xml "$1" "$2" 2>/dev/null && [ -s "$2" ]; then return 0; fi
  [ -x "$BIN/abx2xml" ] && "$BIN/abx2xml" "$1" "$2" 2>/dev/null && [ -s "$2" ]; }
xml_to_abx() {
  if [ -x /system/bin/xml2abx ] && /system/bin/env -u LD_LIBRARY_PATH -u LD_PRELOAD PATH=/system/bin:/system_ext/bin:/vendor/bin:/product/bin /system/bin/xml2abx "$1" "$2" 2>/dev/null && [ -s "$2" ]; then return 0; fi
  [ -x "$BIN/xml2abx" ] && "$BIN/xml2abx" "$1" "$2" 2>/dev/null && [ -s "$2" ]; }
# Centralised ABX-aware in-place edit: decode -> <editor> on plaintext (<in> <out>) -> re-encode ->
# round-trip decode and assert <count-pat> count is unchanged (catches a lossy encode) -> optional
# <verify> on the re-decoded result -> backup live under <bakdir> -> atomic swap preserving
# owner/mode/SELinux. The live file is NEVER touched unless every step passed. Sets XMLEDIT_BAK.
xml_edit() {  # <file> <editor> <count-pat> <verify> <bakdir>
  _xf="$1"; _xe="$2"; _xcp="$3"; _xvf="$4"; _xbd="$5"; XMLEDIT_BAK=""
  [ -f "$_xf" ] || return 1
  _xabx=no; is_abx "$_xf" && _xabx=yes
  if [ "$_xabx" = yes ]; then { [ -x /system/bin/abx2xml ] && [ -x /system/bin/xml2abx ]; } || { [ -x "$BIN/abx2xml" ] && [ -x "$BIN/xml2abx" ]; } || return 1; fi
  _xi="$STAGING/xe.$OPID.in"; _xo="$STAGING/xe.$OPID.out"; _xn="$STAGING/xe.$OPID.enc"; _xc="$STAGING/xe.$OPID.chk"
  rm -f "$_xi" "$_xo" "$_xn" "$_xc"
  if [ "$_xabx" = yes ]; then abx_to_xml "$_xf" "$_xi" || { rm -f "$_xi"; return 1; }
  else cp "$_xf" "$_xi" || return 1; fi
  [ -s "$_xi" ] || { rm -f "$_xi"; return 1; }
  "$_xe" "$_xi" "$_xo" || { rm -f "$_xi" "$_xo"; return 1; }
  [ -s "$_xo" ] || { rm -f "$_xi" "$_xo"; return 1; }
  _xcb="$(grep -o "$_xcp" "$_xo" 2>/dev/null | wc -l)"
  if [ "$_xabx" = yes ]; then xml_to_abx "$_xo" "$_xn" || { rm -f "$_xi" "$_xo" "$_xn"; return 1; }
  else cp "$_xo" "$_xn" || { rm -f "$_xi" "$_xo" "$_xn"; return 1; }; fi
  if [ "$_xabx" = yes ]; then abx_to_xml "$_xn" "$_xc" || { rm -f "$_xi" "$_xo" "$_xn" "$_xc"; return 1; }
  else cp "$_xn" "$_xc" || { rm -f "$_xi" "$_xo" "$_xn" "$_xc"; return 1; }; fi
  _xca="$(grep -o "$_xcp" "$_xc" 2>/dev/null | wc -l)"
  [ "$_xcb" = "$_xca" ] || { rm -f "$_xi" "$_xo" "$_xn" "$_xc"; return 1; }
  if [ -n "$_xvf" ]; then "$_xvf" "$_xc" || { rm -f "$_xi" "$_xo" "$_xn" "$_xc"; return 1; }; fi
  if [ -n "$_xbd" ]; then
    mkdir -p "$_xbd"; chmod 700 "$_xbd" 2>/dev/null
    XMLEDIT_BAK="$_xbd/$(basename "$_xf")_$(date -u +%Y%m%dT%H%M%SZ)_$OPID.bak"
    cp "$_xf" "$XMLEDIT_BAK" 2>/dev/null || { XMLEDIT_BAK=""; rm -f "$_xi" "$_xo" "$_xn" "$_xc"; return 1; }
  fi
  _xown="$(stat -c '%u:%g' "$_xf" 2>/dev/null)"; _xmode="$(stat -c '%a' "$_xf" 2>/dev/null)"
  _xtmp="$(dirname "$_xf")/.xe.$OPID"
  cp "$_xn" "$_xtmp" 2>/dev/null || { rm -f "$_xi" "$_xo" "$_xn" "$_xc" "$_xtmp"; return 1; }
  case "$_xown" in *[0-9]:*[0-9]) chown "$_xown" "$_xtmp" 2>/dev/null ;; esac
  [ -n "$_xmode" ] && chmod "$_xmode" "$_xtmp" 2>/dev/null
  mv -f "$_xtmp" "$_xf" 2>/dev/null || { rm -f "$_xi" "$_xo" "$_xn" "$_xc" "$_xtmp"; return 1; }
  restorecon "$_xf" 2>/dev/null
  rm -f "$_xi" "$_xo" "$_xn" "$_xc"
  return 0
}
# <<< VD-KIT COMMON SSOT <<<
