#!/usr/bin/env sh
# ==============================================================================
# Graphite CLI Installer & Web Launcher (graphite.sh)
# Usage:
#   curl -fsSL http://localhost:8080/graphite.sh | sh
#   sh graphite.sh [install|download|web|info]
# ==============================================================================
set -eu

REPO="ayushmanchakraborty254-create/Graphite"
APK_URL="https://github.com/${REPO}/releases/latest/download/Graphite-v1.0.0.apk"
VERSION_URL="https://github.com/${REPO}/releases/latest/download/version.json"
OUT_APK="Graphite-v1.0.0.apk"
CMD="${1:-info}"

printf "\033[1;33mGraphite\033[0m — Distraction-free Notes, Fountain Pen Ink & PDF Reader\n"

fetch_version() {
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL "${VERSION_URL}" 2>/dev/null || true
  elif command -v wget >/dev/null 2>&1; then
    wget -qO- "${VERSION_URL}" 2>/dev/null || true
  fi
}

download_apk() {
  printf "Downloading latest Graphite APK...\n"
  if command -v curl >/dev/null 2>&1; then
    curl -fL --progress-bar "${APK_URL}" -o "${OUT_APK}"
  elif command -v wget >/dev/null 2>&1; then
    wget -q --show-progress "${APK_URL}" -O "${OUT_APK}"
  else
    printf "Error: neither curl nor wget is installed.\n" >&2
    exit 1
  fi
  printf "Saved -> %s\n" "${OUT_APK}"
}

case "${CMD}" in
  download)
    download_apk
    ;;
  install)
    if ! command -v adb >/dev/null 2>&1; then
      printf "Error: adb not found in PATH. Downloading APK only...\n"
      download_apk
      exit 0
    fi
    download_apk
    printf "Installing onto connected Android tablet/phone via ADB...\n"
    adb install -r "${OUT_APK}"
    printf "Installed Graphite successfully!\n"
    ;;
  web)
    SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
    if command -v node >/dev/null 2>&1 && [ -f "${SCRIPT_DIR}/server.mjs" ]; then
      exec node "${SCRIPT_DIR}/server.mjs"
    elif command -v python3 >/dev/null 2>&1; then
      exec python3 -m http.server 8080 --directory "${SCRIPT_DIR}"
    else
      printf "Install Node.js or Python 3 to serve Graphite Web on localhost:8080.\n" >&2
      exit 1
    fi
    ;;
  info|*)
    META=$(fetch_version)
    printf "Repository : https://github.com/%s\n" "${REPO}"
    printf "APK URL    : %s\n" "${APK_URL}"
    if [ -n "${META}" ]; then
      printf "Release    : %s\n" "${META}"
    fi
    printf "\nCommands:\n"
    printf "  sh graphite.sh download   Download latest APK\n"
    printf "  sh graphite.sh install    Download & ADB-install onto Android device\n"
    printf "  sh graphite.sh web        Serve Graphite Web on http://localhost:8080\n"
    ;;
esac
