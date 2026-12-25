# Building the 26.2 profile

Start with a checkout of this branch. Run the commands from the repository root. This profile overlays the official 26.2 release so the unchanged Java classes, generated layouts and runtime libraries match the original. It does not write into a Minecraft installation.

## Inputs

* Python 3.11 or newer, JDK 26 with `JAVA_HOME` set and Slang 2026.14 with `slangc` on PATH. The Java target is release 25.
* [Horizon 3.2.0-alpha.9 Fabric 26.2](https://github.com/West68/Caustica-Horizon/releases/download/3.2.0-alpha.9/Caustica-Horizon-26.2-fabric-3.2.0-alpha.9.jar). The build checks its SHA-256 against `71c6a70b07fb37b70e92261845c935a1d9d6d601c7119804025a3e2cd40beb80`.
* The 26.2 client JAR and a UTF-8 classpath file with one absolute library JAR path per line. Use the resolved client libraries for a Fabric 26.2 launch, including Loader, Sponge Mixin, ASM 9.10.1, LWJGL Vulkan and JOML. Keep the client and mods separate. Only library filenames belong in this file. Never paste the launch command or account data.
* A mod dependency directory containing Fabric API and the external mods for the chosen modules. Nested JARs in `META-INF/jars` are read automatically. The renderer uses Physics Mod Pro v188k for 26.2 and Spatial GUI 1.11.4. The Voxy bridge also uses Voxy 0.2.19-beta and Sodium 0.9.2. The Aeronautics bridge uses Aeronautics 1.3.2-port.1, Sable 2.0.6-port.2 and their dependencies. The release was tested with Fabric API 0.161.0+26.2 and Loader 0.19.5.
* For MFG, use an x64 Visual Studio developer shell with MSVC 14.44, the Windows SDK 10.0.26100 and [NVIDIA DLSS SDK headers](https://github.com/NVIDIA/DLSS/tree/main/include). Set `NGX_INCLUDE` to the directory holding `nvsdk_ngx_defs.h` and `nvsdk_ngx_params.h`. The add-on itself is needed at runtime only.

## Compile

The paths below are examples for a local dependency directory. The working directory should be the root of this checkout.

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-26'
$env:NGX_INCLUDE = (Resolve-Path .\deps\DLSS\include).Path
python horizon-26.2/build.py --base deps/Caustica-Horizon-26.2-fabric-3.2.0-alpha.9.jar --client deps/client.jar --classpath deps/classpath.txt --mods deps/mods --probe
```

The four JARs and optional GPU probe are written to `horizon-26.2/build`. Use `--modules mfg` to build the camera bridge alone or `--modules renderer voxy` to skip the Windows native component. Omit `--probe` for a normal build. The build tool creates compile-time copies of four client class definitions with the Fabric interfaces and field access used by the renderer. These client definitions stay in a temporary directory.

The renderer compiles 17 shader variants from the modified Slang files over the upstream shader tree. MFG compiles two Vulkan kernels and embeds the precompiled D3D12 edge kernel. Its native host and parameter code are adapted from [MFG Unlock 1.13.0](https://github.com/mavismmg/MFGAdaUnlock-RenoDx/tree/1.13.0). The bridge uses the installed add-on and checks the NVIDIA runtime signature. The input JAR must be the exact original for both the full and partial builds.

## Verify

The tests use Python with NumPy. The second test requires the Windows probe built above and a local runtime directory with `renodx-mfgunlock.addon64`, `MFGAdaUnlock.ini` and `FrameWarp/nvngx_latewarp.dll`. Use the default 2-degree limit and disable debug tint.

```powershell
python horizon-26.2/tests/check_projection.py
python horizon-26.2/tests/check_edges.py horizon-26.2/build/EdgeProbe.exe .\runtime
```

The probe uses a synthetic 1920×1080 pattern and 960×540 depth. It checks the exposed outer strip including the top-right corner in eight turns and an idle pose. It does not capture physical input latency. In-game verification uses a separate Fabric instance with 12 chunks, first person, HUD, raw input, SDR, NGX and DLSS-G 3×. Check for both `NGX 15 evaluated` and `simultaneous Frame Warp + DLSS-G 3x` during motion. The Streamline counters should indicate three presentations and two generated frames per submission.

## Source and release provenance

The profile includes the Java changes, renderer shaders, localization, mixins, MFG C++ host, GPU tests and both companion integrations. Selected Java files for older renderer patches and the two companion modules were recovered from locally modified JARs using Vineflower and corrected for recompilation. They can differ in local variable names, compiler-generated members and bytecode. The release preserves the existing tested runtime versions of those three modules. The MFG JAR is rebuilt without the local debug database path. The stable local backup is separate. SHA256SUMS covers the downloadable release artifacts, not arbitrary developer builds.
