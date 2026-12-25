"""Build the 26.2 profile without changing an installed game or the upstream Gradle profile."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile
from concurrent.futures import ThreadPoolExecutor

HERE = Path(__file__).resolve().parent
BASE_HASH = "71c6a70b07fb37b70e92261845c935a1d9d6d601c7119804025a3e2cd40beb80"
OUTPUT = {
    "renderer": "Caustica-Horizon-26.2-fabric-3.2.0-alpha.9-horizon.1.jar",
    "mfg": "Caustica-MFG-Vulkan-26.2-1.2.1.jar",
    "voxy": "caustica-horizon-voxy-1.10.0+mc26.2.jar",
    "aeronautics": "aeronautics-caustica-26.2-1.0.0.jar",
}


def run(args, cwd):
    subprocess.run([str(x) for x in args], cwd=cwd, check=True)


def shaders(slang, tmp, target):
    src = tmp / "shaders"
    shutil.copytree(HERE.parent / "shaders", src)
    shutil.copytree(HERE / "renderer/shaders", src, dirs_exist_ok=True)
    target.mkdir(parents=True, exist_ok=True)
    jobs = [(s,s,[]) for s in ("world.rahit","world.rchit","dh.rchit","radiance_cache_resolve.comp","optics_resolve.comp")]
    for nv in ("", "_nv", "_nv_noreorder"):
        for dh in ("", "_dh"):
            for pt in ("", "_restir"):
                flags = ["-capability", "spvShaderInvocationReorderNV" if nv else "spvShaderInvocationReorderEXT"]
                if "noreorder" in nv:
                    flags.append("-DCAUSTICA_DISABLE_REORDER=1")
                if dh:
                    flags.append("-DCAUSTICA_DH=1")
                if pt:
                    flags.append("-DCAUSTICA_RESTIR_PT=1")
                jobs.append(("world.rgen", f"world{nv}{dh}{pt}.rgen", flags))

    def compile_one(job):
        inp, out, flags = job
        run([slang,src / "world" / (inp+".slang"),"-target","spirv","-profile","spirv_1_5",
             "-matrix-layout-column-major","-warnings-as-errors","all","-warnings-disable","41012",
             "-O2",*flags,"-o",target / (out+".spv")],tmp)
    with ThreadPoolExecutor(max_workers=3) as pool:
        list(pool.map(compile_one, jobs))


def native(opts, tmp, target):
    target.mkdir(parents=True, exist_ok=True)
    src = HERE / "mfg/native"
    inc = Path(os.environ["JAVA_HOME"]).resolve() / "include"
    sdk = Path(os.environ["NGX_INCLUDE"]).resolve()
    common = ["cl.exe","/nologo","/std:c++20","/EHsc","/utf-8","/MT","/O2","/DNDEBUG"]
    run([*common,"/Fe:compile_edge.exe",src/"compile_edge.cpp","/link","d3dcompiler.lib"],tmp)
    run([tmp/"compile_edge.exe",src/"edge.hlsl"],tmp)
    libs = "kernel32 user32 shell32 ole32 uuid advapi32 d3d12 dxgi d3dcompiler version".split()
    flags = ["/W3","/permissive-","/DWIN32_LEAN_AND_MEAN","/DNOMINMAX","/DUNICODE","/D_UNICODE",
             *["/I"+str(x) for x in (tmp,src/"mfgunlock",inc,inc/"win32",sdk)]]
    link = ["/link","/OPT:REF","/OPT:ICF",*[s+".lib" for s in libs]]
    run([*common,*flags,"/LD","/Fe:CausticaMfgVk.dll",src/"bridge.cpp",*link],tmp)
    shutil.copy2(tmp/"CausticaMfgVk.dll",target)
    if opts.probe:
        run([*common,*flags,"/DPROBE","/Fe:EdgeProbe.exe",HERE/"tests/EdgeProbe.cpp",*link],tmp)
        shutil.copy2(tmp/"EdgeProbe.exe",opts.output)
    for kernel in ("turn","guides"):
        run([opts.slang,src/(kernel+".comp.slang"),"-target","spirv","-profile","spirv_1_5",
             "-O2","-o",target/(kernel+".spv")],tmp)


def classes(cp, root, dst, tmp, jdk):
    files = sorted(root.rglob("*.java"))
    args = ["-proc:none","--release","25","-encoding","UTF-8","-d",dst,"-cp",os.pathsep.join(map(str,cp)),*files]
    (tmp/"javac.args").write_text("\n".join('"'+str(a).replace("\\","/")+'"' for a in args),encoding="utf-8")
    run([jdk/"javac","@javac.args"],tmp)


def pack(dst, tree, base=None):
    files = {f.relative_to(tree).as_posix():f for f in tree.rglob("*") if f.is_file()}
    with zipfile.ZipFile(dst,"w",compression=zipfile.ZIP_DEFLATED,compresslevel=5) as z:
        if base:
            with zipfile.ZipFile(base) as b:
                for i in b.infolist():
                    if i.filename not in files:
                        z.writestr(i,b.read(i))
        for name, f in sorted(files.items()):
            z.write(f,name)
    with zipfile.ZipFile(dst) as z:
        if len(set(z.namelist())) != len(z.namelist()) or z.testzip():
            raise ValueError(f"Bad JAR: {dst}")
    print(hashlib.sha256(dst.read_bytes()).hexdigest(),dst.name,flush=True)


def build(opts, tmp):
    jdk = Path(os.environ["JAVA_HOME"]).resolve() / "bin"
    if hashlib.sha256(opts.base.read_bytes()).hexdigest() != BASE_HASH:
        raise ValueError("Expected the unmodified Horizon 3.2.0-alpha.9 Fabric 26.2 release")
    cp = [Path(s).resolve() for s in opts.classpath.read_text("utf-8-sig").splitlines() if s.strip()]
    cp = [opts.client,*cp]
    for folder in opts.mods:
        cp.extend(sorted(f.resolve() for f in folder.glob("*.jar") if "caustica" not in f.name.lower()))
    for f in cp:
        if not f.is_file():
            raise FileNotFoundError(f)
    # Include nested Fabric libraries, never extract file paths supplied by a JAR.
    for f in [opts.base,*cp]:
        if not zipfile.is_zipfile(f):
            continue
        with zipfile.ZipFile(f) as z:
            for n in z.namelist():
                if n.startswith("META-INF/jars/") and n.endswith(".jar"):
                    lib = tmp / ("dep"+str(len(cp))+".jar")
                    lib.write_bytes(z.read(n))
                    cp.append(lib)
    classes(cp,HERE/"tools",tmp/"tools",tmp,jdk)
    run([jdk/"java","-cp",os.pathsep.join(map(str,[tmp/"tools",*cp])),"CompileApi",opts.client],tmp)
    outputs = {}
    for mod in ("renderer","mfg","voxy","aeronautics"):
        if mod not in opts.modules:
            continue
        tree = tmp / mod
        shutil.copytree(HERE/mod/"resources",tree)
        base = outputs.get("renderer",opts.base)
        classes([tmp/"compile-api",base,*cp],HERE/mod/"java",tree,tmp,jdk)
        if mod == "renderer":
            shaders(opts.slang,tmp,tree/"caustica/rt")
        elif mod == "mfg":
            native(opts,tmp,tree/"native")
        for f in ("COPYING","COPYING.LESSER","LICENSE.md","THIRD_PARTY_NOTICES.md"):
            (tree/"META-INF").mkdir(exist_ok=True)
            shutil.copy2(HERE.parent/f,tree/"META-INF"/f)
        dest = opts.output/OUTPUT[mod]
        pack(tmp/dest.name,tree,opts.base if mod=="renderer" else None)
        outputs[mod] = tmp/dest.name
    for f in outputs.values():
        shutil.copy2(f,opts.output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base",type=Path,required=True)
    parser.add_argument("--client",type=Path,required=True)
    parser.add_argument("--classpath",type=Path,required=True)
    parser.add_argument("--mods",type=Path,action="append",default=[])
    parser.add_argument("--modules",nargs="+",choices=list(OUTPUT),default=list(OUTPUT))
    parser.add_argument("--output",type=Path,default=HERE/"build")
    parser.add_argument("--slang",default="slangc")
    parser.add_argument("--probe",action="store_true")
    args = parser.parse_args()
    args.client, args.base, args.output = [x.resolve() for x in (args.client,args.base,args.output)]
    args.output.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="horizon-",dir=args.output) as folder:
        build(args,Path(folder))
