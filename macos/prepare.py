from pathlib import Path
import re,hashlib,subprocess,shutil
b=Path('build')
j=b/'jars'
c=b/'classes'
for folder in (j,c):
    folder.mkdir(parents=True,exist_ok=True)
    if folder.is_symlink(): raise RuntimeError(folder)
for folder,pattern in [(j,'Conduit.jar'),(c,'**/*.class')]:
    for generated in folder.glob(pattern): generated.unlink()
for name,url,digest in re.findall(r'^Get-Dependency (\S+) (https://repo.maven.apache.org/\S+) ([A-F0-9]{64})',Path('../windows/build.ps1').read_text(),re.M):
    f=j/name
    if not f.exists():subprocess.run(['curl','-fsSL','--retry','2',url,'-o',f],check=True)
    if hashlib.sha256(f.read_bytes()).hexdigest()!=digest.lower(): raise RuntimeError('Checksum failed for '+name)
for f in ('earth.dat','coast.dat','m17.tsv'):shutil.copy('../android/assets/'+f,c)
for f in ('../android/artwork/Conduit-logo-dark.svg','../windows/borders.dat','../windows/cities.dat','../windows/GEONAMES.txt','../ios/Source/Art.xcassets/AppIcon.appiconset/icon.png'):shutil.copy(f,c)
(c/'build.txt').write_text((Path('VERSION').read_text().strip()))
