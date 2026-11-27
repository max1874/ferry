#!/bin/sh
# Render the models only: no daemon, pulls, builds, ports or volumes needed.
set -eu
cd "$(dirname "$0")/.."
unset COMPOSE_FILE FERRY_HOST_IP FERRY_PORT FERRY_LISTEN_HOST FERRY_TRUSTED_ORIGIN
export FERRY_IMAGE=invalid.example/unrelated/ferry:stale

model() {
    docker compose --env-file .env.example -p ferry-contract "$@" config --format json
}
checkout=$(model)
legacy=$(model -f compose.yaml -f compose.build.yaml)
release=$(model -f deploy/upstream-release/compose.yaml)

jq -en --argjson src "$checkout" --argjson legacy "$legacy" --argjson rel "$release" --arg root "$(pwd)" '
    def runtime: .services.ferry |= del(.build, .image, .pull_policy);
    $src == $legacy and
    ($src.services.ferry | .build.context == $root and .image == "xalalau/ferry:local" and .pull_policy == "never"
        and (.ports | length == 1 and .[0].host_ip == "127.0.0.1" and .[0].published == "42817")
        and (.volumes | any(.type == "volume" and .source == "ferry-data" and .target == "/data"))) and
    $src.volumes["ferry-data"].name == "ferry-contract_ferry-data" and
    ($rel.services.ferry | .image == env.FERRY_IMAGE and .build == null) and
    (($src | runtime) == ($rel | runtime))
' >/dev/null || { echo 'checkout, legacy override or release Compose model is incorrect' >&2; exit 1; }
echo 'Compose deployment contracts passed'
