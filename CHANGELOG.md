# Changelog

All notable changes to Fog Barrier are documented in this file.

## [1.1.0] - 2026-12-24

### Changed
- The barrier no longer pushes players back: crossing it now kills.
- Crossing the barrier by 1 block or more starts a 3-second countdown; returning inside does not cancel it.
- Going more than 10 blocks past the barrier causes instant death.
- Countdown effects: triple spiral of colored dust particles (purple to red-orange), `end_rod`, `reverse_portal`, and a rising Warden charge sound (volume and pitch increase every 0.5 s).
- Death effects: `sonic_boom` particle, dust/sparks burst, and `warden.sonic_boom` sound, sent to all players within 32 blocks.
- Custom damage type `fogbarrier:unknown` (never scaled, bypasses armor, shields, enchantments, resistance, invulnerability, cooldowns, effects and wolf armor).
- Death message: `<player> died for an unknown reason`.
- Disabling or clearing the barrier cancels active countdowns.

### Unchanged
- Client-side fog at the border (thickens within 48 blocks, nearly opaque at the line).
- Web panel, biome seed map, config handling (default port 4028, existing config left untouched).

## [1.0.1] - 2026-12-23

### Changed
- Default web panel port is now `4028`.
- An existing `config/fogbarrier.json` is never overwritten or modified; defaults apply only when creating a new config.

## [1.0.0] - 2026-12-22

### Added
- Initial release: polygonal world barrier per dimension, embedded web panel with token login, biome seed map, client-side border fog.
