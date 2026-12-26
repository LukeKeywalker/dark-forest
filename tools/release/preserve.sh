#!/usr/bin/env bash
# tools/release/preserve.sh — one-shot prior-evidence preservation LIBRARY.
#
# Functions only; NO side effects on source. Sourced by tools/release/run and
# by the offline preservation tests. The caller decides WHEN to call it (the
# runner calls it inside the SHORT exclusive read-only-fd lock; the lock is
# NEVER held across a verify child).
#
#   preserve_prior <repo_root> <verif_dir> <evid_dir>
#
# Contract (F3 corrected):
#   * EXACT four-path scope, every path OPTIONAL (clean checkout safe):
#       <root>/target/stainless-cache   (tree)
#       <verif>/mutation                (tree)
#       <verif>/root-test.log           (regular file; MOVED, never copied)
#       <verif>/stainless-report.txt    (regular file; MOVED, never copied)
#   * SYMLINKS refused BEFORE the absent check (a BROKEN symlink is a symlink,
#     never "absent"); the symlink check also walks the FULL PARENT CHAIN of
#     every source and destination path.
#   * Trees: symlink ANYWHERE inside is refused; SPECIAL FILES (fifo/socket/
#     device) inside are refused; hash lists are computed over plain files.
#   * FILES are hash-verified by CONTENT ONLY across the move (the destination
#     name differs on purpose: root-test.log -> root-test-log; name-based
#     comparison would always fail — F2 bug, fixed).
#   * NOTHING is deleted or overwritten: same-FS no-overwrite `mv -T -n`;
#     destination must be free; move verified after each step. Empty parents
#     are recreated 0700 ONLY for moved paths.
#   * NO hardlink clobber risk: moves are renames (destination pre-checked
#     free), copies create NEW files (destination-exists refused before the
#     cp), and nothing is ever deleted — a hardlinked prior file can never
#     cause unknown state to be overwritten.
#   * Prior direct-module test XML is COPIED flat <module>__<name> with content
#     hashes (originals stay in place; `find` enumeration — NO glob literals;
#     absent module trees recorded absent; no minimum count).
#   * ERROR PROPAGATION IS EXPLICIT: this library must work even when the
#     caller invokes it as `preserve_prior ... || rc=1` (which DISABLES errexit
#     inside the function). EVERY critical command — redirects, find, sort,
#     sha256sum, cmp, mkdir, cp, mv, echo — carries an explicit `|| return 1`.
#   * No log is ever copied; the two generated files are MOVED only.
#
# Exit: 0 = every present path preserved + hash-verified (or all absent);
#       non-zero = refusal/failure (state left exactly as found up to that point).

# Reject if ANY ancestor directory of $1 (up to, excluding /) is a symlink.
pp_chain_has_links() {
  local p="$1"
  while [[ "$p" != "/" && -n "$p" ]]; do
    [[ -L "$p" ]] && return 0
    p="$(dirname "$p")"
  done
  return 1
}

# Reject symlinks AND special files (anything that is not a directory or a
# regular file) at any depth inside a directory tree.
pp_tree_has_bad_entries() {
  local out
  out="$(find "$1" \( -type l -o \( ! -type d -a ! -type f \) \) -print -quit 2>/dev/null)" || return 1
  [[ -z "$out" ]]
}

# SHA256 listing (NUL-safe: the file list goes through a list FILE, never a
# shell variable — command substitution would strip the NUL separators):
#   directory -> one "<sha256>  <path-relative-to-root>" line per plain file
#               (sorted; find enumeration, explicit failure propagation).
#   regular file -> "<sha256>  -" (CONTENT ONLY; no name — F3 fix).
# Args: <root-path> <list-file-path>
pp_tree_hashes() {
  local r="$1" list="$2"
  if [[ -d "$r" ]]; then
    local bad
    bad="$(find "$r" -mindepth 1 \( -type l -o \( ! -type d -a ! -type f \) \) -print -quit 2>/dev/null)" || return 1
    [[ -z "$bad" ]] || return 1
    find "$r" -mindepth 1 -type f -print0 > "$list" || return 1
    sort -z "$list" -o "$list" || return 1
    xargs -0 -r sha256sum -- < "$list" | sed "s| $r/||" || return 1
    return 0
  elif [[ -f "$r" && ! -L "$r" ]]; then
    local h
    h="$(sha256sum < "$r" 2>/dev/null)" || return 1
    printf '%s  -\n' "${h%% *}" || return 1
    return 0
  fi
  return 1
}

