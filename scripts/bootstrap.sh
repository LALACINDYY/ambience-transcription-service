#!/bin/bash
# Downloads project-local tools. This bootstrap targets this Mac's Apple Silicon architecture.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
[[ "$(uname -s)" == Darwin && "$(uname -m)" == arm64 ]] || { echo 'Use Java 21+, Maven 3.9+ and PostgreSQL 16+ on other platforms.';exit 1; }
mkdir -p "$ROOT/.tools/downloads"
cd "$ROOT/.tools/downloads"
if ! compgen -G "$ROOT/.tools/jdk-*" >/dev/null;then curl -fL --retry 3 'https://api.adoptium.net/v3/binary/latest/21/ga/mac/aarch64/jdk/hotspot/normal/eclipse' -o jdk.tar.gz;tar -xzf jdk.tar.gz -C "$ROOT/.tools";fi
if [[ ! -d "$ROOT/.tools/apache-maven-3.9.11" ]];then curl -fL --retry 3 https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.11/apache-maven-3.9.11-bin.tar.gz -o maven.tar.gz;tar -xzf maven.tar.gz -C "$ROOT/.tools";fi
if [[ ! -x "$ROOT/.tools/postgres/bin/postgres" ]];then curl -fL --retry 3 https://repo.maven.apache.org/maven2/io/zonky/test/postgres/embedded-postgres-binaries-darwin-arm64v8/16.9.0/embedded-postgres-binaries-darwin-arm64v8-16.9.0.jar -o postgres.jar;unzip -o postgres.jar;mkdir -p "$ROOT/.tools/postgres";tar -xf postgres-darwin-arm_64.txz -C "$ROOT/.tools/postgres";fi
"$ROOT/scripts/build.sh"
