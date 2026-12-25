"""Assemble the universal jar from a patched NeoForge client and the WebView2 SDK."""
import os, sys, json, subprocess, hashlib, shutil, tempfile, urllib.request, zipfile
from pathlib import Path
ROOT = Path(__file__).resolve().parent
CLIENT = Path(os.environ.get("KINO_CLIENT",ROOT.parent/".dev/clientcheck")).resolve()
LIBS = CLIENT/"libraries"
CP = os.pathsep.join(str(f) for f in LIBS.rglob("*.jar") if "installertools" not in f.parts)
DEV = ROOT/".dev"
OUT = ROOT/"mods/KinoCraft-26.4-0.5.9.jar"
VERSION = "1.0.3537.50"
SHA = "5ea526bbd728adda0da4d31219267e96460494a427e4894c4e09d9f320f4b9aa"
def compile_sources(src,dest,cp=CP):
    dest.mkdir(parents=True,exist_ok=True)
    subprocess.run(["javac","-proc:none","-J-Duser.language=en","-encoding","UTF-8","--release","25","-cp",cp,"-d",str(dest),*map(str,sorted(src.rglob("*.java")))],check=True)
def browser(out,video=False):
    out.mkdir(parents=True,exist_ok=True)
    sdk = DEV/"sdk.nupkg"
    if not sdk.exists():
        urllib.request.urlretrieve(f"https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/{VERSION}/microsoft.web.webview2.{VERSION}.nupkg",sdk)
    assert hashlib.sha256(sdk.read_bytes()).hexdigest()==SHA
    dlls = ["Microsoft.Web.WebView2.Core.dll","Microsoft.Web.WebView2.WinForms.dll"]
    with zipfile.ZipFile(sdk) as z:
        for name in ["LICENSE.txt","NOTICE.txt","runtimes/win-x64/native/WebView2Loader.dll",*["lib/net462/"+d for d in dlls]]:
            (out/Path(name).name).write_bytes(z.read(name))
    subprocess.run([os.environ['WINDIR']+r"\Microsoft.NET\Framework64\v4.0.30319\csc.exe","/nologo","/optimize+","/target:winexe","/platform:x64","/codepage:65001","/out:KinoHost.exe","/r:System.Windows.Forms.dll","/r:System.Drawing.dll","/r:System.Web.Extensions.dll",*["/r:"+d for d in dlls],"/resource:"+str(ROOT/"host/demo.mp4")+",demo.mp4","/resource:"+str(ROOT/"host/media.js")+",media.js",str(ROOT/"host/KinoHost.cs")],cwd=out,check=True)
    helpers=["KinoHost.exe","WebView2Loader.dll",*dlls]
    if video:
        from native.compile import compile_worker,AMF,VPL,OPUS
        shutil.copyfile(compile_worker(),out/"KinoVideo.exe")
        shutil.copyfile(ROOT/"native/NVIDIA-header-license.txt",out/"NVIDIA-header-license.txt")
        for path,name in [(AMF/'LICENSE.txt','AMF'),(VPL/'LICENSE','oneVPL'),(VPL/'third-party-programs.txt','oneVPL-notices'),(OPUS/'COPYING','Opus')]:
            shutil.copyfile(path,out/(name+'-license.txt'))
        helpers.append("KinoVideo.exe")
    (out/"files.sha256").write_text(''.join(hashlib.sha256((out/n).read_bytes()).hexdigest()+' '+n+'\n' for n in helpers),encoding='ascii')
def build():
    if not (LIBS/"net/neoforged/minecraft-client-patched/26.4.0.34-beta").is_dir():
        raise SystemExit("Set KINO_CLIENT to the NeoForge 26.4.0.34-beta client containing libraries")
    OUT.parent.mkdir(exist_ok=True)
    DEV.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=DEV) as tmp:
        classes = Path(tmp)/"classes"
        compile_sources(ROOT/"src",classes)
        browser(classes/"kinocraft-win",video=True)
        jar = Path(tmp)/OUT.name
        with zipfile.ZipFile(jar,"w",zipfile.ZIP_DEFLATED,compresslevel=9) as z:
            z.writestr("META-INF/MANIFEST.MF","Manifest-Version: 1.0\r\nFMLModType: MOD\r\n\r\n")
            for tree in (classes, ROOT/"resources"):
                for f in sorted(tree.rglob("*")):
                    if f.is_file():
                        if f.suffix==".json":json.loads(f.read_text(encoding="utf-8-sig"))
                        z.write(f,f.relative_to(tree).as_posix())
        with zipfile.ZipFile(jar) as z:
            assert z.testzip() is None and "META-INF/neoforge.mods.toml" in z.namelist()
        jar.replace(OUT)
        print(OUT, OUT.stat().st_size)
if __name__=="__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    if "--cp" in sys.argv: print(CP)
    elif "--browser" in sys.argv: browser(DEV/"host")
    else: build()


