"""Build the display-only city index from the GeoNames files in GEONAMES.txt."""
import gzip, sys, unicodedata, zipfile
from pathlib import Path

root = Path(sys.argv[1])
def key(value):
    return ''.join(c for c in unicodedata.normalize('NFKD', value).lower() if c.isalnum())

countries = {'uk':'GB', 'unitedstatesofamerica':'US'}
for line in (root/'countryInfo.txt').read_text(encoding='utf8').splitlines():
    if not line or line.startswith('#'):
        continue
    iso, three, _, _, name, *_ = line.split('\t')
    for alias in (iso, three, name):
        countries[key(alias)] = iso

regions = {}
for line in (root/'admin1CodesASCII.txt').read_text(encoding='utf8').splitlines():
    code, name, ascii_name, _ = line.split('\t')
    regions[code] = {key(name), key(ascii_name)}

rows = []
with zipfile.ZipFile(root/'cities500.zip') as archive, archive.open('cities500.txt') as cities:
    for line in cities:
        f = line.decode().split('\t')
        if f[6] != 'P' or f[7] in ('PPLH','PPLQ','PPLW'):
            continue
        country, region = f[8], f[10]
        for name in sorted({key(f[1]),key(f[2])} - {''}):
            rows.append(f'{country}/{name}\t{region}\t{f[4]}\t{f[5]}\n')

with gzip.GzipFile('cities.dat','wb',mtime=0) as out:
    for alias, code in sorted(countries.items()):
        out.write(f'C\t{alias}\t{code}\n'.encode())
    for code, aliases in sorted(regions.items()):
        out.write(('R\t'+code+'\t'+'|'.join(sorted(aliases))+'\n').encode())
    for row in sorted(rows, key=lambda s:s.encode('utf-16-be')):
        out.write(row.encode())
