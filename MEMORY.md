# MEMORY.md — opencode-android

Decisiones vigentes y flujo acordado con el usuario; reglas operativas, gates y arquitectura en `AGENTS.md`.

## Flujo de corrección verificado

Fallo reportado desde el dispositivo:

1. reproducir y medir;
2. causa raíz con archivo:línea y paridad con iOS (`docs/parity/`);
3. fix mínimo y localizado, sin tocar el visor del transcript si el fallo es de la galería;
4. test que fije la invariante;
5. gate `scripts/check.sh :feature:session :app`;
6. verificación visual en `emulator-5554` con capturas 390x844 y 1280x800;
7. `tester` M2 en sesión limpia sobre el diff;
8. mergear a `dev` publica la release `vX.Y.Z` por `ci.yml` con el OK del merge (ver Releases); asset APK + sha256; actualización in-app.

Prohibido adb al móvil real; instalación por updater in-app.

## Builds locales

- Compilar siempre `:app:assembleSideload` (nunca `:app:assembleDebug`) para Pixel 9a: replica CI (`isDebuggable=false`, R8 completo, Baseline Profiles, solo `arm64-v8a`, sin `compose-ui-tooling`); firma debug local (`~/.android/debug.keystore`, `2267581c…`); instala sobre la app actual. `assembleDebug`: ART en modo depuración, sin optimización R8 (medido: 44,3 % de main thread en idle frente a fluidez sideload).
- Usar `scripts/sideload-local.sh` (`ANDROID_HOME=/home/ovreuc/Android/Sdk`): sella `versionCode` instalado (fallback: último release) y `versionName` `<última>-local.<sha>`, nunca el del próximo release.
- Pruebas locales no crean releases en GitHub: instalar con updater in-app desde una release existente o instalador del perfil de trabajo; release temporal se borra con `gh release delete --cleanup-tag` al confirmar la instalación.

## Releases

- SemVer `vX.Y.Z` por `ci.yml` desde último tag (no `GITHUB_RUN_NUMBER`); `versionCode = 100000 + X*1000000 + Y*1000 + Z` (contrato desde `v0.3.0`, sin mapeo anterior; `X<=2000`, `Y,Z` en 0..999).
- Push a `dev` (merge con el OK del usuario) publica la release: `ci.yml` firma el sideload y crea `vX.Y.Z` con `--target $GITHUB_SHA`; el OK del merge incluye la publicación, sin OK de release aparte ni tag manual; tras el merge se verifica el run de `dev` y se comunica la versión publicada.
- Workflow `Release` (Play) inactivo: única release es el sideload, firmado con `SIDELOAD_KEYSTORE_BASE64` (mantener la clave: cambiarla rompe actualizaciones de apps instaladas).
- 25 tags heredados de upstream borrados en origin (el clon local conserva tags heredados; no usarlos para versionar); publicadas v0.3.0 a v0.3.16 (2026-12-17).

## Upstream sync (`anomalyco/opencode-android`)

- Remote `upstream` = `https://github.com/anomalyco/opencode-android.git`; último commit de `upstream/dev` integrado: `a70067710` (2026-12-09).
- Sync: rama desde `origin/dev` actualizado; si falta ascendencia upstream, `git merge -s ours <tip upstream ya integrado>` (p. ej. `0554f8938`) y luego `git merge upstream/dev`; resolver conflictos conservando features propias (tema Nocturne, dictado Parla, timestamps, grupos de tools, media window, semver/sideload, reconnect).
- PR de sync a `dev` con merge commit (no squash), excepción al default de `AGENTS.md`, para conservar ascendencia upstream y evitar los ~165 conflictos falsos del squash.
- Gate completo `scripts/check.sh` antes del PR; con aprobación explícita del usuario, merge a `dev` publica la siguiente release sideload `vX.Y.Z` por CI. Tags propios `v0.3.x`; no importar tags `v0.8.x` de upstream.
