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
fetch ViaVersion 89272f936bc2248a0329a35962f1d8ef56ce0fb4f1bab203ecb6145502f4dc00 \
  https://github.com/ViaVersion/ViaVersion/releases/download/5.13.2/ViaVersion-5.13.2.jar
fetch ViaBackwards 5fa205c1fc9d2c87553bae9ef6f97a1519f4c17c71b5438ae58a46ac0e600dc0 \
  https://github.com/ViaVersion/ViaBackwards/releases/download/5.13.2/ViaBackwards-5.13.2.jar
fetch PacketEvents 7574f06ce5bbe2fc6c342c220465eeba4bae95b1aa9765d7ae2c636f370ddd53 \
  https://github.com/retrooper/packetevents/releases/download/v2.15.1/packetevents-spigot-2.15.1.jar
fetch ArcCore d1498779d74425d7569772d890e737e5f1139813effca7ad1693aba7d3984657 \
  https://repo.rus-crafting.ru/grocermc/ru/ruscrafting/ArcCore/0.1.33/ArcCore-0.1.33.jar
if [[ "${PAPER_E2E_ARC:-true}" == true ]]; then
  fetch ARC d9b2e732244b835fd58bf60c8d77db92e9c20ce326c8c3b906ace47a4cb45a40 \
    https://repo.rus-crafting.ru/grocermc/ru/ruscrafting/ARC/1.4.654/ARC-1.4.654.jar
fi
