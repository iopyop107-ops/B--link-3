#!/usr/bin/env bash
set -euo pipefail

REPO_URL="https://github.com/iopyop107-ops/B--link-3.git"
ZIP_PATH="$HOME/storage/downloads/B-Link-v0.9.1-dev.zip"
WORK_DIR="$HOME/B-Link-v0.9.1-publish"
TMP_DIR=""

[[ -f "$ZIP_PATH" ]] || { echo "ZIP not found: $ZIP_PATH"; exit 1; }
[[ ! -e "$WORK_DIR" ]] || { echo "Refusing to overwrite: $WORK_DIR"; echo "Rename/remove it yourself, then retry."; exit 1; }
command -v git >/dev/null 2>&1 || { echo "Install git: pkg install git"; exit 1; }
command -v unzip >/dev/null 2>&1 || { echo "Install unzip: pkg install unzip"; exit 1; }

TMP_DIR="$(mktemp -d)"
trap '[[ -z "$TMP_DIR" ]] || rm -rf "$TMP_DIR"' EXIT
unzip -q "$ZIP_PATH" -d "$TMP_DIR"
SOURCE_DIR="$TMP_DIR/B-Link-v0.9.1-dev"
[[ -d "$SOURCE_DIR" && -f "$SOURCE_DIR/README.md" && -f "$SOURCE_DIR/desktop/CMakeLists.txt" && -f "$SOURCE_DIR/android/app/build.gradle" ]] || {
  echo "ZIP is not a complete B-Link Nova 0.9.1 source tree. Nothing changed."; exit 1;
}

BRANCH_NAME="fix/v0.9.1-android-desktop-stability"
printf 'Cloning main and creating feature branch (main will not be changed)...\n'
git clone --branch main "$REPO_URL" "$WORK_DIR"
cd "$WORK_DIR"
git switch -c "$BRANCH_NAME"
printf '\nBase commit:\n'
git --no-pager log -1 --oneline
find "$WORK_DIR" -mindepth 1 -maxdepth 1 ! -name .git -exec rm -rf -- {} +
cp -R "$SOURCE_DIR/." "$WORK_DIR/"

printf '\nReview B-Link Nova 0.9.1-dev changes:\n'
git status --short
git add -A
if git diff --cached --quiet; then echo "No changes to publish."; exit 0; fi
git diff --cached --check
printf '\nStaged summary:\n'
git diff --cached --stat
printf '\nThis will create one commit and push a feature branch. It will not modify main.\n'
read -r -p "Commit and push B-Link Nova 0.9.1-dev feature branch? [y/N] " answer
case "$answer" in y|Y|yes|YES) ;; *) echo "Cancelled. Nothing pushed."; exit 0;; esac

git commit -m "B-Link Nova 0.9.1 Android and desktop stability fixes"
git push -u origin "$BRANCH_NAME"
printf '\nFeature branch pushed. Open a Pull Request from this branch into main, then review Android and desktop CI.\n'
echo "This script publishes source only; it does not build/install an APK or desktop installer."
