# Fog Barrier

A **Minecraft 1.21.1 / NeoForge 21.1+** mod (server + client) that adds a polygonal world border. The admin draws the border point by point on an embedded web map; players see thick fog near the edge and die if they cross the barrier.

![Fog Barrier web panel](docs/screenshot.png)

## Features

- Embedded web panel served by the mod itself (port from the config) — no separate website hosting needed.
- Map of the **real generated world**: tiles are rendered from the chunks stored in the server's region files (blocks, terrain and biomes, including terrain produced by mods and datapacks). Reading the map never loads or generates chunks and does not affect server performance; areas that have not been generated yet are shown in a neutral dark colour.
- One barrier per dimension (Overworld, Nether, End, etc.).
- Point-and-click drawing on the map: points are joined and closed automatically. Points can be dragged; there are "Undo point", "Clear", "Save" buttons and an "Enabled" toggle.
- Clients with the mod installed see dense fog that thickens as they approach the border. Fog is purely visual and does not affect the death mechanic.
- The barrier kills instead of pushing back: crossing it by 1+ block starts a 3-second countdown with rising sound and particles, while going more than 10 blocks past it is instant death.
- Chat death message: `<player> died for an unknown reason`.
- Editing access requires a secret token; without login, the API and map tiles return 401.

## Installation

1. Build the mod: `gradlew.bat build` (Java 21). The output jar is `build/libs/fogbarrier-1.2.0.jar` (a prebuilt `dist/fogbarrier-1.2.0.jar` is included in the repo).
2. Put `fogbarrier-1.2.0.jar` into the `mods` folder of the **server** and of **clients** (clients may join without the mod, but then they will not see the fog).
3. Start the server once. This creates:
   - `config/fogbarrier.json` — settings and the generated `adminToken`;
   - a log line `Fog Barrier: generated admin token for the web panel: ...` (printed once, when the token is generated).
4. Open `http://<server-ip>:4028/` in a browser (default port is `4028`, configurable), enter the token and draw the border.

## Config: `config/fogbarrier.json`

```json
{
  "webEnabled": true,
  "webPort": 4028,
  "bindAddress": "0.0.0.0",
  "adminToken": "generated_token",
  "sessionHours": 12
}
```

- `webEnabled` — whether the web panel is enabled.
- `webPort` — panel port (default `4028`; forward it in your firewall/hosting panel if the server is remote).
- `bindAddress` — `0.0.0.0` listens on all interfaces; `127.0.0.1` listens locally only (use an SSH tunnel or reverse proxy in that case).
- `adminToken` — secret token for logging in. Replace it with your own long random string if you want. If cleared, a new one is generated.
- `sessionHours` — how long a panel login stays valid.

If `config/fogbarrier.json` already exists, the mod never overwrites or changes it: the existing values are used (including an old port, if set). New defaults (port `4028` etc.) are applied only when the config is created from scratch.

## Usage

1. Log in to the panel with the token.
2. Pick a dimension from the dropdown.
3. Click the map to place points. The line closes automatically once there are 3+ points. The interior of the polygon is the allowed area; outside of it the barrier applies.
4. Drag points with the mouse; "Undo point" removes the last one; "Clear" immediately deletes the barrier in that dimension on the server.
5. Tick "Enabled" and press "Save". Changes are applied on the server immediately and synced to clients.

While the barrier is disabled, points can be kept as a draft — they do not affect players.

## In-game behavior

- **1 block or more past the barrier:** a 3-second countdown starts. The player may return to the allowed area — the countdown is not cancelled, and the player still dies after 3 seconds.
- **More than 10 blocks past the barrier:** instant death, no waiting.
- **During the countdown:** a triple spiral of colored particles rises around the player (purple → red-orange), golden sparks and portal swirls fly out; everyone nearby hears a rising sound (Warden charge sound, pitch and volume increase every 0.5 s).
- **On death:** a `sonic_boom` particle, a burst of sparks/dust and the `warden.sonic_boom` sound — visible and audible to everyone within 32 blocks.
- Damage bypasses armor, shields, enchantments, resistance, totems and creative mode. Spectators are not affected.
- Disabling/clearing the barrier while a countdown is active cancels it.
- Death message: `<player> died for an unknown reason` (custom damage type `fogbarrier:unknown`).
- Within 48 blocks of the border the fog starts to thicken; right at the line, visibility drops almost to zero.
- The barrier affects players only; mobs and items are not affected.

## Map

The web panel map is built from the dimension's Anvil region files (`<world>/region/r.X.Z.mca`, plus the `DIM-1`/`DIM1` folders for the Nether and the End). The mod reads chunk data directly from disk in background web threads and only decodes the top non-air block of every column (plus its biome tint), so it shows what is actually in the world — custom terrain generation, modded blocks and structures included. The map does not use the world seed to draw terrain.

- Areas with no generated chunks are filled with a neutral dark colour.
- The map never loads or generates chunks through the server; it only reads files and has no effect on the world or on gameplay.
- Regions are scanned every few seconds, so newly explored areas appear on the map without restarting the server. Already rendered tiles are cached for the lifetime of the server session.

## World data

Barriers are stored in `<world>/fogbarrier/barriers.json` and survive server restarts. The file can be backed up together with the world.

## Security

- The panel runs over plain HTTP without TLS. If the server is reachable from the internet, put it behind a reverse proxy with HTTPS (Caddy/nginx) or forward the port through an SSH tunnel only: `ssh -L 4028:127.0.0.1:4028 user@server`.
- The token is stored in `config/fogbarrier.json` in plain text; do not publish this file. The config is generated at runtime and is never committed to this repository.
- The session cookie is HttpOnly + SameSite=Strict and lives for `sessionHours` hours; after 10 failed login attempts from one IP there is a 5-minute cooldown.

## Building from source

```powershell
.\gradlew.bat test build
```

Requires JDK 21. The project uses ModDevGradle and NeoForge `21.1.268`.

Project layout:
- `src/main/java/dev/fogbarrier/server/WebPanelServer.java` — panel HTTP server and API.
- `src/main/java/dev/fogbarrier/server/web/TileService.java` — renders PNG map tiles from real region files (overview pyramid + on-demand detail cache).
- `src/main/java/dev/fogbarrier/server/web/RegionFileHandle.java` — minimal read-only Anvil region file reader (supports external `.mcc` chunks).
- `src/main/java/dev/fogbarrier/server/web/ChunkTopDecoder.java` — decodes chunk NBT (palettes, biomes, block map colours and biome tints) into a top-block colour/height grid.
- `src/main/java/dev/fogbarrier/barrier/` — polygon math, validation, barrier storage.
- `src/main/java/dev/fogbarrier/server/BarrierServerEvents.java` — deadly barrier: 1-block/10-block thresholds, 3-second countdown, sound and particles.
- `src/main/java/dev/fogbarrier/server/FogBarrierConfig.java` — config loading/creation (port 4028 default, existing file untouched).
- `src/main/resources/data/fogbarrier/damage_type/unknown.json` — custom damage type and death message.
- `src/main/resources/data/minecraft/tags/damage_type/` — tags that make the damage bypass armor/totems/invulnerability.
- `src/main/java/dev/fogbarrier/client/` — sync packet handling and the fog renderer.
- `src/main/resources/assets/fogbarrier/web/` — web UI (Leaflet + JS/CSS).

## Changelog

See [CHANGELOG.md](CHANGELOG.md).

## License

[MIT](LICENSE)
