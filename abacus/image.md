# DarkForest M5 — private image builder (`abacus/image/`) — LANDED (worker E, E3)

> Landed from the frozen static drafts `target/verification/m5-E-draft1/` and
> `target/verification/m5-E-draft2/` (both PRESERVED untouched) into the owned
> checkout paths `abacus/image/` + `abacus/image.md` (verified absent, no
> symlinks, before landing). Scope: the **image builder only** — compose/stack/
> rollback is J's assignment (`abacus/stack/`), the runtime contract is D2/D3
> (`darkforest.server.PrivateMain`, landed; D3 r5 `PrivateRuntimeSpec` 37/37).

## 1. Operator API

```
bash abacus/image/build.sh FRESH_SLUG
```

- Repo root, **foreground only**; `FRESH_SLUG` (`[a-z0-9][a-z0-9._-]{0,31}`) is
  the ONLY input — sbt tasks, Dockerfile, allowlists, pinned manifest and JVM
  bounds are FIXED; no build command comes from user input; pins never change.
- Evidence: fresh `target/verification/m5-image-<SLUG>/` (refuses
  overwrite/symlinks/reuse): `meta.txt`, `manifest-pre/post.sha256`,
  `sbt-link.log` (private, never copied/echoed), `classpath.raw`, `build.log`
  (private, never echoed), `inputs.sha256`, `assembly.json`, `image.id`,
  `image.json` (**success only**), `link-dist/main.js` (dedicated optimized
  bundle), `check/shim.mjs` + `check/shim-check.log`, `context/`.
- **`image.json` (schema `darkforest-m5-image/3`) is the J contract**:
  `image_id` = immutable `sha256:<64hex>`; NO mutable tag is ever created.
  `abacus/stack/compose.yaml` (J) references `${DF_APP_IMAGE_ID}` from this
  field. `image.json` is issued ONLY when everything passed (sbt rc, assembly,
  docker build, source-manifest drift, full postlude, lock release); failures
  leave `meta.txt` and NO `image.json` (failures preserved, never replaced).

## 2. Fixed build sequence (all under one helper-held build lock)

1. **Preflight** (mirrors `tools/engine/m4-slot.sh`): pin
   `project/build.properties` (inode 2936910, 18 B, `5c151cfd…`) pre/post-lock
   + postlude; tracking files absent; pg-lifecycle "not running"; pinned
   manifest present; LOCAL-daemon guards — `DOCKER_HOST`/`DOCKER_CONTEXT`/
   `BUILDX_BUILDER`/`BUILDKIT_HOST` unset, `DOCKER_BUILDKIT` unset-or-1,
   `docker context show` == `default` (unix socket), server pinned 27.3.1;
   toolchain: Java 21.0.13.1 (PUBLIC `release` metadata), Node v24.22.3,
   sdkman sbt `current` readlink == **1.13.0** with BUILD locked by
   `project/build.properties` **sbt.version=1.10.7**, packaged
   `jvm.cfg-default` == `-server KNOWN`, public JCE policy grant texts present.
2. **Lock**: `flock -x` on **read-only fd 9** over the pin file; no manual lock.
3. **Two fixed bounded sbt children** (570 s each, `SBT_OPTS` carries
   `-Dsbt.offline=true` — NO dependency retrieval; private logs; no retries):
   1. `sbt -batch 'set browser / target := file("<evidence>/browser-target")'
      'set browser / Compile / fullLinkJS / scalaJSLinkerOutputDirectory :=
      file("<evidence>/link-dist")' 'set browser / Compile / fullLinkJS /
      scalaJSLinkerConfig ~= (_.withSourceMap(false))' browser/fullLinkJS`
      — session-only redirects: ALL browser-only streams/caches/products move
      into the fresh per-build evidence dir (private task cache ⇒ identical-
      input reruns ALWAYS relink; no shared cache moved/deleted/invalidated),
      the optimized link lands in the fresh dedicated output, source maps are
      off (hashed input; production never emits one). The shared
      `browser/target` and `browser/web/dist` are never read/written/overwritten/
      cleaned/moved; no clean.
   2. `sbt -batch 'export server/Runtime/fullClasspath'` — fail-closed
      single-line parse; runtime scope ⇒ no test libs/compiler.
