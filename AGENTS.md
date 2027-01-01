# AGENTS.md — BrimWorld-S6-VanillaPlus (`BrimVanillaPlus`)

Этот файл содержит критичные архитектурные и эксплуатационные детали, которые **неочевидны при беглом чтении кода**. Обязательно учитывайте их при любых правках и сборках.

---

## 1. Платформа, сборка и Folia-безопасность

- **Целевое ядро:** `CanvasMC 26.4.1` (Folia-форк с regionized multithreading) на Java 25 (ZGC). Компиляция — `--release 21` против `io.papermc.paper:paper-api:26.4.build.57-alpha`.
- **Никакого `Bukkit.getScheduler()`:** плагин объявлен с `folia-supported: true`. Используйте строго:
  - `Bukkit.getGlobalRegionScheduler()` — для глобальных таймеров, управления мирами, `Bukkit.shutdown()`, консольных задач;
  - `Bukkit.getRegionScheduler()` — для операций с блоками по `Location`;
  - `player.getScheduler()` и `player.teleportAsync(...)` — для действий с игроком (сообщения, звуки, кик, модификаторы атрибутов, телепорт).
- **Проверка владения регионом при обходе соседних чанков:** перед обращением к `world.getBlockAt(nx, ny, nz)` за пределами исходного чанка (например, в BFS `TreeCapitatorFeature` или `onStructureGrow`) **всегда** проверяйте:
  ```java
  Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ) && world.isChunkLoaded(chunkX, chunkZ)
  ```
  Без этого Folia роняет регион с `ThreadCheck` ошибкой.
- **Создание кастомных миров в 26.4.1:** `WorldCreator.ofNameAndKey(...)` в Paper/CanvasMC 26.4.1 бросает исключение. Используйте строго `WorldCreator.ofKey(NamespacedKey)` (см. `PastPortalFeature`).
- **Команда сборки:** `mvn clean package` (публичные репозитории PaperMC, PlayPro CoreProtect, CodeMC SkinsRestorer — никаких локальных `systemPath`).

---

## 2. Порядок загрузки и reflection-интеграции (НЕ ломать!)

В `src/main/resources/plugin.yml` задано:

```yaml
softdepend: [CoreProtect, SkinsRestorer, FlectonePulse, AxGraves]
loadbefore: [BlueMap]
```

- **Почему `loadbefore: [BlueMap]`:** миры архива S1 (`brimworld:s1_overworld` и др.) должны быть загружены `PastPortalFeature` **до** инициализации `BlueMap`, иначе BlueMap не увидит карту `s1_past` при старте.
- **Следствие для `BlueMapSkinSyncFeature`:** на момент `onEnable()` плагин `BlueMap` ещё **не** загружен. Поэтому `BlueMapSkinSyncFeature` цепляется через отложенный ретрай (`GlobalRegionScheduler`, 1с × 30 попыток) и грузит классы BlueMap строго через `bm.getClass().getClassLoader()` (не через собственный classloader!).
- **Reflection-хуки без compile-time зависимостей:** `BlueMapSkinSyncFeature` (BlueMap 5.31), `PlayerBioBubbleFeature` (FlectonePulse 1.16) и `GraveGuardFeature` (AxGraves 1.34) намеренно работают через reflection + classloader целевого плагина. Если обновляете эти сторонние плагины, перепроверяйте сигнатуры через `javap`:
  - BlueMap: `BlueMapAPIImpl.plugin()`, `Plugin.getSkinUpdater()`, приватное поле `PlayerSkinUpdater.skinUpdates` (`Map<UUID, Long>`), `PlayerSkinUpdater.updateSkin(UUID)`.
  - AxGraves: `SpawnedGraves.getGraves()`, `Grave.getLocation()`, `Grave.countItems()`, `Grave.getStoredXP()`, приватное поле `Grave.removed`, `GraveInteractEvent`.
  - FlectonePulse: `BubbleModule.add(FPlayer, String, Set<FPlayer>)`.

