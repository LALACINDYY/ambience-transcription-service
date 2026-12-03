#!/bin/bash
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="$(find "$ROOT/.tools" -maxdepth 1 -name 'jdk-*' -type d | head -1)/Contents/Home"
export PATH="$JAVA_HOME/bin:$ROOT/.tools/apache-maven-3.9.11/bin:$ROOT/.tools/postgres/bin:$PATH"
export LC_ALL=C