4. **Context assembly — ONE `python3 -B` stdlib process, positive-only**:
   - **pinned-manifest verification** of `abacus/image/inputs-pinned.sha256`
     (76 entries: 16 JRE binaries/libs incl. `libmanagement*.so`, public
     `java.security` + 2 JCE policy grant texts, 6 glibc, 4 license notices,
     9 migration SOURCE files (the postgres jar's migration bytes must
     digest-match these pins), EVERY one of the 34 runtime dependency jars
     from the exported classpath — digests taken from the local sbt cached
     `Runtime/fullClasspath` export, paths only — AND the 4 builder-owned
     image inputs: `abacus/image/web/index.html`, `abacus/image/web/main.js`
     (production shim), `abacus/image/Dockerfile`, `abacus/image/dockerignore`).
     Every pin verified (regular, nonsymlink, exact digest) BEFORE copying;
     drift fails closed. No certs/keys/trust stores/cacerts on any list —
     none ever copied.
   - JRE narrow allowlist → `/opt/java` (bin/java 0700; `lib/jvm.cfg` from the
     packaged regular fallback — the symlinked default is never followed);
   - glibc closure → `/lib/x86_64-linux-gnu` + `ld-linux-x86-64.so.2` →
     `/lib64` (resolved regular file, 0700; symlink never followed);
   - licenses → `/legal`;
   - web → `/app/web`: **IMAGE-ONLY production `index.html`**
     (`abacus/image/web/index.html` — explicit private same-origin
     `/dark-forest/style.css` + `/dark-forest/main.js`; the dev shell's
     relative `./` URLs break on the authenticated bare `/dark-forest` route;
     `browser/web/index.html` is NEVER read), `style.css`, production shim
     (`web/main.js`, `MODULE_VERSION=2` = `Mounts.moduleVersion`, `node --check`
     with the pinned Node), `dist/main.js` from the DEDICATED link output with
     the `sourceMappingURL` comment STRIPPED (map never copied; `import.meta` /
     `sourceMappingURL` absence verified);
   - **project jars** (deterministic: ZIP_STORED, sorted arcnames, fixed
     1980-01-01 timestamps, mode 0644; rebuilt fresh every run) from the EXACT
     roots `server/target/scala-3.3.6/classes`, `postgres/target/…`,
     `core/jvm/target/…`, `wire/jvm/target/…` — the classpath DIRECTORY set
     must EQUAL exactly these four (no more, no less); symlink dirs rejected;
     contents `*.class` + (postgres) the EXACT nine `migrations/V1..V9__*.sql`
     whose bytes must digest-match the pinned SOURCES; `.tasty` explicitly
     excluded (counted, never a failure); other files/symlinks/dupes/empty ⇒
     fail; server jar must contain `darkforest/server/PrivateMain.class` or the
     build refuses;
   - dependency jars → `/app/jars/<sha12>_<basename>`: strict allowlist
     `~/.cache/coursier/v1/https/repo1.maven.org/maven2/**.jar` (prefix
     verified as a directory) + `~/.ivy2/{cache,local}/**.jar`; EVERY jar on
     the classpath must be pinned in the manifest or the build fails; ≥1
     required; basename collisions fail closed;
   - context modes 0600 (bin/java, ld-linux 0700); `inputs.sha256` +
     `assembly.json` written; `Dockerfile` + `.dockerignore` (deny-all + narrow
     allow) copied in.
5. **Dockerfile**: `FROM scratch`; five `COPY --chown=10001:10001` trees;
   `USER 10001:10001`; fixed ENTRYPOINT
   `["/opt/java/bin/java","-XX:ActiveProcessorCount=2","-Xmx1536m","-XX:-UsePerfData","-cp","/app/jars/*","darkforest.server.PrivateMain"]`
   (aligned with J compose: cpus 2.0 / memory 2048m / pids 512 / tmpfs /tmp
   64m / read-only rootfs). No shell, no HEALTHCHECK (external probes
   `/dark-forest/live|ready`), no socket/GPU.
6. **Build**: bounded `timeout 900s docker build --builder default
   --network=none --pull=false --progress=plain --iidfile <evidence>` — id read
   from the IIDFILE (strict `sha256:<64hex>` + `docker image inspect`
   cross-check); NEVER parsed from the private log; no `docker run/create`, no
   compose, no Docker-config/`.Config.Env` access, no pull, no network, no
   global changes.
7. **Postlude** (always): pre/post source-manifest drift, pin/tracking/pg
   re-verification, lock release + free confirmation, `meta.txt`; `image.json`
   only on full success. No prune, no daemon/profile changes.

## 3. Pinned facts (verified read-only at landing time, 2026-12-24)

| Component | Pin | Verified how |
|---|---|---|
| Java | 21.0.13.1, `/usr/lib/jvm/java-21-openjdk-amd64` (PUBLIC `release` metadata) | file read |
| Node | `$HOME/.nvm/versions/node/v24.22.3` (v24.22.3) | `node --version` |
| sbt | sdkman `current` readlink == 1.13.0 launcher; BUILD pin `sbt.version=1.10.7` (inode 2936910) | readlink + pin file |
| Scala | `scalaVersion 3.3.6` (build.sbt); 4 exact classes dirs == classpath dirs | cache + scan |
| Docker | server 27.3.1; default context; `--builder default`; compose 2.29.7 (J scope) | `docker version` |
| Dep jars | 34 jars, all under `repo1.maven.org/maven2/`, digests pinned from the local sbt cached `Runtime/fullClasspath` export (paths only; all present on disk) | cache read + sha256 |
| Migrations | exactly V1__initial … V9__management; source bytes pinned | dir listing + sha256 |
| JCE | public policy grant texts only (no jars, no certs/keys/trust stores); pinned `java.security` has no `crypto.policy` restriction | package read |
| JVM bounds | `ActiveProcessorCount=2`, `-Xmx1536m`, `-XX:-UsePerfData` (fixed) | Dockerfile |
| Bundle module version | shim `MODULE_VERSION = 2` = `Mounts.moduleVersion` (`browser/.../Main.scala:20`) | source read |

