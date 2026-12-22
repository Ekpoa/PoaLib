# PoaLib

PoaLib is a shared library installed as a server plugin for Java Minecraft plugins. Before writing a utility or duplicating an integration, look for a matching method below and check its implementation in [`src/main/java/poa/poalib`](src/main/java/poa/poalib). Reuse it when the supported inputs, return values, side effects, threading, and dependencies fit the feature. Keep existing data formats and behaviour when replacing a local implementation.

## Dependency setup

This checkout targets Java 21 and Paper 1.21.11. The `api-version` in PoaLib's `plugin.yml` is plugin metadata. Check the build target and the selected helper's API and NMS references when choosing a compatible artifact.

For the artifact built from this checkout, use `poa:PoaLib:1` from your local Maven repository or the repository that supplies your team's build. Use Maven `provided` scope or Gradle `compileOnly`, and install the matching PoaLib JAR in the server's `plugins` directory. [Maven dependency scopes](https://maven.apache.org/guides/introduction/introduction-to-dependency-mechanism.html#dependency-scope)

For a consumer with a standard `plugin.yml`, add PoaLib to `depend` when the plugin requires it. If the plugin has a working fallback, use `softdepend` and check that PoaLib is enabled before loading the integration code. [Paper plugin dependencies](https://docs.papermc.io/paper/dev/plugin-yml/#dependencies)

```yaml
depend:
  - PoaLib
```

## Find a helper by task

All packages in the table are under `poa.poalib`. The names point to the public entry points to check first.

| Task | PoaLib API | Behaviour to check |
| --- | --- | --- |
| Build item stacks and inventory fillers | `items.CreateItem.createItem`, `blackGlass`, `fillInventory`, `glowItem`, `getItemName`, `getItemNameMM` | Item names and lore accept MiniMessage. Prefer `createItem` for new code since the older `createBasicItem*` and `createAdvancedItem` helpers are deprecated. |
| Check empty items or copy modifiers | `items.ItemNullCheck.isNull`, `items.Attributes.copyAttributes` | `isNull` checks `null` and `Material.AIR`. `copyAttributes` returns a modified clone by default. The `directApply` overload can change the supplied target. |
| Read or write plugin data | `yml.PoaYaml.loadFromFile`, `setUUID` / `getUUID`, `setInventory` / `getInventory`, `setItemStack` / `getSerializedItemStack`, `setEntity` / `getEntity`, `saveAsync`<br>`items.CreateItem.serializeItem` / `deserializeItem` | Item strings use Base64-encoded Paper item bytes. `saveAsync` serializes on the server thread and queues the write with no completion result. Check format compatibility and write ordering before replacing existing persistence. |
| Convert chat formatting and expand placeholders | `messages.Messages.simpleComponent`, `essentialsToMinimessage`, `componentToSimple`, `placeholder`<br>`placeholders.CustomPlaceholderEvent` | `placeholder` falls back to the input on integration failure. The `%poalib_*%` expansion dispatches `CustomPlaceholderEvent` on the calling thread. |
| Format durations, numbers, or progress | `messages.Messages.timeToString`, `timeToStringShort`, `numberFormat`, `numberToLetterFormat`, `progressBar`, `progressBarMiniMessage`<br>`commands.TimeInput.parseTimeToSeconds` / `parseTimeToMilliseconds` | The duration formatters take seconds. `TimeInput` parses one lowercase unit such as `15m`. `Messages.convertToSeconds` scans for multiple duration parts such as `1h30m` and can skip unmatched text. |
| Complete command arguments or show forms | `tabcomplete.EasyTabComplete.correctTabComplete` / `onlinePlayers`<br>`dialog.EasyDialog.build` / `show` | `EasyDialog` wraps Paper's dialog API for prompts, inputs, buttons, and callbacks. Confirm dialog support on the target server. |
| Store locations or look up saved player positions | `blockutil.Locations.serializeLocation` / `deserializeLocation`, `serializeLocationForYml` / `deserializeLocationForYml`, `getLastLocationAsync` | Keep each serialization pair together. The player position lookup reads player data from disk and may return `null`. |
| Find blocks or generate geometry | `blockutil.BlockUtil.blocksInBoundingBox`, `blockKey` / `locationFromBlockKey`<br>`blockutil.Radius.getCircle`, `getSquare`, `getSphere`, `getSpiralBlocks`<br>`blockutil.CurveLocation.getBezierCurve`<br>`vector.Vectors.directionFromTo`, `circlePoints`, `calculateDisc`<br>`entity.PlayerUtil.getBlocksInHitbox` | Block keys encode coordinates within a world. Keep the world separately when storing keys across worlds. Check bounds and air filtering before substituting a helper. |
| Spawn entities or render effects | `entity.SpawnEntity.spawnEntity`, `displays.Displays.spawnRotatingItemDisplays`, `packetutil.Particles.particleLine` / `spawnParticleCircle`, `packetutil.persistentfakeblock.PersistentFakeBlock.getOrCreatePersistentFakeBlock` | Persistent fake blocks are per-player views. Use `setFakeBlock` to add one and `removeFakeBlock` to remove it. Check task and entity cleanup when using displays. |
| Show advancement trees and toasts | `advancements.AdvancementTree.create`, `tab`, `advancement`, `show`, `hide`, `complete`<br>`advancements.AdvancementToast.show` / `builder` | These helpers use server internals to update clients. Check progress storage and hide or cleanup behaviour when integrating a custom tree. |
| Query WorldGuard | `worldguard.WorldGuard.getRegionsAtAsString`, `canBuild`, `getBlocksInRegion`, `getRegionChunksCuboid`<br>`worldguard.events.RegionChangeEvent` | Check `PoaLib.hasWorldGuard()` before using the integration. Match the region shape, bypass permissions, and block enumeration scope to the caller. |
| Work with Vault, LuckPerms, or EconomyShopGUI | `economy.Economy.isAvailable`, `getBalance`, `withdrawPlayerChecked`, `depositPlayerChecked`<br>`luckperms.LuckPerm.getPrimaryGroup`, `getPrefix`, `hasPermission`<br>`economyshopgui.EconomyShop.buyPrice` / `sellPrice` | Check `Economy.isAvailable()`, `PoaLib.hasLuckPerms()`, or `PoaLib.hasEconomyShopGUI()` as appropriate. Use the checked Vault methods when the result matters, and handle the returned `OptionalDouble` or `boolean`. Inspect the LuckPerms overload since some return a `CompletableFuture`. |
| Apply player disguises | `libsdisguise.LibsDisguise.fakeName`, `fakeSkin`, `fakeNameAndSkin`, `undisguise` | Check the required LibsDisguise and PacketEvents versions and which viewers the operation affects. |
| Convert colours, angles, or directions | `color.ColorUtil.toHex` / `fromHex`, `toHexARGB` / `fromHexARGB`<br>`math.Euler.degreesToRadians` / `radiansToDegrees`<br>`math.Cardial.Cardinal.getWholeCardinal` | Choose the colour conversion that matches the stored alpha format. |
| Evaluate a trusted expression, write logs, or read uptime | `math.Maths.evaluateMathExpression`<br>`messages.Log.logToFile`<br>`general.General.getServerUptime` | Expression evaluation converts numeric results through `intValue()`. Check the uptime units and how the caller handles log writes. |
| Send a Discord webhook | `webooks.DiscordWebhook` and `DiscordWebhook.EmbedObject` | `execute()` performs HTTP I/O and can throw `IOException`. Keep it off the server thread. |

For low-level packet or chunk work, check `packetutil.poask` for the versioned `12111` helpers and `nmsrelated` for direct server access. Use these only when their server version and specific behaviour match the consumer. `wurstsupport`, `PoaItemEditorSupport`, and the command executors implement plugin-specific features. PoaLib's [`config.yml`](src/main/resources/config.yml) holds the UUID allowlists for those two client integrations.
