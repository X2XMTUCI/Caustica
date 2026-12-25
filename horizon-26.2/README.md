# Caustica Horizon for Fabric 26.2 · MFG Vulkan 1.2.1

[Download the four modules](https://github.com/X2XMTUCI/Caustica/releases/tag/horizon-26.2-mfg-1.2.1) · [Build instructions](BUILD.md) · [Base commit](https://github.com/West68/Caustica-Horizon/commit/505a852fefbd5c6c77fb646cd3bdadc7c9649d1a)

This branch extends [West68/Caustica-Horizon 3.2.0-alpha.9](https://github.com/West68/Caustica-Horizon/releases/tag/3.2.0-alpha.9) on the shared [Caustica](https://github.com/ComfyFluffy/Caustica) fork network. The branch targets the 26.2 Vulkan client. Its changes live in this directory so the original multi-version source tree can still be built separately.

## Установка

Закрой игру. Сохрани текущие JAR отдельно. В папке `mods` должна остаться одна версия рендера и по одной версии нужных мостов. После изменения состава модов запусти игру заново. Для сравнения контрольных сумм используй `Get-FileHash` и `SHA256SUMS.txt` из релиза.

| Модуль | Для чего нужен |
| --- | --- |
| [Caustica Horizon](https://github.com/X2XMTUCI/Caustica/releases/download/horizon-26.2-mfg-1.2.1/Caustica-Horizon-26.2-fabric-3.2.0-alpha.9-local.jar) | Основной рендерер. Fabric 26.2, Fabric Loader от 0.19.3, Fabric API, Java от 25. В тесте использовалась Java 26. |
| [MFG Vulkan 1.2.1](https://github.com/X2XMTUCI/Caustica/releases/download/horizon-26.2-mfg-1.2.1/Caustica-MFG-Vulkan-26.2-1.2.1.jar) | Поздняя коррекция поворота камеры для Windows x64, совместимая с DLSS-G. Требуется установленный MFG Unlock для ReShade. |
| [Voxy Bridge](https://github.com/X2XMTUCI/Caustica/releases/download/horizon-26.2-mfg-1.2.1/caustica-horizon-voxy-1.10.0%2Bmc26.2.jar) | Для Voxy 0.2.19-beta, Fabric Loader от 0.19.5. Поддержка LOD, данных SeedGen и динамических блоков. В меню доступны адаптивная сетка, 4×4 и 8×8. |
| [Aeronautics Bridge](https://github.com/X2XMTUCI/Caustica/releases/download/horizon-26.2-mfg-1.2.1/aeronautics-caustica-26.2-1.0.0.jar) | Для Sable 2.0.6-port.2+mc26.2 и Aeronautics 1.3.2-port.1+mc26.2. Требует Fabric API от 0.161.0+26.2 и Loader от 0.19.5. |

Клиент с Physics Mod Pro и дополнительными мостами проверялся в составе локальной сборки. Другие моды, ресурспаки и персональные конфиги в релиз не входят.

### Frame Warp и генерация кадров

1. Установи ReShade с поддержкой дополнений для Vulkan и [MFG Unlock 1.13.0](https://github.com/mavismmg/MFGAdaUnlock-RenoDx/tree/1.13.0) по инструкции автора. В процессе игры должен быть загружен `renodx-mfgunlock.addon64`. Одновременная загрузка отдельного `FrameWarp.addon64` приостанавливает мост.
2. Для режима NGX укажи подписанную библиотеку NVIDIA через `RuntimePath` в разделе `[FrameWarp]` или используй `FrameWarp/nvngx_latewarp.dll` рядом с дополнением. Внеси следующие параметры в существующий раздел файла `MFGAdaUnlock.ini` рядом с дополнением.

```ini
[FrameWarp]
Enabled=1
VulkanBackend=NGX
Debug=0
```

3. В Caustica включи Streamline, DLSS-G, режим 3× и отдельную обработку интерфейса. Для 3× нужны два промежуточных кадра на один базовый. Фактический множитель зависит от видеокарты, драйвера и доступных функций среды выполнения.
4. Используй вид от первого лица, прямой ввод мыши и SDR. При плавной камере, подзорной трубе, потере фокуса или HDR коррекция приостанавливается. Поверни камеру и открой F3. В журнале `logs/latest.log` ищи `MFG-VK simultaneous Frame Warp + DLSS-G 3x`.

Мост применяет последнее движение мыши к базовому кадру до интерфейса и интерполяции. Для DLSS-G он пересчитывает копии глубины, векторов движения и матриц камеры. Промежуточные кадры интерполируются между исправленными кадрами без отдельного опроса мыши. Аппаратная задержка ввода не измерялась.

На границе экрана версия 1.2.1 плавно ограничивает смещение, чтобы не повторять старое изображение при поворотах. На резком повороте прямые линии возле края могут слегка изгибаться. `VulkanBackend=Fast` включает упрощённую коррекцию вращения через Vulkan без вызова NGX. `Enabled=0` выключает коррекцию камеры.

## What's in this profile

* The renderer adds switches for water, glass and reflective caustics, local-light handling, adaptive optical tracing and compatibility work for dynamic geometry, emissive materials and terrain.
* The MFG module uses a pre-UI NGX or Vulkan rotation pass, synchronized guides for Streamline and a precompiled border shader. The NGX path shares color, depth and a timeline fence between Vulkan and D3D12 on the same GPU.
* The Voxy and Aeronautics modules integrate the corresponding external mods. The release includes the bridges. Install their matching dependencies separately.
* The tested configuration used a GeForce RTX 4060 Laptop GPU, 12 chunks, a 1920×1080 world image, 960×540 depth and DLSS-G 3×. Results on other systems may differ.

## Distribution

The release preserves the tested renderer and compatibility JARs. The MFG module is built from this tree without a local debug path. Some renderer and compatibility sources were reconstructed from the locally modified modules. Recompilation can produce different Java bytecode. The upstream Gradle build alone does not apply this profile.

See [license](../LICENSE.md), [LGPL](../COPYING.LESSER), [third-party notices](../THIRD_PARTY_NOTICES.md) and [MFG Unlock MIT license](mfg/resources/META-INF/LICENSE-MFGAdaUnlock). The renderer retains the original Horizon runtime components and notices. No standalone NVIDIA runtime, ReShade add-on, Physics Mod Pro, Voxy or Aeronautics distribution is included. This community project is independent of NVIDIA.
