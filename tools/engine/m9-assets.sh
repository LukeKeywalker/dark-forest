# Sourced only by m4-slot/m4-gate for a fresh M9 link. Never copy dist or
# accept a caller-selected output directory. Original preview assets are inputs
# only; the compiler's work tree and the served bundle are both private.
[[ "$SLUG" == M9-* && "$DF_NO_GIT" == 1 && -z ${M9_GUARDED_WEB+x} ]] || die 'invalid M9 asset environment'
[[ "$(realpath -e "$EVID")" == "$EVID" && -O "$EVID" && $(stat -c '%a' "$EVID") == 700 ]] || die 'unsafe M9 evidence directory'
export M9_GUARDED_WEB="$EVID/web"
mkdir -m 700 -- "$M9_GUARDED_WEB" || die 'M9 assets must be fresh'
for asset in index.html style.css main.js; do
  src="$ROOT/browser/web/$asset"
  [[ -f "$src" && "$(realpath -e "$src")" == "$src" ]] || die 'invalid M9 asset input'
  install -m 600 -- "$src" "$M9_GUARDED_WEB/$asset" || die 'M9 asset copy failed'
done
