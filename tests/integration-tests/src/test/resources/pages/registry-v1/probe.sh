#!/usr/bin/env bash
# Test only (#1349 A1): builds the strict format-1 image from a compatible one and runs the same offline probe in both.
#   probe.sh <compatible-image> <tag-for-the-format-1-image>
# Each image must read its own format and refuse the other's, so a refusal is the format's and not a broken image's.
set -euo pipefail

compatible=${1:?compatible image}
strict=${2:?tag for the format-1 image}
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
golden=$here/../registry-v2/both.json
failed=0

docker build --quiet --build-arg "COMPATIBLE_IMAGE=$compatible" -t "$strict" "$here" >/dev/null
echo "compatible $(docker image inspect --format '{{.Id}}' "$compatible")"
echo "format-1   $(docker image inspect --format '{{.Id}}' "$strict")"
same() { # <name> <compatible value> <format-1 value>
  if [[ -n "$2" && "$2" == "$3" ]]; then echo "ok  same $1"; else echo "RED $1 differs"; failed=1; fi
}

for field in .Config.Entrypoint .Config.Env .Config.User .Config.Healthcheck; do
  same "$field" "$(docker image inspect --format "{{json $field}}" "$compatible")" "$(docker image inspect --format "{{json $field}}" "$strict")"
done
# The application jar carries the design inventory and the witness floors.
jar() { docker run --rm --network none --entrypoint sha256sum "$1" /app/datapipelines.jar; }
same "application jar" "$(jar "$compatible")" "$(jar "$strict")"

probe() { # <image> <file>
  docker run --rm --network none --read-only --tmpfs /tmp -v "$2:/registry/registry.json:ro" --entrypoint java "$1" \
    -Dloader.main=co.datapipelines.pages.RegistryAdmissionMain -cp /app/datapipelines.jar \
    org.springframework.boot.loader.launch.PropertiesLauncher /registry/registry.json
}

expect() { # <exit> <name> <image> <file>
  local code=0
  probe "$3" "$4" || code=$?
  if [[ $code == "$1" ]]; then echo "ok  exit=$code $2"; else echo "RED exit=$code (expected $1) $2"; failed=1; fi
}

for name in current detached interrupted retired successor; do
  expect 0 "format-1 image, format-1 $name" "$strict" "$here/$name.json"
  expect 1 "compatible image, format-1 $name" "$compatible" "$here/$name.json"
done
expect 1 "format-1 image as a proposed join, format-2 registry" "$strict" "$golden"
expect 1 "format-1 image as the rollback image, format-2 registry" "$strict" "$golden"
expect 0 "compatible image, format-2 registry" "$compatible" "$golden"
exit "$failed"
