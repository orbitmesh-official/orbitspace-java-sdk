#!/bin/sh
set -eu
umask 077
sdk=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd -P)
cache=${ORBITSPACE_MAVEN_REPOSITORY:-${XDG_CACHE_HOME:-$HOME/.cache}/orbitspace-maven/repository}
mkdir -p "$cache"
cd "$sdk"
export MAVEN_OPTS=${MAVEN_OPTS:--Xmx768m}
exec mvn -B -ntp --global-settings "$sdk/scripts/settings-ci.xml" \
  -Dmaven.wagon.http.connectionTimeout=15000 -Dmaven.wagon.rto=30000 -Dmaven.wagon.http.retryHandler.count=2 \
  "-Dmaven.repo.local=$cache" "$@"
