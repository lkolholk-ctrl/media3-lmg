#!/usr/bin/env python3
"""Compile complete changed classes against the shipped boundary AAR; create-only overlay.
No class from other Media3 versions is used. Keeps every other AAR/JAR entry unchanged.
"""
import argparse,hashlib,io,json,subprocess,zipfile
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--m2',type=Path,required=True);p.add_argument('--sdk',type=Path,required=True);p.add_argument('--cache',type=Path,required=True);p.add_argument('--out',type=Path,required=True);a=p.parse_args()
a.out.mkdir(parents=True,exist_ok=False)
root=Path(__file__).resolve().parents[1];base=a.m2/'com/liquidmusicglass/media3'
original=base/'media3-exoplayer/1.5.1-lmg30-boundary3/media3-exoplayer-1.5.1-lmg30-boundary3.aar'
assert hashlib.sha256(original.read_bytes()).hexdigest()=='b5cb61077a37fceacc8424fc2bc546df9177dd204a9a5bcd0b396e09fe3b8cbb'
cp=[]
for i,aar in enumerate([original]+sorted(base.glob('*/1.5.1-lmg30/*.aar'))):
 if aar.parent.parent.name=='media3-exoplayer' and aar!=original:continue
 with zipfile.ZipFile(aar) as z:
  if 'classes.jar' in z.namelist():
   f=a.out/f'dep-{i}.jar';f.write_bytes(z.read('classes.jar'));cp.append(f)
cp.append(a.sdk/'platforms/android-35/android.jar')
# Third-party dependencies only. Media3 classes always come from the pinned local AARs above.
for group in a.cache.iterdir():
 if group.is_dir() and not ('media3' in group.name or 'liquidmusic' in group.name):
  cp+=sorted(group.glob('*/*/*/*.jar'))
classes=a.out/'compiled';classes.mkdir()
sources=[root/'libraries/exoplayer/src/main/java/androidx/media3/exoplayer'/name for name in ['ExoPlayerImplInternal.java','PlayerAudioFadeControl.java']]
args=['-source','8','-target','8','-Xlint:-options','-encoding','UTF-8','-proc:none','-sourcepath',str(a.out/'empty-sourcepath'),'-classpath',':'.join(map(str,cp)),'-d',str(classes)]+list(map(str,sources))
(a.out/'javac.args').write_text('\n'.join('"'+v+'"' for v in args))
r=subprocess.run(['javac','@'+str(a.out/'javac.args')],text=True,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
(a.out/'compile.log').write_text(r.stdout);print(r.stdout)
if r.returncode:raise SystemExit(r.returncode)
prefixes=['androidx/media3/exoplayer/'+n for n in ['ExoPlayerImplInternal','PlayerAudioFadeControl']]
def replaced(name):return any(name==p+'.class' or name.startswith(p+'$') for p in prefixes)
with zipfile.ZipFile(original) as aar:
 old=aar.read('classes.jar');jar=io.BytesIO()
 with zipfile.ZipFile(io.BytesIO(old)) as src,zipfile.ZipFile(jar,'w',zipfile.ZIP_DEFLATED) as dst:
  for entry in src.infolist():
   if not replaced(entry.filename):dst.writestr(entry,src.read(entry))
  for f in sorted(classes.rglob('*.class')):dst.write(f,f.relative_to(classes).as_posix())
 with zipfile.ZipFile(a.out/'media3-exoplayer-fixed.aar','x',zipfile.ZIP_DEFLATED) as dst:
  for entry in aar.infolist():dst.writestr(entry,jar.getvalue() if entry.filename=='classes.jar' else aar.read(entry))
(a.out/'classes.jar').write_bytes(jar.getvalue())
(a.out/'build-provenance.json').write_text(json.dumps({'baseSha256':hashlib.sha256(original.read_bytes()).hexdigest(),'aarSha256':hashlib.sha256((a.out/'media3-exoplayer-fixed.aar').read_bytes()).hexdigest(),'sourceSha256':{str(f.relative_to(root)):hashlib.sha256(f.read_bytes()).hexdigest() for f in sources},'replacedClasses':[str(f.relative_to(classes)) for f in sorted(classes.rglob('*.class'))]},indent=2))
print(a.out/'media3-exoplayer-fixed.aar')
