#!/usr/bin/env bash
# Run from the consumer root. These files are disposable test inputs only.
set -euo pipefail
mkdir -p build/paper-e2e
cd build/paper-e2e

fetch() {
  local name=$1 sha=$2 url=$3
  if [[ -f "$name.jar" ]] && echo "$sha  $name.jar" | shasum -a 256 -c -; then return; fi
  curl -fsSL --retry 3 --connect-timeout 20 --max-time 150 \
    -A 'RusCrafting-CI/1.0 (https://github.com/alexey-va/arc-core)' -o "$name.jar.part" "$url"
  echo "$sha  $name.jar.part" | shasum -a 256 -c -
  mv "$name.jar.part" "$name.jar"
}

paper=7b1ede07ecd07adea3b6fa1f6438a4e05c9ad7884306f9f91529e702be66c425
fetch paper "$paper" "https://fill-data.papermc.io/v1/objects/$paper/paper-26.3-277.jar"
if [[ "${PAPER_E2E_PAPER_ONLY:-false}" == true ]]; then exit 0; fi
fetch PacketEvents 7574f06ce5bbe2fc6c342c220465eeba4bae95b1aa9765d7ae2c636f370ddd53 \
  https://github.com/retrooper/packetevents/releases/download/v2.15.1/packetevents-spigot-2.15.1.jar
fetch ArcCore d1498779d74425d7569772d890e737e5f1139813effca7ad1693aba7d3984657 \
  https://repo.rus-crafting.ru/grocermc/ru/ruscrafting/ArcCore/0.1.33/ArcCore-0.1.33.jar
if [[ "${PAPER_E2E_ARC:-true}" == true ]]; then
  fetch ARC b29f983f62fb783e80612f476d60af11b50870ea4bbc0895c92a9b73b78a02f3 \
    https://repo.rus-crafting.ru/grocermc/ru/ruscrafting/ARC/1.4.657/ARC-1.4.657.jar
fi
if [[ "${PAPER_E2E_REDIS_ECONOMY:-false}" == true ]]; then
  fetch rediseconomy-4.5.12 7ccd1c5fbc43ab1a3345f4c9705b71aa39fbbbd457647c1808629bc86884e51f \
    https://repo.rus-crafting.ru/grocermc/ru/ruscrafting/thirdparty/rediseconomy/4.5.12/rediseconomy-4.5.12.jar
fi
