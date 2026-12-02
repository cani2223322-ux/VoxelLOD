# Changelog / Список изменений

## Не выпущено / Unreleased

## 0.2.0 — 2026-12-02 (pre-release)

- Совместимость с шейдерами ShadersModCore (SEUS и др.): дальний рельеф теперь виден с включённым шейдер-паком.
  / Compatibility with ShadersModCore shaders (SEUS etc.): distant terrain is now visible with a shader pack enabled.
- Дальний рельеф на серверах: если мод стоит и на сервере, сервер сам собирает рельеф своего мира и раздаёт его игрокам с модом (кэш у клиента — `voxel-lod-servers/`). Настройки сервера — категория `server` в `config/voxellod.cfg`, у клиента — «Рельеф с сервера».
  / Distant terrain on servers: with the mod on the server too, the server builds its world's terrain and sends it to players with the mod (client cache in `voxel-lod-servers/`). Server settings: `server` category in `config/voxellod.cfg`; client option: "Terrain from server".

## 0.1.0 — 2026-11-29 (pre-release)

- Первый выпуск. Далёкая прорисовка рельефа до 256 чанков для Minecraft 1.7.10 + Forge (одиночная игра).
  / First release. Distant terrain up to 256 chunks for Minecraft 1.7.10 + Forge (singleplayer).
- Мод сам строит упрощённую копию мира в фоне во время игры; работает в любом лаунчере.
  / The mod builds a simplified copy of the world in the background while you play; works with any launcher.
- 5 уровней детализации, общий туман ближнего и дальнего мира, затемнение ночью.
  / 5 levels of detail, shared fog for near and far terrain, darkening at night.
- Экран настроек в игре (Mods → Voxel LOD → Config): дальность 32–256 чанков, начало тумана, сборка в игре.
  / In-game config screen (Mods → Voxel LOD → Config): view distance 32–256 chunks, fog start, in-game building.
- Защищённое чтение файлов мира: пределы размера на регион и чанк, свой разборщик NBT.
  / Hardened world reading: size limits per region and chunk, own NBT parser.
