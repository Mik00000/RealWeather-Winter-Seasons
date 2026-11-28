<p align="center">
  <img src="src/main/resources/icon.png" alt="RealWeather: Winter & Seasons" width="96" />
</p>

# RealWeather: Winter & Seasons (`realweather`)

A lightweight, **zero-block / zero-item** real-world weather and winter atmosphere mod for Minecraft (`NeoForge`, `Forge`, `Fabric`).  
Safe to drop into existing worlds and safe to remove at any time without corrupting blocks or saves.

## Supported Versions & Loaders

Download ready-to-play `.jar` builds from the **[Releases](../../releases/latest)** page:

| Minecraft | NeoForge | Forge | Fabric |
| :--- | :---: | :---: | :---: |
| **1.21.1** | `realweather-neoforge-1.21.1-1.0.0.jar` | — | `realweather-fabric-1.21.1-1.0.0.jar` |
| **1.21.4** | `realweather-neoforge-1.21.4-1.0.0.jar` | — | `realweather-fabric-1.21.4-1.0.0.jar` |
| **1.20.1** | — | `realweather-forge-1.20.1-1.0.0.jar` | `realweather-fabric-1.20.1-1.0.0.jar` |

*(Requires no external library mods; Forge 1.20.1 bundles MixinExtras via Jar-in-Jar.)*

## Third-Party API & Privacy Notice

When `realWeatherEnabled = true` (default), the **server** (or singleplayer host) periodically makes outbound **HTTPS-only** requests to third-party web services:

