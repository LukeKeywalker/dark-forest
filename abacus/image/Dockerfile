# DarkForest M5 private-image Dockerfile — abacus/image/Dockerfile (LANDED, worker E).
#
# Build context is ALWAYS a fresh target/verification/m5-image-<slug>/context/
# assembled by abacus/image/build.sh from a POSITIVE allowlist only (every file
# verified against the pinned inputs manifest abacus/image/inputs-pinned.sha256
# BEFORE copying — every runtime dependency jar and every system input is
# digest-pinned; drift fails closed). Never build from the repo root or any
# other directory.
#
# FROM scratch: the local Docker 27.3.1 has NO Java base image and NO network is
# permitted, so the runtime is copied in explicitly:
#   /opt/java      pinned OpenJDK 21.0.13.1 headless runtime (bin/java + narrow
#                  lib set incl. libmanagement*.so; PUBLIC JCE policy grant
#                  texts; pinned public java.security default)
#   /lib64         ELF interpreter ld-linux-x86-64.so.2 (resolved regular file,
#                  executable bit preserved)
#   /lib/x86_64-linux-gnu   essential glibc/libstdc++/zlib runtime (ldd closure)
#   /app/jars      ALL runtime jars: deterministically rebuilt project jars
#                  (df-server/df-postgres/df-core/df-wire) + every allowlisted
#                  coursier dependency jar — the ENTRYPOINT classpath
#                  /app/jars/* sees everything (PrivateMain included)
#   /app/web       index.html (IMAGE-ONLY production entry: explicit private
#                  same-origin /dark-forest/style.css + /dark-forest/main.js —
#                  the dev shell's relative ./ URLs break on the authenticated
#                  bare /dark-forest route), style.css, optimized ES module
#                  (dedicated fresh fullLinkJS output, sourceMappingURL
#                  stripped), production mount shim (D mount path /app/web;
#                  no Vite/HMR/external assets/source maps)
#   /legal         package license/copyright notices (OpenJDK, glibc, libstdc++, zlib)
#
# OWNERSHIP: every COPY is --chown=10001:10001 so the fixed nonroot runtime user
# owns its files (context files are host-private 0600 — bin/java and ld-linux
# 0700; Docker COPY preserves modes, --chown only remaps the owner; executable
# bits preserved; no world host permissions).
#
# Deliberately ABSENT: shell, package managers, keytool/jpackage/rmiregistry,
# cacerts/trust stores, certificates, keys, credentials, profiles, host files,
# Docker socket, GPU devices, source maps, test/agent/dev/debug/instrumentation
# libraries, stale build outputs. pgjdbc 42.7.7 SCRAM-SHA-256 uses built-in
# SunJCE primitives; the pinned public java.security carries no crypto.policy
# restriction and JDK 9+ defaults to unlimited crypto — the public JCE policy
# GRANT TEXTS (package defaults, no jars) are included for completeness; NO
# certs/keys/trust stores are ever copied.
# No HEALTHCHECK: the image has no shell/curl; health probes are EXTERNAL
# (compose-level, via GET /dark-forest/live and /dark-forest/ready) — J owns that.
# Read-only rootfs + tmpfs /tmp + resource limits are compose runtime flags —
# J owns (m5-J-draft1 compose: cpus 2.0 / memory 2048m / pids 512 / tmpfs /tmp).
#
# BUILD INVOCATION (fixed in build.sh; never from user input):
#   docker build --builder default --network=none --pull=false --progress=plain
#                --iidfile <fresh evidence path> <fresh context>
# No pulls, no registry, no remote daemon/buildx, no mutable tag, no external
# retrieval, no global changes.

FROM scratch

COPY --chown=10001:10001 opt/java/             /opt/java/
COPY --chown=10001:10001 lib64/                /lib64/
COPY --chown=10001:10001 lib/x86_64-linux-gnu/ /lib/x86_64-linux-gnu/
COPY --chown=10001:10001 app/                  /app/
COPY --chown=10001:10001 legal/                /legal/

# Nonroot numeric identity (fixed; no named user exists in the image).
USER 10001:10001
WORKDIR /app
EXPOSE 8080

# Fixed entry point — darkforest.server.PrivateMain (D contract §1; the build
# REFUSES to produce an image unless darkforest/server/PrivateMain.class is
# present in the rebuilt server project jar). No arguments accepted (the entry
# refuses any). Bounded JVM:
#   -XX:ActiveProcessorCount=2  shared-machine bound (compose cpus 2.0)
#   -Xmx1536m                   heap bound (compose memory 2048m leaves native headroom)
#   -XX:-UsePerfData            no /tmp hsperfdata writes (read-only-rootfs safe)
# -cp "/app/jars/*" is expanded by the JVM itself (no shell exists in the image)
# and covers project jars AND dependency jars — nothing else is on any classpath.
ENTRYPOINT ["/opt/java/bin/java", \
  "-XX:ActiveProcessorCount=2", \
  "-Xmx1536m", \
  "-XX:-UsePerfData", \
  "-cp", "/app/jars/*", \
  "darkforest.server.PrivateMain"]
