"""Build the small x64 stream worker with MSVC, the Windows SDK, and the NVENC API header."""
import os, subprocess as sp, hashlib, urllib.request, winreg
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
CACHE=ROOT/'.dev'/'native'
API='https://raw.githubusercontent.com/FFmpeg/nv-codec-headers/n12.1.14.0/include/ffnvcodec/nvEncodeAPI.h'
DIGEST='dbdaa8bcbc2b9325bd24bc68b36170a8432411518040e8d4c8421608cf217425'
def version(p):return tuple(map(int,p.name.split('.')))
import tarfile, shutil
VPL=CACHE/'libvpl-2.16.0'
AMF=CACHE/'AMF-1.4.36'
OPUS=CACHE/'opus-1.6.1'
def fetch(name,url,sha,root,prefix=None):
    f=CACHE/name
    if not f.exists():
        temp=f.with_suffix('.partial')
        urllib.request.urlretrieve(url,temp)
        temp.replace(f)
    if hashlib.sha256(f.read_bytes()).hexdigest()!=sha:raise ValueError(name+' checksum mismatch')
    if not (root/'.ready').exists():
        with tarfile.open(f) as tar:
            for m in tar:
                if m.isfile() and m.name.startswith(root.name+'/') and (prefix is None or m.name.startswith(root.name+'/'+prefix) or m.name==root.name+'/LICENSE.txt'):
                    tar.extract(m,CACHE,filter='data')
        (root/'.ready').touch()
def tools() :
    vswhere=Path(os.environ['ProgramFiles(x86)'])/'Microsoft Visual Studio/Installer/vswhere.exe'
    vs=Path(sp.check_output([vswhere,'-latest','-products','*','-requires','Microsoft.VisualStudio.Component.VC.Tools.x86.x64','-property','installationPath','-utf8']).decode('utf-8-sig').strip())
    vc=max((vs/'VC/Tools/MSVC').glob('14.*'),key=version)
    with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE,r'SOFTWARE\Microsoft\Windows Kits\Installed Roots') as k:
        kits=Path(winreg.QueryValueEx(k,'KitsRoot10')[0])
    inc=max((kits/'Include').glob('10.*'),key=version)
    lib=kits/'Lib'/inc.name
    includes=[CACHE,vc/'include',inc/'ucrt',inc/'um',inc/'shared',inc/'winrt',inc/'cppwinrt',AMF/'amf/public/include',OPUS/'include',VPL/'api']
    libs=[vc/'lib/x64',lib/'um/x64',lib/'ucrt/x64']
    return vs,vc,inc,includes,libs
def dependencies():
    CACHE.mkdir(parents=True,exist_ok=True)
    fetch('amf.tgz','https://codeload.github.com/GPUOpen-LibrariesAndSDKs/AMF/tar.gz/refs/tags/v1.4.36','240a42033babc7920e5476506d5ac0c5628f67908833168e746406808d0ef146',AMF,'amf/public/include/')
    fetch('vpl.tgz','https://codeload.github.com/intel/libvpl/tar.gz/refs/tags/v2.16.0','d60931937426130ddad9f1975c010543f0da99e67edb1c6070656b7947f633b6',VPL)
    fetch('opus-1.6.1.tar.gz','https://downloads.xiph.org/releases/opus/opus-1.6.1.tar.gz','6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1',OPUS)
    vs,vc,inc,includes,libs=tools()
    for folder,work in [(OPUS,CACHE/'libopus'),(VPL,CACHE/'vplstatic')]:
        if (work/('opus.lib' if folder==OPUS else 'vpl.lib')).is_file():continue
        sdk=inc.parent.parent/'bin'/inc.name/'x64'
        cm=vs/'Common7/IDE/CommonExtensions/Microsoft/CMake'
        env=dict(os.environ)
        env.update(PATH=os.pathsep.join(map(str,[vc/'bin/Hostx64/x64',sdk,cm/'Ninja',env['PATH']])),INCLUDE=os.pathsep.join(map(str,includes)),LIB=os.pathsep.join(map(str,libs)))
        cmake=cm/'CMake/bin/cmake.exe'
        if folder==VPL:
            sp.run([cmake,'-S',VPL,'-B',work,'-G','Ninja','-DCMAKE_BUILD_TYPE=Release','-DBUILD_SHARED_LIBS=OFF','-DUSE_MSVC_STATIC_RUNTIME=ON','-DCMAKE_POLICY_DEFAULT_CMP0091=NEW','-DCMAKE_CXX_FLAGS_RELEASE=/MT /O2 /DNDEBUG','-DBUILD_TESTS=OFF'],check=True,env=env)
            sp.run([cmake,'--build',work,'-j','6'],check=True,env=env)
            continue
        sp.run([cmake,'-S',OPUS,'-B',work,'-G','Ninja','-DCMAKE_BUILD_TYPE=Release','-DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded','-DOPUS_STATIC_RUNTIME=ON','-DOPUS_BUILD_TESTING=OFF','-DOPUS_BUILD_PROGRAMS=OFF','-DOPUS_INSTALL_PKG_CONFIG_MODULE=OFF','-DOPUS_INSTALL_CMAKE_CONFIG_MODULE=OFF'],check=True,env=env)
        sp.run([cmake,'--build',work,'--target','opus','-j','6'],check=True,env=env)
def compile_worker():
    CACHE.mkdir(parents=True,exist_ok=True)
    hdr=CACHE/'nvEncodeAPI.h'
    if not hdr.is_file():urllib.request.urlretrieve(API,hdr)
    if hashlib.sha256(hdr.read_bytes()).hexdigest()!=DIGEST:raise RuntimeError('NVENC header hash mismatch')
    dependencies()
    vs,vc,inc,includes,libs=tools()
    exe=CACHE/'KinoVideo.exe'
    sp.run([vc/'bin/Hostx64/x64/cl.exe','/nologo','/std:c++20','/O2','/MT','/EHsc','/utf-8','/guard:cf','/DWIN32_LEAN_AND_MEAN','/DNOMINMAX',*['/I'+str(i) for i in includes],ROOT/'native/video.cpp','/link','/OUT:'+str(exe),'/SUBSYSTEM:WINDOWS','/DYNAMICBASE','/NXCOMPAT','/guard:cf',*['/LIBPATH:'+str(i) for i in libs],'mfplat.lib','mf.lib','mfuuid.lib','wmcodecdspuuid.lib','ole32.lib','oleaut32.lib','strmiids.lib','d3d11.lib','dxgi.lib','shell32.lib','user32.lib','windowsapp.lib','d3dcompiler.lib',*[CACHE/'libopus/opus.lib',CACHE/'vplstatic/vpl.lib','advapi32.lib','cfgmgr32.lib','version.lib','setupapi.lib','winmm.lib']],cwd=CACHE,check=True)
    return exe
if __name__=='__main__': print(compile_worker())