- **Weather & Geocoding:** [Open-Meteo](https://open-meteo.com/) (`api.open-meteo.com`, `geocoding-api.open-meteo.com`) with automatic [wttr.in](https://wttr.in/) fallback.
- **Optional IP Geolocation (`cityName = "auto"`):** [ipapi.co](https://ipapi.co/) with [ipwho.is](https://ipwho.is/) fallback, used to resolve approximate city coordinates from the server's public IP.

**Privacy & Control:**
- Multiplayer clients **never** contact external APIs directly; only the server polls weather data and syncs compact weather state packets to clients.
- No personal data, usernames, or Minecraft world data are sent—only the configured city name or approximate coordinates.
- To disable IP geolocation completely, set `cityName` to a fixed city (e.g. `"Kyiv"`) or `"fallback"`/`realWeatherEnabled = false` in config.
- All requests enforce HTTPS, disable HTTP redirects, use short timeouts, and bound response sizes.

## Features

- **Real-World Weather, Snow Depth & Offline Thaw Sync:** Polls **Open-Meteo** (with automatic **wttr.in** fallback) using a city name or `auto` HTTPS IP geolocation (`ipapi.co` + `ipwho.is`). Ground snow and snowfall buildup scale directly from Open-Meteo `snow_depth` (with natural `0.60x–1.45x` drift variation so in-game snow matches outside), seamlessly sync newly visited chunks (`ChunkEvent.Load`) so there are no snow/ice borders, and check missed hourly history (`past_days`) on startup so overnight thaws (`> meltTemperatureC`) still clear old snow even if it freezes again by morning.
- **3-State Precipitation & Smart Melt Threshold:**
  - `<= 0.0°C`: Snowfall, uneven snowdrifts (up to `3` blocks / 24 layers via smooth 2D noise), and water freezing.
  - `0.0°C .. 1.5°C` (`meltTemperatureC`): Wet snow in air; existing ground snow holds steady without melting prematurely.
  - `> 1.5°C` (or warm rain): Snow layers and sky-exposed ice gradually melt; `> 3.0°C` switches to real rain and WMO thunderstorms (`95, 96, 99`).
  - `overcastFlurryIntensity = 0.0` by default (snows only during real precipitation; configurable for light flurries under heavy cloud cover).
- **Disables Vanilla Weather Cycle:** Prevents random vanilla storms and sleep-induced weather resets in the Overworld while real weather is active.
- **Interactive Snow & Ice Physics:**
  - **Snow Trampling & Hand Scooping:** Walking on multi-layer snow compresses it down to 1 layer (keeping footpaths clear); right-clicking snow layers with an empty hand scoops a snowball.
  - **Smooth & Natural Drifts:** Neighbor-clamped smoothing, windward wall buildup (`+4` layers), dappled under-tree snow beneath leaves, and wind-blown snow creeping `1–4` blocks under open-sided roofs and high overhangs depending on wind and roof height.
  - **Warm Melting:** Snow layers and sky-exposed ice gradually melt above freezing.
  - **Fragile Ice:** Thin ice over water can crack under sprinting/falling players above `-5°C` (*Frost Walker* protects).
  - **Heat Sources & Machinery Protection:** Vanilla and modded heat sources (`blaze_burner`, `stove`, `campfire`, `furnace`, `light >= 12`) keep a configurable radius clear; rails, tracks, and Create machinery (`belt`, `shaft`, `cogwheel`, `funnel`, `depot`, etc.) are protected from snow buildup (customizable in config).
- **Altitude Cold & Optional IRL Clock:** Cooler temperatures above `y = 120` (`-1°C` per 16 blocks) for mountains and airships; optional `syncRealTime` sun/moon sync.
- **Winter Visuals & Audio:** Frosted grass/foliage/water tints, cold breath particles (`<= 0°C`), tree-shake snow, overhang snow drip, ground blizzard snowflakes, wind gusts, and non-damaging screen frost (`<= -10°C`, disabled indoors, near heat, or with 2+ leather armor pieces).
- **Localization:** English (`en_us`) and Ukrainian (`uk_ua`) included.

## Commands (OP Level 2)

- `/realweather status` — Show current location, temperature, wind speed, mode, and freeze/melt state.
- `/realweather sync` — Trigger an immediate weather fetch.
- `/realweather city <name|auto>` — Switch city and sync immediately.
- `/realweather mode <auto|snow|rain|thunder|clear|vanilla> [minutes]` — Override weather (optionally with an auto-expiring timer).
- `/realweather offset <hours>` — Shift synced weather (and IRL clock if enabled) by `-24..+24` hours (`0` = live).
- `/realweather vanilla [minutes]` — Temporarily restore vanilla Minecraft weather.

## Mod Compatibility

No hard dependencies. Optional runtime compatibility is built in for:

- **Shaders (`Iris` / `Oculus`):** Automatically yields fog control when a shaderpack (e.g. Complementary) is active (`fogWithShaders = false`).
- **Seasons (`Serene Seasons`, `Ecliptic Seasons`, `Fabric Seasons`):** Default `seasonsBehavior = "SYNC_REAL_DATE"` syncs seasons to the real calendar and hemisphere (`RESPECT_SEASONS` and `OVERRIDE` also available).
- **Temperature Survival (`Cold Sweat`, `Tough As Nails`, `Legendary Survival Overhaul`, `Homeostatic`):** Provides clean base ambient temperature via `Biome.getBaseTemperature()` and TAN's positional modifier, yielding the screen frost overlay.
- **HUD & Tooltips (`Jade`):** Native snow/ice temperature & fragile ice tooltips + `F3` debug weather line.
- **Physics Ships & Contraptions (`Sable`):** Resolves plot-local blocks to real-world altitude (`y > 120` airship cold & snow retention), checks deck orientation so inverted/capsized hulls don't catch snow upside-down, and maps player feet/warmth onto moving decks for snow trampling, fragile ice, and ship heat sources.
- **Distant Horizons (`3.3.3+`):** Live LOD ice and snow coloring via DH API block-color overrides (`distantHorizonsIntegration`, `distantHorizonsRefreshSeconds`) without mutating DH's chunk database.
- **Voxy (`0.2.x`, Fabric via Connector & NeoForge ports):** Live GLSL LOD snow and ice rendering (`voxyIntegration`, Iris-compatible) via `SceneUniform` padding without mutating Voxy's disk cache.
- **Atmosphere & Weather (`Particle Rain`, `Snow! Real Magic!`, `Immersive Weathering: Renewed`, `AmbientSounds 6`, `Fog`, `WinterParticles`, `Breath.`, `Simple Clouds`, `Weather2`, `The Weather Update`, `LocalizedWeather`):** Yields overlapping fog, particles, wind sounds, or storm loops automatically; with `Snow! Real Magic!`, live snowlogging on stairs/fences/plants stays in SRM while RealWeather keeps `snow_depth` cover, smooth drifts, heat/Create protections, and IRL melt temperature active.

## Configuration

- **NeoForge / Forge:** `config/realweather-common.toml`
- **Fabric:** `config/realweather.json`

## Feedback & Bug Reports

Found a bug, visual glitch, or have an idea for a new feature or mod compatibility?  
I would be very happy to hear your **bug reports, suggestions, and feedback** — please open an issue on **[GitHub Issues](../../issues)**!

## License

[MIT License](LICENSE)
