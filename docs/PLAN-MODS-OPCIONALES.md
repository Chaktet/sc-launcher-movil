# Plan · Optional mods in the phone app («Mods opcionales»)

Asked 2026-12-03 (players via Felix: «¿pueden añadir y quitar mods desde el launcher del móvil, excepto los
obligatorios?»). Felix chose a **curated catalogue**, not free .jar uploads.

## Implementation in 0.1.33

**Ajustes → Extras** uses a fixed catalog in `ScExtras.kt`. The choices are stored per
profile. The launcher checks the installed mod IDs, including provided IDs, before adding any
extra to the arguments for that launch. A bundled mod takes precedence. Disabled extras are
absent from those arguments. A private download cache allows a player to enable them again.

| Pack | Included | Available on request |
| --- | --- | --- |
| SuperLite | None of the four | Voice, emotes, minimap, world map |
| Lite | Voice and emotes | Minimap and world map |
| PRO | All four | None of the four |

The SuperLite r5 archive carries a small index for the emote library. `ScEmotes.kt` checks
its optional ZIP and individual files before installing missing assets. It reuses bundled
emotes from earlier versions or another profile and keeps local edits. Legacy archives
without an index already include the assets.

Enabling voice does not prompt for microphone permission. Players may grant it separately
to talk. The optional touch shortcuts use the default layout and leave custom controls in
place. After two failures with the same set of extras, the next launch can omit them while
preserving the player's choices. A failed fetch leaves the base game available.

The **Todos los idiomas del juego** option is shared across profiles. The SC instance
uses the regular Minecraft 1.21.1 object index. It keeps Spanish, English, the phone's
languages and the saved game language. Select this option before switching to another
language in Minecraft to have every translation available on the next launch. Existing
files are never removed. Unreadable options or an unfamiliar language fall back to the
full set. Multiple entries sharing a hash use the same file and checksum verification.

On a clean installation only, FancyMenu 3.9.14 receives its FM3 migration marker after
the install succeeds. The app checks that the folder did not exist beforehand, the
template matches the shipped FM3 bytes and no FM2 custom GUIs or migration marker exist.
This avoids a first-run rewrite and a redundant screen download on the following launch.
Existing installations, retries and repairs retain FancyMenu's regular migration path.

The emulator exercises the actual settings, permissions, profile changes, interrupted
extraction and restart path. It can verify loading, file identity and button placement.
Audio input quality, sustained heat and the feel of the touch controls require real hardware.

## Original proposal

### Why not free uploads
- A mod that adds blocks/items/entities changes the registries → «Network Protocol Error» on join.
- Cheats (x-ray, ESP, auto-clickers) and crashes would be reported to us as app bugs.
- `ScPack` wipes `mods/` on a from-scratch reinstall (`ScPack.kt` ~242 and ~262), so hand-added jars get lost anyway.

## What it is
1. **Catalogue = client-only mods the PC PRO already ships** that the chosen phone profile does not carry (Móvil and
   Lite: Xaero minimap + world map, Jade, Chat Heads, Better Third Person, Not Enough Animations, LambDynamicLights,
   Continuity, Falling Leaves, Visuality, Subtle Effects, Ambient Sounds, Presence Footsteps, Dynamic Crosshair…; Lite
   also voice chat and emotes). Compatibility with our Sodium/Cobblemon set is already proven on PC, and the versions
   follow the PC PRO by themselves. Final list: Felix.
2. **Server side** (`descargas-auto`): a new step writes `movil/mods-opcionales.json` next to `sc-pack.json`:
   `{ id, nombre, descripcion, peso, perfiles[], depende[], choca[], files[{path, hashes{sha1,sha512}, size, downloads}] }`,
   with entries copied from the PC PRO `modrinth.index.json` (Modrinth CDN only). Rebuilt when PRO changes.
3. **App** (`Sc*` code only):
   - New screen «Mods opcionales» (from Ajustes): one row per mod with name, one-line description, size, a switch;
     the mandatory ones are not listed at all. Design: Codex concept in the launcher's red PokéNav look → Felix approves.
   - Choice saved in prefs per profile. After `install`/`verifyFiles` (`ScPack.kt` ~281), a new
     `ScModsOpcionales.aplica(runDir)` downloads the chosen jars (sha1 check, `ALLOWED_FILE_HOSTS`), adds their
     `depende`, deletes jars it put there and the player turned off. Its own jars are tracked by a list file in the
     instance, so it never deletes a modpack jar.
   - A mod that makes the game close twice in a row (`ScCierre`) is turned off by itself with a notice.
4. **Checks**: CI emulator case (turn one on → jar present and game boots; turn off → jar gone; pack update keeps the
   choice); `sc-ui-check.mjs` screenshot of the screen.

## Size
Medium-large (new screen + new player flow): one player test of the flow, Codex review of the diff (>300 lines likely).
