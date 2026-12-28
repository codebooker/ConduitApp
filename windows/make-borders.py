"""Regenerate borders.dat using Natural Earth 1:50m GeoJSON. No runtime download."""
import json
from pathlib import Path
from struct import pack
from urllib.request import urlopen
from gzip import compress

base = "https://raw.githubusercontent.com/nvkelso/natural-earth-vector/master/geojson/ne_50m_"
output = bytearray()
for layer in ("coastline", "admin_0_boundary_lines_land", "admin_1_states_provinces_lines"):
    with urlopen(base + layer + ".geojson", timeout=30) as source:
        features = json.load(source)["features"]
    lines = []
    for feature in features:
        if layer.startswith("admin_1") and feature["properties"]["ADM0_A3"] != "USA":
            continue
        geom = feature["geometry"]
        paths = geom["coordinates"]
        for line in ([paths] if geom["type"] == "LineString" else paths):
            lines.append(line)
    output.extend(pack(">I", len(lines)))
    for line in lines:
        output.extend(pack(">I", len(line)))
        for lon, lat in line:
            output.extend(pack(">ff", lat, lon))
Path(__file__).with_name("borders.dat").write_bytes(compress(output, mtime=0))