---

## 3. Неочевидные инварианты по модулям

### `PastPortalFeature` (`/past` — архив S1)
- Архивные миры (`brimworld:s1_overworld`, `s1_nether`, `s1_end`) на проде являются **read-only Btrfs reflink-копиями** (`autoSave = false`, `VoidChunkGenerator`, замороженные сущности). Они не должны сохранять изменения.
- Инвентарь игроков **никогда не очищается и не сериализуется** при входе в прошлое — безопасность обеспечивается переводом в `SPECTATOR` и отменой взаимодействий.
- **Критично про `nLogin` Limbo:** на сервере включён `nLogin` с `hide-player-stats: true`, который при выходе сохраняет `GameMode` игрока и восстанавливает его после логина. Если игрок вышел, находясь в `/past` (`SPECTATOR`), без снятия `SPECTATOR` на `PlayerQuitEvent` + `PlayerJoinEvent(LOWEST)` и 60-секундного щита на `PlayerGameModeChangeEvent(Cause.PLUGIN)` игрок может заспавниться в `SPECTATOR` в основном мире S6. **Не удаляйте этот механизм.**

### `TreeCapitatorFeature`
- **Замедление рубки:** используется transient-модификатор `Attribute.BLOCK_BREAK_SPEED` (`MULTIPLY_SCALAR_1 = (1.0 / effectiveCount) - 1.0`). Он обязан сниматься на `Abort`, `Quit`, `Death`, `SlotChange`, `SwapHand`, `SneakToggle` + 4-тиковый watchdog, иначе игрок навсегда останется с медленной рубкой.
- **Анти-эксплойт Shift-release / F-swap:** `onBlockBreak` требует совпадения активной `ActiveMining`-сессии (тот же блок + тот же `Material` топора). Не убирайте эту проверку, иначе можно сломать 99% бревна на Shift со скоростью 1x и отпустить Shift на последнем тике.
- **Анти-дюп саженцев и защита домов:**
  - Поставленные игроками `NATURAL_LOGS` трекаются в `Chunk.getPersistentDataContainer()` (`placed_natural_logs`, с авто-прунингом и снятием меток на `BlockBreakEvent` и `StructureGrowEvent`) и полностью пропускаются в BFS.
  - `computeEligibleRootKeys(cluster)` **обязан** вызываться **ДО** цикла разрушения `extraLogs`! `extraLogs` сортируется сверху вниз, поэтому к моменту разрушения корня верхних блоков ствола в мире уже нет.
  - В `isHardBuildingBlock` природные блоки `PALE_MOSS_CARPET`, `MOSS_CARPET`, `NETHER_QUARTZ_ORE` и `SMOOTH_BASALT` **обязаны** явно исключаться до проверки суффиксов (`_CARPET`, `QUARTZ`, `SMOOTH_`), иначе бледные дубы в Pale Garden и деревья у мха считаются домами.
  - Для `DARK_OAK_LOG` / `PALE_OAK_LOG` (`DarkOakTrunkPlacer`) добавлен добор висящих в кроне боковых веток на расстоянии Чебышева 2 (`isFloatingCanopyBranch`), а watchdog использует `world.rayTraceBlocks(..., FluidCollisionMode.NEVER, true)` (`ignorePassableBlocks=true`), чтобы `PALE_HANGING_MOSS`, `LEAF_LITTER` и трава не сбрасывали рубку в процессе.
- **CoreProtect + FastLeafDecay:** на каждую пространственную ячейку `8×8×8` вызывается один синтетический `BlockBreakEvent` (под защитой `internalBreakGuard`) для срабатывания `FastLeafDecay` (его CoreProtect логирует сам); остальные брёвна логируются через `coreProtect.logRemoval(...)` напрямую, чтобы избежать дублей в CoreProtect.

