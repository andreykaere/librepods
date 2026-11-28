#!/usr/bin/env bash
set -euo pipefail

VERSION="9.9.2"
ROOT="$(cd "$(dirname "$0")" && pwd)"
TOOLS="$ROOT/.tools"
DIST="$TOOLS/gradle-$VERSION"
ZIP="$TOOLS/gradle-$VERSION-bin.zip"

if [[ ! -x "$DIST/bin/gradle" ]]; then
  mkdir -p "$TOOLS"
  if [[ ! -f "$ZIP" ]]; then
    echo "Downloading Gradle $VERSION..."
    if command -v curl >/dev/null 2>&1; then
      curl -fL "https://services.gradle.org/distributions/gradle-$VERSION-bin.zip" -o "$ZIP"
    else
      wget -O "$ZIP" "https://services.gradle.org/distributions/gradle-$VERSION-bin.zip"
    fi
  fi
  echo "Extracting Gradle $VERSION..."
  unzip -q -o "$ZIP" -d "$TOOLS"
fi

cd "$ROOT"
exec "$DIST/bin/gradle" "$@"