## 4. Integration points (J / coordinator)

1. **J compose**: `image: ${DF_APP_IMAGE_ID}` ← `image.json` `image_id`; env
   exactly `{DF_PRIVATE_MODE?, DF_PRIVATE_ORIGIN}`; secrets
   `/run/secrets/pg_app_password` (+ `ingest_token` for serve) — J's
   provisioning makes them readable by uid 10001; bundle BAKED at `/app/web`
   (not a bind mount); `pull_policy: never`; loopback-only publish.
2. **Runtime hardening stays compose-side**: read-only rootfs + tmpfs /tmp
   (perf data off), caps, limits, isolated network, no socket/GPU.
3. **Health**: external probes only — `/dark-forest/live`, `/dark-forest/ready`.
4. **Dependency drift policy**: if a future dependency change alters the
   resolved set, the build FAILS CLOSED (unpinned jar) — the operator updates
   `inputs-pinned.sha256` from a fresh authorized export (paths + digests
   only), never automatically.

## 5. Risks / open points

| Risk | Assessment |
|---|---|
| First live execution | The landed builder's E3/E4 runs are the execution proof (drafts were static). e3-r1 FAILED CLOSED on the sbt shared-cache replay (output-dir-only `set` is not a hashed task input; preserved at `m5-image-e3-r1/`); the hashed `withSourceMap(false)` set produced the SUCCESSFUL e3-r2 build. e3-r3 (identical-inputs re-run) FAILED CLOSED the same way (preserved) — motivating the E4 fix: a session-only `set browser / target := <fresh evidence dir>` makes the browser task cache PRIVATE per build, so identical-input reruns always relink fresh WITHOUT moving/deleting/invalidating any shared resource (e4-r1/e4-r2 are the repeatability proof). The builder never reuses another run's output. `bash -n` + embedded-Python `compile()` checks pass at every edit. |
| Cached-export pin provenance | The 34 dep-jar digests were taken from the LOCAL sbt cached `Runtime/fullClasspath` export (paths only, all files present); the mandated offline export in every build re-validates the exact classpath (dirs must equal the four roots; every jar must be pinned) — a resolution change fails closed instead of silently drifting. |
| `sbt export` output shape | Fail-closed single-line parse; E3 run(s) confirm. |
| JRE dlopen minimality | ldd closure + common natives + libmanagement included; process/management extras excluded (unused by this server). Loud failure at first container smoke, never silent. |
| No `conf/` extras / no CDS | Only pinned `java.security` + JCE grant texts; `net.properties`/`logging.properties` and `classes.jsa` omitted (defaults suffice; CDS is startup-only optimization). |
| Context size | ~150–300 MB per run under `target/verification/` (modules + jars + bundle); no auto-cleanup; confirm disk headroom per run (rewrite §7). |
| IIDFILE shape | Strict `sha256:<64hex>` + `image inspect` cross-check; fail-closed otherwise. |

## 6. Files (owned checkout paths)

| Path | Kind |
|---|---|
| `abacus/image/build.sh` | landed builder (E3 corrections + E4 repeatability fix + E5 image-only index.html; session-only private per-build `browser/target` redirect before the link sets; exact jar roots + set equality + symlink-dir rejection, migration source-byte pins, full 34-jar pin set, ld-linux 0700, JCE policy texts, libmanagement libs, `-Dsbt.offline=true`, dedicated fresh link-dist, `--builder default`, launcher readlink pin, image.json only-on-full-success) |
| `abacus/image/Dockerfile` | `FROM scratch`, `COPY --chown=10001:10001`, jars-only classpath (pinned input) |
| `abacus/image/dockerignore` | deny-all + narrow allow (context root; pinned input) |
| `abacus/image/inputs-pinned.sha256` | 76 pinned inputs: public system defaults + migration sources + 34 dep jars + 4 builder-owned image inputs |
| `abacus/image/web/index.html` | IMAGE-ONLY production entry (explicit `/dark-forest/*` same-origin URLs; pinned input) |
| `abacus/image/web/main.js` | production mount shim (hash-identical to drafts; pinned input) |
| `abacus/image.md` | this document |