### `GraveGuardFeature` (обход багов `AxGraves 1.34.0`)
- В `AxGraves 1.34.0` слушатель `PlayerInteractListener.onInteract` зарегистрирован на **`EventPriority.LOWEST`** и **не отменяет `PlayerInteractEvent`**. Из-за этого ПКМ блоком по могиле одновременно открывает/подбирает могилу и ставит блок в мир (что при `instant-pickup` и совпадении блока в могиле выглядит как дюп и замуровывает могилу).
- **Критичный порядок приоритетов:** `GraveGuardFeature.onPlayerInteract` **должен оставаться на `EventPriority.HIGH`** (строго ПОСЛЕ `LOWEST` у `AxGraves`), чтобы `AxGraves` успел открыть/забрать могилу, а затем мы отменили постановку блока (`DENY` + `setCancelled(true)`). Если перенести его на `LOWEST`, могилы перестанут открываться кликом по блоку.
- `GraveInteractEvent` на `LOWEST` дополнительно блокирует клики по `removed`/опустошённой могиле (пока `Grave.update()` ждёт 1 тик на `remove()`) и дебаунсит двойные клики (`150 ms`).

### `BlueMapSkinSyncFeature`
- При сбросе кастомного скина (особенно на пиратском аккаунте) в `liveTextureUrls` записывается маркер `CLEARED_SENTINEL` (`"__CLEARED__"`). Это нужно потому, что `SkinApplyEvent` — cancellable pre-apply событие, и `player.getPlayerProfile()` в этот момент ещё содержит старую текстуру. Без маркера BlueMap подтянул бы старый скин из `PlayerProfile` вместо сброса.

### `JoinProtectionFeature`
- Реальные клиенты с шейдерами и Distant Horizons могут прогружаться `20–30 секунд` после `PlayerJoinEvent` (особенно лицензии с автологином `nLogin`). Не снижайте `FULL_GRACE_MS` (`60s`) до 5–10 секунд.
- `onTeleport` обязан обновлять `session.anchor` — иначе серверный телепорт на спавн при первом заходе (`EssentialsC` `SpawnManager`, 1-й тик) или `nLogin` мгновенно сбросит защиту.

### `AutoRestartFeature`
- Завязан на PufferPanel с `"autorestart": true`: после `Bukkit.shutdown()` процесс завершается с `exit 0`, и PufferPanel сам запускает сервер обратно.
- Ежедневная перезагрузка работает не по фиксированному часу, а **раз в календарные сутки** (при аптайме `>= min-daily-uptime-hours: 12`) в первый момент, когда `online == 0` держится `empty-grace-seconds: 30`.
- Дневная страховка (`daytime-start`..`daytime-end`, по умолчанию `12:00–22:00` МСК) включается только если сервер прожил `>= force-after-uptime-hours` (96ч) без единого пустого окна, и оставляет игрокам кнопку переноса.
- `/delay` срабатывает от **1 игрока** (`+5 мин.`), повторные продления разблокируются только при `<= extend-window-seconds` (`90с`) до конца (максимум `3 × 5 = 15 мин.`), `/ready` ускоряет отсчёт до `30с` (`15с` при 1 игроке онлайн).

### `SkinBridgeServer` и интеграция с `brimworld-portal`
- Встроенный HTTP-сервер слушает **строго loopback** (`127.0.0.1:25590`) и проверяет заголовок `X-Bridge-Token`.
- Портал (`brimworld-portal`, `http://127.0.0.1:18090`) дёргает эндпоинты `/status`, `/verify-code`, `/skin`, `/skin/upload`, `/skin/nick`, `/skin/reset`, `/whitelist/sync`; плагин ходит в портал за био (`/api/internal/player-bio`) и отправкой встреч (`/api/internal/encounters`). Не меняйте JSON-контракты без синхронного обновления `brimworld-portal`.

