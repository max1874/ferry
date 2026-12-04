#!/bin/sh
# Render both deployment models without starting a daemon, pulling or building.
set -eu
cd "$(dirname "$0")/.."
unset COMPOSE_FILE COMPOSE_PROJECT_NAME COMPOSE_PROFILES FERRY_IMAGE FERRY_HOST_IP FERRY_PORT FERRY_LISTEN_HOST FERRY_TRUSTED_ORIGIN
model() {
    docker compose --env-file .env.example -p ferry-contract "$@" config --format json
}
release=$(model -f compose.yaml)
checkout=$(model -f compose.yaml -f compose.build.yaml)
stale=$(FERRY_IMAGE=invalid.example/unrelated/ferry:stale model -f compose.yaml -f compose.build.yaml)
published=$(sed -n 's/^FERRY_IMAGE=//p' .env.example)
jq -en --argjson src "$checkout" --argjson stale "$stale" --argjson rel "$release" --arg root "$(pwd)" --arg published "$published" '
    def runtime: .services.ferry |= del(.build, .image, .pull_policy);
    $src == $stale and
    ($src.services.ferry | .build.context == $root and .image == "ferry:local" and .pull_policy == "never"
        and (.ports | length == 1 and .[0].host_ip == "127.0.0.1" and .[0].published == "42817")
        and (.volumes | any(.type == "volume" and .source == "ferry-data" and .target == "/data"))) and
    $src.volumes["ferry-data"].name == "ferry-contract_ferry-data" and
    ($rel.services.ferry | .image == $published and .build == null) and
    (($src | runtime) == ($rel | runtime))
' >/dev/null || { echo 'source override or published Compose model is incorrect' >&2; exit 1; }
echo 'Compose deployment contracts passed'
