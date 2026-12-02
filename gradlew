#!/bin/sh
# Minimal Gradle bootstrap: downloads Gradle 8.7 once into ~/.gradle-dist
# (the standard wrapper jar is not bundled in this workspace).
set -e
GRADLE_VERSION=8.7
DIST_DIR="$HOME/.gradle-dist/gradle-$GRADLE_VERSION"
if [ ! -x "$DIST_DIR/bin/gradle" ]; then
  mkdir -p "$HOME/.gradle-dist"
  cd "$HOME/.gradle-dist"
  curl -L -o "gradle-$GRADLE_VERSION-bin.zip" \
    "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"
  unzip -q -o "gradle-$GRADLE_VERSION-bin.zip"
  rm "gradle-$GRADLE_VERSION-bin.zip"
  cd - >/dev/null
fi
exec "$DIST_DIR/bin/gradle" "$@"
