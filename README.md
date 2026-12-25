# Caustica Horizon · Fabric 26.2 · MFG Vulkan 1.2.1

**[Скачать JAR / Download](https://github.com/X2XMTUCI/Caustica/releases/tag/horizon-26.2-mfg-1.2.1)** · [Установка и настройка / Setup](horizon-26.2/README.md) · [Build from source](horizon-26.2/BUILD.md)

Ветка для Minecraft 26.2 с Vulkan, Frame Warp и генерацией DLSS-G. В релизе есть основной рендерер и отдельные мосты для MFG Unlock, Voxy и Aeronautics.

This community profile is based on [West68/Caustica-Horizon 3.2.0-alpha.9](https://github.com/West68/Caustica-Horizon/tree/505a852fefbd5c6c77fb646cd3bdadc7c9649d1a). Its renderer changes, native bridge, optional integrations and build instructions live in [horizon-26.2](horizon-26.2). The original project documentation follows.

---

# Caustica Horizon

An enhanced fork of [Caustica](https://github.com/ComfyFluffy/Caustica) by ComfyFluffy — a Vulkan hardware
path-traced renderer for Minecraft **26.2 / 26.3 / 26.4** (plus an offline **Forge 1.20.1** port). Maintained by **Ruiwen68**.

This fork is based on Caustica 0.1.1 and does not include upstream changes made after that release.

[中文说明](#中文说明)

## What this fork adds

- **Multi-version support (3.2.0-alpha.9)**: Stonecutter build targeting **Minecraft 26.2, 26.3, and 26.4**
  (native Vulkan default release), alongside an offline **Forge 1.20.1** port (`ports/forge-1.20.1`).
- **Distant Horizons 3.3 / 3.4 support**: far LODs are traced as hardware AABB geometry, with per-block PBR materials,
  block-light glow, metal/emissive classes, rain wetness, memory guards, and early path termination for distant hits.
- **DLSS Multi Frame Generation** via Streamline (up to 6× on RTX 50 series) alongside DLSS Ray Reconstruction.
- **Look closer to classic shader packs**: sky, clouds, End sky, fog, volumetric smoke/firefly particle lighting,
  toggleable glass/water refraction, and parallax tuned toward an ITRP/SEUS-style look,
  with an in-game preset to switch back to the original Caustica look.
- **Performance work**: radiance cache, cheaper secondary bounces (parallax and relief shadows only on the
  camera-visible surface), distance-scaled parallax steps, and frustum-culled / distance-throttled waving foliage.
- **Native settings screen** with pages, per-setting reset and presets, independent of Sodium.
- **Compatibility**: Litematica, Xaero's maps, Entity Culling, Continuity, Better Player Model, Sodium animations.
- Translations for 11 languages.

## Requirements

- Minecraft 26.2 / 26.3 / 26.4 (Fabric Loader 0.20.1+, Fabric API, Vulkan graphics backend) or Forge 1.20.1
- A GPU and driver with Vulkan ray tracing; NVIDIA RTX for DLSS features
- Optional: Distant Horizons 3.3.x / 3.4.x, a LabPBR resource pack

## Installation

Put the single release jar in your `mods` folder and launch with the Vulkan backend. No extra files are needed.

## Building

```
./gradlew :26.4:build   # or :26.2:build / :26.3:build
```

Requires JDK 25, Gradle 9.8.0 (via wrapper), and `slangc` / `spirv-val` from the Vulkan SDK. NVIDIA Streamline/DLSS runtime DLLs are not in this
repository; release jars bundle them under NVIDIA's license (see `THIRD_PARTY_NOTICES.md`). To compile without local native SDKs, pass `-x bundleNgxNatives -x bundleMfgBootstrap`.

## Credits

- **ComfyFluffy** — original Caustica renderer.
- **ITRP** (Tahnass) and **SEUS PTGI** (Sonic Ether): some sky, cloud, fog, lighting and post-processing shaders in this repository were ported or adapted from these packs into Slang. Their authors have not reviewed this project; rights to that material remain with them, and it is not relicensed by this project. See `THIRD_PARTY_NOTICES.md` for the noise textures.
- **NVIDIA** — DLSS, Streamline.
- **Distant Horizons** team.

## License

LGPL-3.0-or-later, same as upstream. See `LICENSE.md`, `COPYING` and `COPYING.LESSER`.
NVIDIA SDK components are not covered by the LGPL.

---

## 中文说明

Caustica Horizon（原名 Caustica Enhanced，因与他人项目重名而改名）是 ComfyFluffy 的 [Caustica](https://github.com/ComfyFluffy/Caustica) 的增强分支，作者 **Ruiwen68**。
它基于 Caustica 0.1.1，为 Minecraft **26.2 / 26.3 / 26.4**（含默认 Vulkan 正式版，另提供 **Forge 1.20.1** 移植版）提供 Vulkan 硬件路径追踪。

主要新增（截至 `3.2.0-alpha.9`）：

- Stonecutter 多版本支持：原生适配 Minecraft 26.2 / 26.3 / 26.4（Vulkan 默认正式版）及 Forge 1.20.1 分支
- 遥远地平线（Distant Horizons 3.3 / 3.4）LOD 光追，远景方块带 PBR 材质、自发光、雨天湿润与防泄漏保护
- DLSS 光线重建 + 多帧生成（50 系最高 6×）
- 接近 ITRP / SEUS 风格的天空、云、雾、视差与粒子光照（含烟雾/萤火虫修复及可选玻璃/水折射开关），可一键切回原版风格
- 性能优化（辐射度缓存、摇摆植被视锥剔除与远距降频等）、独立的设置界面、多个常用模组的兼容

安装：把发布页里的单个 jar 放进 `mods` 文件夹，用 Vulkan 后端启动即可。

许可证：LGPL-3.0-or-later，与原版一致。
