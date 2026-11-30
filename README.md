# Voxel LOD

**Далёкая прорисовка для Minecraft 1.7.10 + Forge** · **Far view for Minecraft 1.7.10 + Forge**

[Русский](#русский) · [English](#english)

![Дальний рельеф днём / Distant terrain by day](docs/far-terrain-day.png)

---

## Русский

Voxel LOD рисует рельеф мира далеко за пределами обычной дальности прорисовки — до 256 чанков (4096 блоков). Горы, леса, реки и побережья видны на горизонте, а сам Minecraft при этом продолжает рисовать в своей обычной дальности.

> **Пререлиз.** Мод работает, но проверен пока на небольших мирах. Сообщайте об ошибках в [Issues](https://github.com/cani2223322-ux/VoxelLOD/issues).

### Совместимость

- **Только Minecraft 1.7.10 + Forge 10.13.4.1614.** На других версиях Minecraft, других версиях Forge и на Fabric мод не работает: он написан под API Forge 1.7.10, рисует через старый конвейер OpenGL и читает формат миров 1.7.10.
- **Одиночная игра и серверы.** На сервере дальний рельеф рисуется, если мод стоит и на сервере: сервер собирает рельеф и раздаёт его игрокам. Сервер без мода и клиент без мода друг другу не мешают.
- Работает в любом лаунчере. В лаунчере Silicon Gate мод ставится и настраивается автоматически.
- Блоки других модов окрашиваются по их собственному цвету карты.
- Работает с шейдерами ShadersModCore (проверено с SEUS 10.1): дальний рельеф рисуется программой рельефа шейдер-пака.

### Установка

1. Скачайте `VoxelLOD-<версия>.jar` со страницы [Releases](https://github.com/cani2223322-ux/VoxelLOD/releases).
2. Положите файл в папку `mods` профиля Minecraft 1.7.10 Forge.
3. Запустите игру и зайдите в мир. Рельеф начнёт появляться на горизонте через несколько секунд.

### Как это работает

- **Сборка в фоне.** Пока вы играете, мод в отдельном потоке с низким приоритетом читает файлы регионов мира и строит их упрощённую копию — файлы `.vlod` в папке `saves/<мир>/voxel-lod/DIM<n>/`. Сначала ближние к игроку регионы, затем дальние. Раз в минуту мод проверяет, какие регионы игра пересохранила, и обновляет только их.
- **Отрисовка.** Ближние регионы рисуются подробнее, дальние — грубее (5 уровней детализации). Вокруг игрока, где работает обычная прорисовка, дальний рельеф не рисуется. Туман общий для ближнего и дальнего мира, поэтому «пояса» на стыке нет. Ночью рельеф темнеет вслед за солнцем.
- **Безопасность.** Файлы мира читаются только для чтения, с ограничениями размера на каждый регион и каждый чанк, поэтому повреждённый или подделанный мир не уронит игру.

### Настройки

«Mods» → Voxel LOD → «Config» (или файл `config/voxellod.cfg`). Изменения применяются сразу, без перезапуска.

| Настройка | По умолчанию | Описание |
|---|---|---|
| Далёкая прорисовка | вкл | Рисовать дальний рельеф |
| Собирать рельеф в игре | вкл | Строить упрощённую копию мира в фоне во время игры |
| Дальность (чанков) | 128 | От 32 до 256 чанков. Чем дальше, тем больше нагрузка |
| Начало тумана, % | 75 | С какой части дальности начинается туман |

![Экран настроек / Config screen](docs/config-screen.png)

### Известные ограничения

- На сервере без этого мода дальний рельеф не рисуется. На сервере с модом виден только уже сгенерированный мир.
- Новый или только что изменённый участок мира появляется в дальнем рельефе после того, как игра его сохранит (обычно в течение минуты).
- Первая сборка большого мира занимает время; пока она идёт, рельеф появляется постепенно.
- Возможны небольшие ступеньки на стыках регионов.

### Сборка из исходников

Нужны JDK 8 и Gradle 2.14 (ForgeGradle 1.2):

```
gradle build
```

Готовый jar — в `build/libs/`.

### Поддержать автора
Мод бесплатный и делается одним разработчиком в свободное время. Если он вам нравится, можно помочь:
- **Boosty** — разовый донат картой: [поддержать на Boosty](https://boosty.to/mix91/single-payment/donation/833243/target?share=target_link)
- **USDT (сеть BEP20 / BNB Smart Chain):** `0x104EA56eC97149d33E1C9d3098bd24E0664ea5D5`
  > Отправляйте только USDT и только в сети BEP20 — перевод в другой сети или другой монетой может потеряться.

### Лицензия

© 2026 Aleksandr. Код открыт для просмотра; копирование и изменение — только с разрешения автора. Мод разрешено использовать в сборках и распространять. Подробнее — в [LICENSE](LICENSE).

---

## English

Voxel LOD draws the world's terrain far beyond the normal render distance — up to 256 chunks (4096 blocks). Mountains, forests, rivers and coastlines show up on the horizon while Minecraft keeps rendering at its usual distance.

> **Pre-release.** The mod works, but so far it has only been tested on small worlds. Please report bugs in [Issues](https://github.com/cani2223322-ux/VoxelLOD/issues).

### Compatibility

- **Minecraft 1.7.10 + Forge 10.13.4.1614 only.** It does not work on other Minecraft versions, other Forge versions or Fabric: it is written against the Forge 1.7.10 API, renders with the legacy OpenGL pipeline and reads the 1.7.10 world format.
- **Singleplayer and servers.** On a server, distant terrain is drawn when the mod is installed on the server too: the server builds the terrain and sends it to players. A server or client without the mod is not affected.
- Works with any launcher. The Silicon Gate launcher installs and sets it up automatically.
- Blocks from other mods are coloured by their own map colour.
- Works with ShadersModCore shaders (tested with SEUS 10.1): distant terrain is drawn with the shader pack's terrain program.

### Installation

1. Download `VoxelLOD-<version>.jar` from [Releases](https://github.com/cani2223322-ux/VoxelLOD/releases).
2. Put it into the `mods` folder of your Minecraft 1.7.10 Forge profile.
3. Start the game and enter a world. Distant terrain appears on the horizon within a few seconds.

### How it works

- **Background building.** While you play, the mod reads the world's region files on a low-priority background thread and builds a simplified copy of them — `.vlod` files in `saves/<world>/voxel-lod/DIM<n>/`. Regions near the player come first. Once a minute it checks which regions the game has re-saved and updates only those.
- **Rendering.** Nearby regions are drawn in more detail, distant ones coarser (5 levels of detail). Around the player, where normal rendering works, no distant terrain is drawn. Near and far terrain share one fog, so there is no visible band where they meet. At night the terrain darkens with the sun.
- **Safety.** World files are opened read-only, with size limits per region and per chunk, so a damaged or crafted world cannot crash the game.

### Settings

"Mods" → Voxel LOD → "Config" (or `config/voxellod.cfg`). Changes apply immediately, no restart needed.

| Setting | Default | Description |
|---|---|---|
| Far view | on | Draw distant terrain |
| Build terrain in game | on | Build the simplified world copy in the background while playing |
| View distance (chunks) | 128 | 32 to 256 chunks. Further means more load |
| Fog start, % | 75 | Where the fog begins, as a part of the view distance |

### Known limitations

- No distant terrain on servers without this mod. On a server with the mod, only already generated terrain is shown.
- A new or just changed area shows up in the distant terrain after the game saves it (usually within a minute).
- The first build of a large world takes a while; terrain appears gradually until it finishes.
- Small steps may be visible at region borders.

### Building from source

Requires JDK 8 and Gradle 2.14 (ForgeGradle 1.2):

```
gradle build
```

The jar ends up in `build/libs/`.

### Support the author
The mod is free and made by one developer in spare time. If you enjoy it, you can help:
- **Boosty** — a one-time card donation: [support on Boosty](https://boosty.to/mix91/single-payment/donation/833243/target?share=target_link)
- **USDT (BEP20 / BNB Smart Chain network):** `0x104EA56eC97149d33E1C9d3098bd24E0664ea5D5`
  > Send only USDT and only on the BEP20 network — a transfer on another network or in another coin may be lost.

### License

© 2026 Aleksandr. The code is open to read; copying and changing it only with the author's permission. You may use the mod in modpacks and redistribute it. See [LICENSE](LICENSE).

![Закат / Sunset](docs/far-terrain-sunset.png)
