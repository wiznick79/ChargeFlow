#!/usr/bin/env bash
# Assembles the GitHub Pages site into ./_site from site/ plus the architecture map and screenshots in docs/.
# Usage: site/build.sh [output-dir]
set -euo pipefail
cd "$(dirname "$0")/.."
out="${1:-_site}"
rm -rf "$out"
mkdir -p "$out/img"
cp site/index.html "$out/index.html"
cp docs/img/dashboard.jpg docs/images/*.png "$out/img/"
# The map links to ADRs relatively; point those at the repository instead.
sed 's|href="adr/|href="https://github.com/wiznick79/ChargeFlow/blob/main/docs/adr/|g' docs/architecture-map.html > "$out/map.html"
# Back link on the map to the tour page.
sed -i 's|<h1>ChargeFlow architecture</h1>|<h1><a href="./" style="color:inherit;text-decoration:none">ChargeFlow</a> architecture</h1>|' "$out/map.html"
touch "$out/.nojekyll"
echo "Site written to $out"
