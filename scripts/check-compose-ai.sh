#!/bin/sh
# Render the source deployment plus the optional loopback mapping. No daemon,
# build, pull, listener or volume is created.
set -eu
cd "$(dirname "$0")/.."
sh scripts/check-compose.sh
unset COMPOSE_FILE COMPOSE_PROJECT_NAME COMPOSE_PROFILES FERRY_IMAGE FERRY_HOST_IP FERRY_PORT FERRY_LISTEN_HOST FERRY_TRUSTED_ORIGIN
model() {
    FERRY_HOST_IP=192.168.1.20 docker compose --env-file .env.example -p ferry-contract "$@" config --format json
}
lan=$(model -f compose.yaml -f compose.build.yaml)
ai=$(model -f compose.yaml -f compose.build.yaml -f compose.ai-loopback.yaml)
jq -en --argjson lan "$lan" --argjson ai "$ai" '
    ($ai.services.ferry.ports | length == 2
        and (map(.host_ip) | sort) == ["127.0.0.1", "192.168.1.20"]
        and all(.[]; .published == "42817" and .target == 42817)) and
    (($ai | del(.services.ferry.ports)) == ($lan | del(.services.ferry.ports)))
' >/dev/null || { echo 'AI loopback overlay changed more than the two Ferry port mappings' >&2; exit 1; }
echo 'AI loopback Compose contract passed'
