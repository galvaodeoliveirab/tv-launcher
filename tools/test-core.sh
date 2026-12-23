#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [ -z "${JAVA_HOME:-}" ] && [ "$(uname -s)" = Darwin ]; then
  for jdk in "$HOME"/Library/Java/jdk-17*/Contents/Home; do
    if [ -x "$jdk/bin/javac" ]; then export JAVA_HOME="$jdk"; fi
  done
fi
classes="$(mktemp -d)"
trap 'rm -rf "$classes"' EXIT
src=app/src/io/freemytv
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 8 -encoding UTF-8 -d "$classes" \
  "$src"/{TitleLinks,Spring,CardRail,CatalogPolicy,CatalogCache,ImdbIndex,ServicePolicy,ImageTransfers,ICloudCalendar}.java tests/LauncherTest.java
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$classes" io.freemytv.LauncherTest