### `DimensionLockFeature`
- Намеренно блокирует Незер и Энд даже для админов в `SURVIVAL`, чтобы случайно не зайти раньше открытия. Обход: `CREATIVE`/`SPECTATOR` или явное право `brimvanillaplus.dimlock.bypass`.
- **Критично про CanvasMC / Folia 26.4.1:** классические Bukkit-ивенты `PlayerPortalEvent`, `EntityPortalEvent` и `PlayerTeleportEvent` **НЕ вызываются** при входе в порталы и `teleportAsync` (CanvasMC перешёл на `Entity.portalToAsync` / `Entity.teleportAsync$internal`). Поэтому блокировка обязана работать через:
  1. `EntityInsideBlockEvent` (`Material.NETHER_PORTAL` / `END_PORTAL` из `minecraft:overworld`, отменяется до `entity.setAsInsidePortal`) + `EntityPortalEnterEvent` (`Cancellable` в CanvasMC);
  2. `io.canvasmc.canvas.event.EntityPortalAsyncEvent` (регистрируется через `PluginManager.registerEvent`, чистый `return false` до выставления region transfer state);
  3. `io.canvasmc.canvas.event.EntityTeleportAsyncEvent` — **строго НЕ отменять** для `TeleportCause.NETHER_PORTAL` / `END_PORTAL` / `END_GATEWAY`, иначе `Entity.teleportAsync$internal` бросит `IllegalStateException` при не-`PluginTeleportAsyncState`;
  4. `PlayerChangedWorldEvent` + `PlayerJoinEvent` + периодический sweep раз в 5с, который принудительно возвращает нарушителей на спавн Верхнего мира.

### `PersonalLootFeature` (персональный лут данжей)
- **Хранение без глобального кэша:** таблица лута (`personal_loot_table`), список полностью забравших игроков (`personal_loot_empty`) и GZIP-сжатые массивы оставшихся предметов (`personal_loot_items_<uuid>` через `ItemStack.serializeItemsAsBytes`) хранятся строго в `PersistentDataContainer` самого контейнера (`TileState` или `StorageMinecart`). Все записи выполняются строго в region/entity-потоке владельца контейнера (`Bukkit.isOwnedByCurrentRegion` / `RegionScheduler` / `EntityScheduler`), чтобы исключить cross-region `ThreadCheck` при закрытии GUI.
- **Двойные сундуки:** каждая половинка хранит свои 27 слотов независимо в собственном `TileState` PDC; при открытии склеиваются в виртуальный 54-слотовый GUI, а при сломе одной половинки через `Shift` вторая половинка остаётся полностью рабочей. `LootSession.brokenKeys` гарантирует, что при сломе одной половинки оставшаяся всё равно корректно сохранится у активных зрителей.
- **Конверсия без багов снапшота `CraftLootable.applyTo`:** при первичной конверсии ванильного `Lootable` сначала пишем ключ `LootTable` в PDC, затем сбрасываем `lootable.setLootTable(null)`, очищаем `container.getSnapshotInventory().clear()` (именно snapshot, а не только live inventory) и вызываем `tile.update(true, false)`.
- **Анти-дюп при `Shift`-сломе:** отмена без `Shift` выполняется на `EventPriority.HIGH`, а выдача оставшегося личного лута ломающему игроку и закрытие чужих GUI — строго на `EventPriority.MONITOR` (`ignoreCancelled = true`), чтобы защитные плагины или spawn protection не могли превратить отменённый слом в дюп.
- **Воронки и `HOPPER_MINECART`:** в `RandomizableContainer.unpackLootTable` NMS сбрасывает `lootTable` до `LootGenerateEvent`, поэтому `onLootGenerate` при `event.getEntity() == null` не просто отменяет событие, но и переносит `event.getLootTable().getKey()` в PDC контейнера.
- **Исключённые миры и объекты:** архив S1 (`pastPortal.isPastWorld(world)`) и `personal-loot.blacklisted-worlds` не затрагиваются; рамки с элитрами на кораблях Энда намеренно не трогаются (чистая ванилла).

