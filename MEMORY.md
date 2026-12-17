# MEMORY.md — opencode-android

Decisiones vigentes y flujo acordado con el usuario. Reglas operativas, gates y arquitectura en `AGENTS.md`.

## Flujo de corrección verificado

Ante un fallo reportado desde el dispositivo:

1. reproducir y medir;
2. causa raíz con archivo:línea y paridad con iOS (`docs/parity/`);
3. fix mínimo y localizado, sin tocar el visor del transcript si el fallo es de la galería;
4. test que fije la invariante;
5. gate `scripts/check.sh :feature:session :app`;
6. verificación visual en `emulator-5554` con capturas 390x844 y 1280x800;
7. `tester` M2 en sesión limpia sobre el diff;
8. release `vX.Y.Z` solo con aprobación explícita, tag desde la rama si la PR sigue abierta, asset APK + sha256 y actualización in-app.

Prohibido adb al móvil real; la instalación es por el updater in-app.

## Builds locales

- Compilar siempre `:app:assembleSideload` (nunca `:app:assembleDebug`) para el Pixel 9a: replica el CI (`isDebuggable=false`, R8 completo, Baseline Profiles, solo `arm64-v8a`, sin `compose-ui-tooling`) y con la firma debug local (`~/.android/debug.keystore`, `2267581c…`) instala encima de la app actual. `assembleDebug` mantiene ART en modo depuración y desactiva la optimización de R8 (medido: 44,3 % de main thread en idle frente a la fluidez del sideload).
- Usar `scripts/sideload-local.sh` (`ANDROID_HOME=/home/ovreuc/Android/Sdk`): sella el `versionCode` instalado (fallback: último release) y un `versionName` `<última>-local.<sha>`, nunca el del próximo release.
- Las pruebas locales no crean releases en GitHub: se instalan con el updater in-app desde una release existente o con el instalador del perfil de trabajo; una release temporal se borra con `gh release delete --cleanup-tag` al confirmar la instalación.

## Releases

- SemVer `vX.Y.Z` calculado por `ci.yml` desde el último tag (no `GITHUB_RUN_NUMBER`); `versionCode = 100000 + X*1000000 + Y*1000 + Z` (contrato desde `v0.3.0`, sin mapeo anterior; `X<=2000`, `Y,Z` en 0..999).
- El workflow `Release` (Play) está desactivado: la única release es el sideload, firmado con `SIDELOAD_KEYSTORE_BASE64` (mantener la clave: cambiarla rompe las actualizaciones de las apps instaladas).
- Los 25 tags heredados de upstream se borraron en origin (el clon local conserva tags heredados; no usarlos para versionar); publicadas v0.3.0 a v0.3.16 (2026-12-17).

## Upstream sync (`anomalyco/opencode-android`)

- Remote `upstream` = `https://github.com/anomalyco/opencode-android.git`; último commit de `upstream/dev` integrado: `a70067710` (2026-12-09).
- Sync: rama desde `origin/dev` actualizado; si falta la ascendencia upstream, `git merge -s ours <tip upstream ya integrado>` (p. ej. `0554f8938`) y después `git merge upstream/dev`; resolver conflictos conservando las features propias (tema Nocturne, dictado Parla, timestamps, grupos de tools, media window, semver/sideload, reconnect).
- El PR de sync a `dev` se mergea con merge commit (no squash), como excepción al default de `AGENTS.md`, para conservar la ascendencia upstream y evitar los ~165 conflictos falsos que provoca el squash.
- Gate completo `scripts/check.sh` antes del PR; con aprobación explícita del usuario, merge a `dev` publica la siguiente release sideload `vX.Y.Z` por CI. Tags propios `v0.3.x`; no importar tags `v0.8.x` de upstream.
