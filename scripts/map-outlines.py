"""Generate offline outlines from Natural Earth public domain 1:110m data.
Pass a local copy of https://raw.githubusercontent.com/nvkelso/natural-earth-vector/master/geojson/ne_110m_admin_0_countries.geojson
"""
import json
import sys

with open(sys.argv[1]) as source, open("main/src/ui/res/raw/countries.txt", "w") as out:
    for feature in json.load(source)["features"]:
        properties = feature["properties"]
        code = properties["ISO_A2_EH"]
        geo = feature["geometry"]
        polygons = [geo["coordinates"]] if geo["type"] == "Polygon" else geo["coordinates"]
        for polygon in polygons:
            # One ring per line, in tenths of a degree. Omit Antarctica.
            if code == "AQ":
                continue
            points = [f"{round(10*x)},{round(-10*y)}" for x, y in polygon[0]]
            print(code, "M" + " ".join(points) + "Z", file=out)