preserve_prior() {
  local root="$1" verif="$2" evid="$3"
  [[ -n "$root" && -n "$verif" && -n "$evid" ]] || { echo "preserve: usage" >&2; return 2; }
  local rec="$evid/prior/preservation.txt"
  : > "$rec" || return 1

  local -a srcs=(
    "$root/target/stainless-cache"
    "$verif/mutation"
    "$verif/root-test.log"
    "$verif/stainless-report.txt"
  )
  local -a keys=(stainless-cache mutation root-test-log stainless-report-txt)
  local -a dsts=()
  local i s k d

  # --- classify every source path (symlink refusal BEFORE the absent check) ----
  for i in "${!srcs[@]}"; do
    s="${srcs[$i]}"; k="${keys[$i]}"
    if [[ -L "$s" ]]; then
      echo "preserve: prior path is a SYMLINK (incl. broken) — refusing: $k" >&2
      return 1
    fi
    pp_chain_has_links "$s" && { echo "preserve: symlink in the PARENT CHAIN of a prior path — refusing: $k" >&2; return 1; }
    if [[ ! -e "$s" ]]; then
      echo "path=$k state=absent" >> "$rec" || return 1
      dsts+=("")
      continue
    fi
    if [[ -d "$s" ]]; then
      pp_tree_has_bad_entries "$s" || { echo "preserve: symlink/special file INSIDE prior tree — refusing: $k" >&2; return 1; }
    elif [[ -f "$s" ]]; then
      : # regular file: fine
    else
      echo "preserve: prior path is neither a regular file nor a directory (special file) — refusing: $k" >&2
      return 1
    fi
    dsts+=("$evid/prior/target/$k")
  done

  # --- hash BEFORE the move (present paths only) --------------------------------
  for i in "${!srcs[@]}"; do
    [[ -n "${dsts[$i]}" ]] || continue
    pp_tree_hashes "${srcs[$i]}" "$evid/prior/list-pre-${keys[$i]}.bin" \
      > "$evid/prior/pre-${keys[$i]}.sha256" || {
      echo "preserve: pre-move hash failed: ${keys[$i]}" >&2; return 1; }
  done

  # --- same-FS NO-OVERWRITE moves (destination must be free; verified) ----------
  mkdir -p "$evid/prior/target" || return 1
  for i in "${!srcs[@]}"; do
    d="${dsts[$i]}"
    [[ -n "$d" ]] || continue
    [[ ! -e "$d" && ! -L "$d" ]] || { echo "preserve: destination exists — refusing overwrite: ${keys[$i]}" >&2; return 1; }
    pp_chain_has_links "$d" && { echo "preserve: symlink in the PARENT CHAIN of a destination — refusing: ${keys[$i]}" >&2; return 1; }
    mv -T -n "${srcs[$i]}" "$d" || { echo "preserve: move failed: ${keys[$i]}" >&2; return 1; }
    [[ ! -e "${srcs[$i]}" && -e "$d" ]] || { echo "preserve: move not verified: ${keys[$i]}" >&2; return 1; }
    echo "path=${keys[$i]} state=moved" >> "$rec" || return 1
  done

  # --- hash AFTER the move — IDENTICAL or fatal (content-only for files) --------
  for i in "${!srcs[@]}"; do
    [[ -n "${dsts[$i]}" ]] || continue
    pp_tree_hashes "${dsts[$i]}" "$evid/prior/list-post-${keys[$i]}.bin" \
      > "$evid/prior/post-${keys[$i]}.sha256" || {
      echo "preserve: post-move hash failed: ${keys[$i]}" >&2; return 1; }
    cmp -s "$evid/prior/pre-${keys[$i]}.sha256" "$evid/prior/post-${keys[$i]}.sha256" \
      || { echo "preserve: hash changed across the move: ${keys[$i]}" >&2; return 1; }
  done

  # --- recreate EMPTY parents (0700) ONLY for moved tree paths ------------------
  for i in "${!srcs[@]}"; do
    [[ "${keys[$i]}" == "stainless-cache" || "${keys[$i]}" == "mutation" ]] || continue
    [[ -n "${dsts[$i]}" ]] || continue
    mkdir -m 700 "${srcs[$i]}" || return 1
  done

  # --- prior direct-module test XML: COPIED flat (originals stay in place) ------
  local -A modmap=(
    [core/jvm]=coreJVM [core/js]=coreJS [wire/jvm]=wireJVM [wire/js]=wireJS
    [server]=server [memory]=memory [postgres]=postgres [laws]=laws
    [verification]=verification
  )
  local tree label x n=0 rel list
  mkdir "$evid/prior/xml" || return 1
  : > "$evid/prior/prior-xml-list.txt" || return 1
  : > "$evid/prior/prior-xml-hashes.txt" || return 1
  for tree in core/jvm core/js wire/jvm wire/js server memory postgres laws verification; do
    label="${modmap[$tree]}"
    local tdir="$root/$tree/target/test-reports"
    if [[ ! -d "$tdir" ]]; then
      echo "xml-tree=$tree state=absent" >> "$rec" || return 1
      continue
    fi
    [[ -L "$tdir" ]] && { echo "preserve: test-reports tree is a SYMLINK — refusing: $tree" >&2; return 1; }
    pp_chain_has_links "$tdir" && { echo "preserve: symlink in PARENT CHAIN of test-reports — refusing: $tree" >&2; return 1; }
    pp_tree_has_bad_entries "$tdir" || { echo "preserve: symlink/special file INSIDE test-reports — refusing: $tree" >&2; return 1; }
    # find enumeration into a private list file (NO glob literals; explicit rc).
    # Tree names contain slashes (core/jvm) — sanitize for the list filename.
    list="$evid/prior/xml-find-$(printf '%s' "$tree" | tr / -).bin"
    find "$tdir" -maxdepth 1 -type f -name 'TEST-*.xml' -print0 > "$list" || return 1
    while IFS= read -r -d '' x; do
      [[ -f "$x" && ! -L "$x" ]] || { echo "preserve: prior XML entry vanished or is a symlink: $tree" >&2; return 1; }
      rel="${label}__$(basename "$x")"
      [[ ! -e "$evid/prior/xml/$rel" ]] || { echo "preserve: XML copy destination exists — refusing overwrite" >&2; return 1; }
      cp -p "$x" "$evid/prior/xml/$rel" || { echo "preserve: XML copy failed: $tree" >&2; return 1; }
      [[ -f "$evid/prior/xml/$rel" ]] || return 1
      echo "$(basename "$x")" >> "$evid/prior/prior-xml-list.txt" || return 1
      ( cd "$evid/prior/xml" && sha256sum -- "$rel" ) >> "$evid/prior/prior-xml-hashes.txt" || return 1
      n=$((n + 1))
    done < "$list"
    echo "xml-tree=$tree state=preserved" >> "$rec" || return 1
  done
  echo "xml-total=$n" >> "$rec" || return 1
  return 0
}