### `QuietVillagersFeature` (тихие торговцы для трейдхоллов)
- **Переключение:** `Shift+ПКМ` **пустой основной рукой** по взрослому жителю (кроме `NITWIT` и детей) включает/выключает `villager.setAware(false)` с маркером `quiet_villager` в PDC. `setAware(false)` полностью отключает `Brain.tick()`/POI/pathfinding, но сохраняет гравитацию, `FloatGoal` и GUI торговли.
- **Прокачка и репутация после сделки:** `Villager.updateMerchantTimer` (ап уровня + новые слоты) и `ReputationEventType.TRADE` тикают внутри `Villager.customServerAiStep()` только при `aware == true`. Поэтому по `PlayerTradeEvent` + `InventoryCloseEvent` житель на `55` тиков просыпается с transient-модификатором `Attribute.MOVEMENT_SPEED = -1.0` (`MULTIPLY_SCALAR_1`), чтобы не убежать, после чего возвращается в `setAware(false)`. На `EntitiesLoadEvent` и `EntityTransformEvent` (зомбификация/молния) этот модификатор и `aware` безопасно зачищаются.
- **Ленивый restock и реролл книг:** restock выполняется при открытии торговли (до 2 раз за 24000 тиков, с интервалом `>= 2400` тиков и проверкой наличия соответствующего рабочего блока в радиусе 2 блоков). Пока `villagerExperience == 0`, постановка/слом рабочей станции в радиусе 2 блоков мгновенно назначает/сбрасывает профессию и вызывает `resetOffers()` в любое время суток; координата `quiet_workstation` привязывает блок 1:1, чтобы соседние ячейки трейдхолла не воровали кафедры друг у друга.

### `WoodcutterFeature` (деревообработка в камнерезе)
- Регистрирует двусторонние рецепты для всех **13 пород дерева 26.4.1** (включая `POPLAR`, `PALE_OAK`, `BAMBOO`, `CRIMSON`, `WARPED` и полки `*_SHELF`).
- **Анти-дюп инвариант:** строгое сохранение стоимости в досках (`P`) — бревно/древесина/обтёсанное/полка = `4P` (`2P` для бамбука), доски/ступени/забор/калитка/люк/дверь/плита/кнопка/табличка (+ бамбуковая мозаика и её ступени) = `1P` (все режутся `1:1` туда-сюда), полублоки/палки = `0.5P` (`2 полублока` вертикально в сетке крафта -> `1 доска`; для `BAMBOO_SLAB` используется ванильный `2 полублока -> мозаика -> доска в камнерезе`). Лодки (`5P`, торговля с рыбаком) и подвесные таблички (цепи) намеренно исключены.

---

## 4. Безопасность и деплой

- **Никогда не коммитьте секреты и приватные данные:**
  - `skin-bridge.token` в `src/main/resources/config.yml` всегда должен оставаться плейсхолдером `"CHANGE_ME_ON_DEPLOY"`.
  - **Не добавляйте в этот публичный репозиторий** сид мира, игровой адрес/IP сервера, токены Telegram-бота, дампы БД или персональные данные игроков.
- **Атомарная выкладка на работающий Linux-сервер:**
  Никогда не копируйте JAR напрямую через `cp` поверх файла, открытого работающей JVM (это повреждает открытый ZipFile в памяти). Всегда используйте атомарную замену:
  ```bash
  install -o pufferpanel -g pufferpanel -m 0644 /tmp/BrimVanillaPlus-1.0.0.jar "$PLUGINS/BrimVanillaPlus-1.0.0.jar.new"
  mv -f "$PLUGINS/BrimVanillaPlus-1.0.0.jar.new" "$PLUGINS/BrimVanillaPlus-1.0.0.jar"
  ```
- **Рестарт прода:** не перезапускайте сервер молча при живых игроках — используйте `/brimrestart 3m Обновление плагинов` или `/brimrestart empty`.
