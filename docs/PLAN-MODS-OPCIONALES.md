# Plan · Optional mods in the phone app («Mods opcionales»)

Asked 2026-12-03 (players via Felix: «¿pueden añadir y quitar mods desde el launcher del móvil, excepto los
obligatorios?»). Felix chose a **curated catalogue**, not free .jar uploads.

## Why not free uploads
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
