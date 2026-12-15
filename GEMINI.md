# GEMINI.md — Constitución Arquitectónica de Switchr

> **Documento Rector Obligatorio.** Toda especificación técnica, implementación, refactorización y auditoría en este repositorio (`switchr`, `com.switchr.app`) debe cumplir estrictamente con las invariantes codificadas aquí. En caso de conflicto con convenciones genéricas, este documento prevalece.

---

## 1. Identidad del Proyecto y Lecciones Forenses (`v5.0` → Android 16/17)

- **Proyecto:** Switchr (`com.switchr.app`), reconstrucción limpia y moderna en Kotlin inspirada en el análisis forense del APK legado `v5.0` (`mohammad.adib.switchr`).
- **Dispositivo Objetivo y SDK:**
  - Dispositivo de referencia: **Google Pixel 9** (Android 16–17, pantalla 120 Hz, motor háptico LRA).
  - Toolchain determinístico fijado en **`compileSdk = 36`**, **`targetSdk = 36`**, **`buildToolsVersion = "36.0.0"`** y **`minSdk = 31`**, con compatibilidad plena de runtime en **Android 17 (API 37)**.
  - **Regla de evolución de SDK:** La migración futura de `compileSdk`/`targetSdk` de `36` a `37` debe realizarse mediante un commit explícito y atómico que actualice simultáneamente `Dockerfile.build` (`platforms;android-37`, `build-tools;37.0.0`), `gradle/libs.versions.toml` (AGP compatible) y `app/build.gradle.kts` — **jamás** mediante detección dinámica del entorno.
- **Lecciones Forenses Aplicadas sobre `Switchr v5.0`:**
  1. **Erradicación total de telemetría y red:** Se eliminan Crashlytics, Fabric, SDKs HTTP y todo permiso de red.
  2. **Sustitución de APIs deprecadas:** Se elimina el polling obsoleto de `ActivityManager.getRunningTasks()` en favor de un motor MRU reactivo (`AccessibilityService` + `UsageStatsManager`).
  3. **Corrección del bug `return-void` en Apps Fijadas (`TKT-003`):** Cuando una app fijada aparece también en recientes, jamás debe abortarse la construcción de la lista; debe deduplicarse preservando orden y prioridad sin truncar el historial.
  4. **Ventanas modernas de sistema:** Todo overlay de triggers y conmutación vive bajo `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY` (sin `SYSTEM_ALERT_WINDOW` legado).

---

## 2. Invariante 1 — Privacidad Absoluta, Cero Red y Cero Exfiltración

1. **Prohibición Absoluta de Permisos de Red y Visibilidad Universal:**
   - **Cero** `android.permission.INTERNET`.
   - **Cero** `android.permission.ACCESS_NETWORK_STATE`.
   - **Cero** `android.permission.QUERY_ALL_PACKAGES`.
   - Esta prohibición aplica al manifiesto fuente (`app/src/main/AndroidManifest.xml`), al manifiesto fusionado (`processDebugManifest`) y al APK final (auditado fail-closed por `ManifestSecurityTest` y por `aapt2 dump permissions` en `scripts/verify.sh --check-apk`).
2. **Cero Telemetría:** Prohibido incluir analytics, crash reporters remotos, clientes HTTP, WebSockets o `WebView` con acceso a red.
   - **Modo Debug Local Opt-In (`TKT-013`):** El diagnóstico en vivo de foreground (`Tier 1`/`Tier 2`/`Tier 3`), Shizuku `4B` y gestos (`debugTracingEnabled = false` por defecto en `SwitcherConfig`) opera exclusivamente en RAM mediante un buffer circular acotado (`100` entradas en `DebugTraceHub`), `0` archivos de traza en disco, `0` red, fast-path `@Volatile` con `0` asignaciones cuando está desactivado y `0` inspección de `AccessibilityNodeInfo`, con espejo opcional en `Logcat` (`SwitchrDebug`) y copia manual explícita al portapapeles desde `IconPacksAndDiagnosticsScreen`.
3. **Aislamiento de Backups y Transferencias:**
   - `android:allowBackup="false"` obligatorio en `<application>`.
   - `android:dataExtractionRules="@xml/data_extraction_rules"` obligatorio excluyendo todos los dominios (`root`, `file`, `database`, `sharedpref`, `external`) tanto en `<cloud-backup>` como en `<device-transfer>`.
4. **Visibilidad Explícita de Paquetes (`<queries>`):**
   - Toda consulta a apps instaladas en `targetSdk >= 30` debe declararse explícitamente mediante `<queries>` en `AndroidManifest.xml`:
     - Intent `android.intent.action.MAIN` + categoría `android.intent.category.LAUNCHER` (para `StandardController` y motor MRU).
     - Intent `android.intent.action.MAIN` + categoría `android.intent.category.HOME` (exclusivamente para resolver y excluir launchers de terceros como Nova Launcher del catálogo, historial MRU y apps fijadas evitando el diálogo *"Default launcher resetting"*).
     - En `TKT-004`, los 5 intents estándar de Icon Packs (`org.adw.launcher.THEMES`, `com.novalauncher.THEME`, `com.anddoes.launcher.THEME`, `com.teslacoilsw.launcher.THEME`, `com.fede.launcher.THEME_ICONPACK`).
     - En `TKT-007`, `<package android:name="moe.shizuku.privileged.api" />` en `<queries>` (y `rikka.shizuku.ShizukuProvider` con permiso `android.permission.INTERACT_ACROSS_USERS_FULL` para el SDK oficial `dev.rikka.shizuku`).

---

## 3. Invariante 2 — Separación Estricta de UI (Compose M3 vs. Views/Canvas 120 Hz)

1. **Superficie Settings, Editor Visual y Onboarding (`Activity` UI — `TKT-006`):**
   - Construida exclusivamente con **Jetpack Compose + Material 3 Dynamic Color** bajo el paquete `com.switchr.app.ui.*`.
   - Debe observar el estado del servicio mediante APIs lifecycle-aware (`collectAsStateWithLifecycle()`).
2. **Superficie Triggers y Overlays en Tiempo Real (`TYPE_ACCESSIBILITY_OVERLAY` — `TKT-002`, `TKT-005`, `TKT-008`):**
   - Construida **exclusivamente** con `android.view.View` + `android.graphics.Canvas` nativos optimizados para **120 Hz (`8.33 ms`/frame)**, físicas `SpringAnimation`, scroll `OverScroller` con stretch overscroll nativo de Android 12+ y háptica LRA del Pixel 9 (`PRIMITIVE_TICK`, `PRIMITIVE_LOW_TICK`, `PRIMITIVE_CLICK`, `PRIMITIVE_THUD`).
   - **Prohibición estricta de `ComposeView`** dentro de `SwitchrAccessibilityService` y en cualquier overlay de `TYPE_ACCESSIBILITY_OVERLAY`.
   - **Cero I/O, cero decodificación de bitmaps y cero asignaciones pesadas** dentro de `onDraw()` o `onTouchEvent()`.

---

## 4. Invariante 3 — Política de Accesibilidad, Triggers y Coexistencia con Gestos (`TKT-002`)

1. **Frontera Estricta de Privacidad en `SwitchrAccessibilityService`:**
   - `android:canRetrieveWindowContent="true"`, `android:accessibilityFlags="flagDefault|flagRetrieveInteractiveWindows"` y `android:accessibilityEventTypes="typeWindowStateChanged|typeWindowsChanged"` se habilitan **única y exclusivamente** para consultar geometría de ventanas del sistema mediante `getWindows()` (`AccessibilityWindowInfo.TYPE_INPUT_METHOD` para altura/visibilidad del teclado IME en `1B`, y `TYPE_APPLICATION` para detección de pantalla completa o dividida).
   - **Prohibición absoluta** de invocar `rootInActiveWindow`, `getRootInActiveWindow()`, `event.source`, `getSource()`, `findAccessibilityNodeInfos*` o inspeccionar árboles/texto de `AccessibilityNodeInfo` del usuario (auditado automáticamente en `ManifestSecurityTest`).
   - El `companion object` de `SwitchrAccessibilityService` **jamás** debe retener referencias a `Context`, `Service` o `View`; solo expone `StateFlow<ServiceConnectionState>` inmutable.
   - Los eventos de ciclo de vida y teardown (`onUnbind` / `onDestroy`) están coordinados mediante un token monotónico `sessionId` (`AccessibilitySessionCoordinator`) para impedir que un teardown tardío de una instancia previa sobrescriba una sesión activa nueva y garantizar `0` excepciones propagadas ante fallos del renderer.
2. **Coexistencia con Gestos del Sistema (Predictive Back / `EdgeBackGestureHandler`):**
   - **Hallazgo empírico en Pixel 9 (Android 17):** `EdgeBackGestureHandler` (`InputMonitor` de SystemUI) intercepta toques en los bordes por encima de `TYPE_ACCESSIBILITY_OVERLAY`, y `View.setSystemGestureExclusionRects` es el único mecanismo sin privilegios que evita el robo de punteros (`pilferPointers`). AOSP `DisplayContent` impone un techo máximo de **`200 dp` por borde asignados de abajo hacia arriba (*bottom-up*)**. Las APIs de passthrough de accesibilidad solo afectan a exploración táctil (TalkBack) y quedan prohibidas/retiradas por ineficaces frente a SystemUI.
   - **Estrategia Híbrida Oficial (`BackCoexistenceMode`):**
     - **`STANDARD_200DP_CAP` (default, 100% sin privilegios):** Franja de altura `48..200 dp` (`default = 200 dp`) truncada estrictamente vía `floor(dp * density)` (`dpToPxFloor`) para no exceder jamás el techo AOSP de `200 dp`, posicionable libremente en Y (`topOffsetFraction` `0f..0.90f`; default `0.22f` en vertical y `0.0f` en horizontal) con `systemGestureExclusionRects` 1:1 sobre la vista visible.
     - **`EXTENDED_ABOVE_200DP` (opt-in avanzado con franja unificada dividida):** Permite alturas `> 200 dp` (`extendedHeightFraction` hasta `1.0f`, default `2f / 3f`) cuando el usuario aplica override por ADB (`settings put secure back_gesture_inset_scale_left/right -1`) o futura integración Shizuku (`TKT-007`). En este modo, `ExtendedBackDelegationMode` (`OFF | LEFT_ONLY | RIGHT_ONLY | BOTH_EDGES`, default `BOTH_EDGES`) adjunta una única ventana `TYPE_ACCESSIBILITY_OVERLAY` unificada (`windowBounds`) por borde delegado dividida en zonas disjuntas: la zona `SWITCHER` (`bounds`, única sub-región con `View.setSystemGestureExclusionRects`) y las zonas `DELEGATED_BACK` (`delegatedBackZones`) que despachan `AccessibilityService.performGlobalAction(GLOBAL_ACTION_BACK)` deteniéndose a `24 dp` del borde inferior (`BOTTOM_NAV_SAFE_MARGIN_DP = 24`) o estrictamente en `imeBounds.top` con teclado visible; ante `IME_HIDDEN`/`IME_TRIMMED_BELOW_MIN_HEIGHT` sobrevive en modo Back-only sobre `[top .. imeBounds.top]`, mientras que guardas de borde completo (`ROLE_DISABLED`, `PROFILE_DISABLED`, `LANDSCAPE_AUTO_PAUSED`, `FULLSCREEN`, `5A` `EXCLUDED_APP`) ocultan toda la ventana.
3. **Mejoras Aprobadas de Triggers (`1B`, `1C`, `5A`, `5B`):**
   - **`1B` (`Trim above IME` con corredor `imeBackGapDp` + *Shift-Up*):** Modos `DISABLED | HIDE | TRIM_ABOVE_IME`. En `TRIM_ABOVE_IME` reserva un corredor configurable `imeBackGapDp` (`0..200 dp`, default `100 dp`) por encima de `imeBounds.top` para permitir cerrar el teclado con Predictive Back, **desplazando primero la franja hacia arriba (*shift-up*)** antes de recortarla contra el borde superior (suprimiendo si resta `< 48 dp`) y restaurando la geometría original al cerrarse Gboard (*liveness* garantizado vía `TYPE_WINDOWS_CHANGED`).
   - **`1C` (Bordes Independientes Izq./Der.):** Soporte de roles (`Slide` vs. `Slidebar` directa) y sets de Apps Fijadas compartidos o diferenciados por `EdgeSide` (`LEFT`, `RIGHT`).
   - **`5A` (Whitelist Granular por Borde):** Evaluación `O(1)` en memoria (`NONE | LEFT_ONLY | RIGHT_ONLY | BOTH`) para convivir con *Navigation Drawers*.
   - **`5B` (Perfiles Vertical / Horizontal):** Posición, altura y grosor independientes para `portrait` vs. `landscape`, más opción de auto-pausa en horizontal/juegos.

---

## 5. Invariante 4 — Motor MRU Híbrido, Icon Packs, Acentos `Palette` y Overrides (`TKT-003`, `TKT-004`)

1. **Motor MRU Híbrido (`TKT-003`):**
   - Actualización reactiva ante `TYPE_WINDOW_STATE_CHANGED` filtrando IME, SystemUI, overlays propios, actividades no lanzables y todos los paquetes `Intent.CATEGORY_HOME` (`HomePackageResolver`), con persistencia en DataStore y guarda monotónica ante skew de reloj. Al regresar a un launcher `CATEGORY_HOME`, `MruEngine` actualiza `currentExternalForegroundPackage` sin insertarlo en `mruEntries` para que `Quick Switch` apunte a `App_0` mientras la navegación a Inicio usa exclusivamente `GLOBAL_ACTION_HOME`.
   - **Failsafe MRU de app en pantalla (`TKT-007`):** `mruHistory` se preserva internamente en orden cronológico real, pero tanto `MruListCombiner.buildItems` como la reconciliación síncrona en dos fases (`MruListCombiner.reconcileItemsForLiveForeground`) al inicio del gesto en `SwitcherStateMachine` garantizan que, cuando el usuario está dentro de una app externa no-`HOME` y hay `>= 2` ítems MRU, la app actualmente visible en pantalla jamás aparezca primera sino al final de la sección MRU (`[App_1, ..., App_N, App_0]`), seleccionando `App_1` para conmutación inmediata; al estar en `CATEGORY_HOME`, `App_0` se conserva primera en MRU.
   - Fallback/bootstrap mediante `UsageStatsManager` (`UsageEvents.Event.ACTIVITY_RESUMED`) validado previamente con `AppOpsManager`.
   - Catálogo de acciones nativas sin root y hallazgos empíricos en Google Pixel 9 (Android 17): `HOME`, `BACK`, `RECENTS` y `LOCK_SCREEN` operan de forma nativa vía `AccessibilityService.performGlobalAction`. Empíricamente, `GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN` retorna `false` (`UnsupportedOrRejected`) desde pantalla completa e `Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT` invocado desde `applicationContext` / `AccessibilityService` carece de `Activity` `sourceRecord` en AOSP `ActivityStarter` (abriendo en pantalla completa), por lo que el lanzamiento adyacente estándar requiere un host `Activity` ya en modo multi-ventana (`StandardController.forActivity(activity)`).
2. **Motor de Icon Packs (`TKT-004`):**
   - Parser dual de `appfilter.xml` (`res/xml/` compilado + `assets/` crudo + soporte `<calendar>`), composición `PorterDuff` (`iconback`/`scale`/`iconmask`/`iconupon`), fallback `AdaptiveIconDrawable`/Material You, escucha `LauncherApps.Callback` y doble caché (`LruCache` + disco).
   - **`2A` (`Palette` en Background):** Extracción asíncrona fuera del hilo UI del color de acento dominante (`accentColorArgb`) cacheado junto al bitmap.
   - **`2D` (Override Individual por App):** Mapeo manual `ComponentName -> drawableName` persistido en DataStore con invalidación selectiva y fallback limpio ante actualizaciones o desinstalaciones.

---

## 6. Invariante 5 — Máquina de Estados, `SwitcherRenderer`, 120 Hz y Power-Features (`TKT-005`, `TKT-008`)

1. **Máquina de Estados Pura y Contrato `SwitcherRenderer` (`TKT-005`):**
   - Estados determinísticos: `IDLE → EDGE_TRACKING → SLIDE_ACTIVE ↔ SHUFFLE_BUMP → EDGE_DWELL → SLIDEBAR_OPEN → COMMIT / CANCEL`.
   - Tarjeta retrato `Slide` (`160 × 196 dp` base con escala configurable: `slideCardScale` `0.70..1.40`, `slideIconScale` `0.70..1.35`, `slideTextScale` `0.75..1.40`) **siempre centrada verticalmente** en pantalla (`screenCenterY`) con seguimiento exclusivamente horizontal y halo/etiquetas ajustados sin solapamiento ni clipping; triggers horizontales calibrados de forma 1:1 con los topes de desplazamiento reales de la tarjeta escalada (`originLimitInwardPx = 92 dp` a escala `1.0f`, acotado en pantallas angostas con histéresis `+16 dp`): tras el despegue inicial, el contacto con el tope de origen arma el avance *Alt-Tab* pendiente (`pendingShuffleOnDetach`), soltar en el tope cancela limpiamente (`CANCEL`, con prioridad estricta sobre `QuickFlip` `1A`) preservando la selección, mantener verticalmente quieto (`<= 12 dp` en Y, inmune a *over-push* horizontal) dispara *dwell* hacia `Slidebar` (`140 ms` `EDGE_DWELL` manteniendo `Slide` nítida con `morphProgress = 0f` sin morphing distorsivo → `320 ms` apertura directa con animación nativa `Slide-In + Fade-In` a 120 Hz) preservando esa misma app seleccionada, y **despegar** del tope de origen (`!isAtOriginLimit`) consume `pendingShuffleOnDetach` avanzando a `SHUFFLE_BUMP` y reprogramando `Live Switching` para hacer `COMMIT` al soltar en la banda central neutra, sin disparos espurios en aire libre.
   - `Live Switching` con debounce de `110 ms` y rollback automático a `App_0` ante `CANCEL`.
   - 3 presets visuales de `Slide`: `Material You Tonal`, `Frosted Glass` y `Pure Icon`.
   - Contrato desacoplado `SwitcherRenderer` con pase coalescido `renderFrame(state, viewport)` y telemetría *throttled* a 120 Hz operando sobre modelos inmutables (`SwitcherRenderState` con copia defensiva de `items` y validación estricta de `anchorY`, `morphProgress`, `closeGestureProgress` y `selectedIndex`, más `SwitcherItemModel` con validación de `packageName`, `unreadBadgeCount`, `AppPair` no degenerado y `taskId`).
2. **Reglas de Gestos Direccionales en `Slide`:**
   - **Cruzar al borde opuesto (`Swipe to opposite edge`):** **SIEMPRE fijo = `CLOSE_APP`** al tocar el tope horizontal opuesto de la tarjeta (`oppositeLimitInwardPx = screenWidth - 92 dp` con rampa `2C` progresiva en los últimos `48 dp`, histéresis de desarme `-12 dp` y guarda para pantallas angostas) vía `PrivilegedController` (degradación limpia sin crashes ni bloqueo cuando Shizuku no está activo).
   - **Deslizar hacia abajo (`Swipe Down`):** Configurable en banda fija del **`1/5` (`20%`) inferior de la pantalla** (`rawY > screenBounds.bottom - height * 0.20f`, con guarda anti-falso-disparo acotada por alcanzabilidad física `min(48 dp, max(16 dp, screenBounds.bottom - 12 dp - originY))` cuando el toque inicia dentro de la zona hasta cruzar la banda central o empujar hacia abajo); default = **`HOME`**.
   - **Deslizar hacia arriba (`Swipe Up`):** Configurable por desplazamiento vertical negativo relativo (`ΔY`: `verticalAnchorY - rawY >= effectiveThresholdPx`) con umbral configurable `swipeUpThresholdDp` (`64..160 dp`, default **`96 dp`**), histéresis de desarme de `16 dp` (piso `8 dp`), acote de alcanzabilidad física cerca del borde superior (`min(threshold, max(24 dp, verticalAnchorY - (screenBounds.top + 16 dp)))`) y re-anclaje limpio al tocar/despegar del tope de origen; cuando el toque inicia en el `20%` inferior, la guarda `verticalDownOriginGuarded` exige banda neutra amplia (`>= 24 dp`) sobre `bottomZoneTopPx` antes de desbloquearse por cruce superior, garantizando retorno seguro a `NONE` al regresar desde `Swipe Up` sin disparar `HOME` accidentalmente; default = **`CANCEL`**.
   - **Soltar en la región central neutra (sin haber armado `Swipe Up` por `ΔY` relativo ni `Swipe Down` en el `20%` inferior, fuera del tope de origen y sin tocar el tope opuesto):** Conmuta a la app seleccionada.
   - **Catálogo configurable para Arriba/Abajo (7 opciones):** `NONE`, `CANCEL`, `HOME`, `BACK`, `RECENTS`, `OPEN_SLIDEBAR`, `LOCK_SCREEN`.
3. **Mejoras de Renderizado y Experiencia (`1A`, `1D`, `2B`, `2C`, `2E`, `3A`–`3C`):**
   - **`1A` (`Quick Flip` `<100 ms`):** Flick rápido (`<~80 ms`) sin shuffle conmuta directo a `App_1` con micro-destello y `PRIMITIVE_TICK` (`triggerQuickFlipFeedback`).
   - **`1D` (`Slidebar` Finita de 3 Secciones SIEMPRE Centrada Verticalmente + Expansión Anclada `76 dp → 216 dp` + Escalas + *Bottom-Up*):** Cápsula ampliada (`76 dp` base en `!isLatchedInteractive` con expansión horizontal animada **`76 dp → 216 dp`** en `isLatchedInteractive == true`, personalizable mediante `slidebarWidthScale` `0.75..1.40`, `slidebarMaxHeightFraction` `0.45..0.92`, `slidebarItemScale` `0.75..1.35` y `slidebarTextScale` `0.75..1.40`, clampada a pantalla angosta/baja sin desbordes ni asignaciones en `onDraw()`; slots `64 dp` base, íconos `44 dp` base, footer `Home` `58 dp` base, alto máx. `600 dp` / `78%` por defecto interpolado hasta `92%`) **centrada verticalmente** dentro de `[safeTop .. safeBottom]` dividida en **3 secciones**: (A) Header superior fijo de apps fijadas (siempre visible arriba, no scrollea, con compresión vertical limpia ante overflow extremo), (B) Viewport medio MRU finito (`isCircularCarousel = false`, `0` scroll circular infinito) rotado alrededor del índice MRU anclado en `midPos = (M - 1) / 2` (`+1, +2` hacia abajo y `-1, -2` envueltas arriba), con orden *bottom-up* opcional, scroll inercial finito 120 Hz (`OverScroller` + stretch overscroll `EdgeEffect` + *fading edges* acotados al viewport MRU) y auto-scroll continuo en extremos `~48 dp` deteniéndose en `0f`/`maxScrollPx`, y (C) Footer fijo `Home` al pie.
   - **`2B` (Entrada Nativa Limpia `Slide → Slidebar` 120 Hz):** Sin morphing distorsivo durante `EDGE_DWELL` (`morphProgress = 0f` en `140..319 ms`); al completar `320 ms`, `Slidebar` entra directamente con animación nativa `Slide-In + Fade-In` (`SpringValue1D` a 120 Hz, `0` asignaciones por frame) y `morphProgress = 1f`.
   - **`2C` (Feedback Progresivo de Cierre):** Interpolación continua (`closeGestureProgress` en `0f..1f`) hacia `errorContainer` + ícono `✕` + pulso háptico `PRIMITIVE_THUD`.
   - **`2E` (Micro-Badges Locales):** `SwitchrNotificationListenerService` opcional (estrictamente `0` `INTERNET`) exponiendo `StateFlow<Map<String, Int>>` para `unreadBadgeCount`.
   - **`3A` (Acciones Directas en `Slidebar`):** Swipe horizontal para cerrar/remover app y *long-press* popover (*Fijar/Desfijar*, *Pantalla Dividida*, *Info de la App*).
   - **`3B` (*App Pairs*):** Pares de apps fijadas (`secondaryPackageName != packageName`) lanzadas en pantalla dividida. El inicio programático de Split-Screen desde pantalla completa en Android 17 (Pixel 9) queda diferido a investigación privilegiada en `TKT-007` (Shizuku) / `TKT-008` tras verificarse que `GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN` retorna `false` desde fullscreen.
   - **`3C` (Búsqueda Rápida `🔍`):** Botón discreto opcional en `Slidebar` para filtrar y abrir apps instaladas instantáneamente.
   - **Transición Configurable al Cambiar de App (`TKT-010` — `AppLaunchTransitionMode`):** 2 modos persistidos en `SwitcherConfig` (`SYSTEM_DEFAULT` e `INSTANT_NONE` vía `Intent.FLAG_ACTIVITY_NO_ANIMATION`, con decodificación DataStore retrocompatible que mapea presets legados o valores desconocidos a `SYSTEM_DEFAULT`), propagados por `StandardController`, `ShizukuController` y `AppSwitcherActionCoordinator` respetando `WMShell` en Android 16/17.

---

## 7. Invariante 6 — Contrato `PrivilegedController` y Resiliencia Shizuku (`TKT-007`)

1. **Modo Estándar por Defecto:**
   - `StandardController` es la implementación activa por defecto y no requiere Shizuku ni privilegios especiales.
   - Usa el seam puro `AppLaunchStrategy` para mantener la lógica de lanzamiento desacoplada y testeable en JVM pura sin `android.jar` mockeado.
   - `closeApp` retorna `CloseAppResult.UnsupportedInStandardMode` y `queryRunningPackages` retorna `emptySet()` de forma segura.
2. **Shizuku Opt-In Fail-Safe con *Circuit Breaker* y Dos Niveles (`TKT-007` — `4A`–`4C`):**
   - `ShizukuController` (`dev.rikka.shizuku:api/provider:13.1.5`) es estrictamente opt-in (`shizukuEnabled = false` por defecto), utiliza lecturas `@Volatile` `O(1)` (`0` IPC/PM en el hilo UI) y desacopla toda ejecución de lanzamiento/cierre/rollback/acción global de `SwitcherSessionCoordinator` mediante una cola FIFO serializada (`SwitcherActionExecutor` en `Dispatchers.IO`).
   - Opera en dos niveles compatibles con Android 16/17 (API 37): **Nivel 1 Binder** (`ShizukuBinderWrapper` + desempaquetado uniforme de `InvocationTargetException`) con caída transparente ante bloqueos reflectivos *hidden-API* (`ShizukuHiddenApiRestrictedException`) o drift `LinkageError` a **Nivel 2 `/system/bin/cmd activity` (`argv` puro sin `sh -c`)** previa validación estricta con `PackageTokenValidator`. El *Circuit Breaker* inspecciona toda la cadena causal y abre instantáneamente ante `DeadObjectException` o `SecurityException`, degradando a `StandardController` con `0` crashes.
   - **`4A`:** Lanzamiento privilegiado eliminando la pausa `stop-app-switches` de 5s post-Home, propagando `AppLaunchTransitionMode` (`SYSTEM_DEFAULT` o `INSTANT_NONE` vía `Intent.FLAG_ACTIVITY_NO_ANIMATION` en Nivel 1 Binder y `-f` en Nivel 2 Shell).
   - **`4B` y Pipeline Foreground/MRU de 3 Capas (`TKT-014`):** Consulta acotada con caché TTL de `2_000 ms` estampada pre-IPC e invalidable mediante `runningTasksCacheEpoch` (`invalidateRunningTasksCache()`) coordinada reactivamente en `Dispatchers.IO` (`PrivilegedMruSyncCoordinator`) para `isRunningInMemory`/`taskId`, con limpieza inmediata al salir de `ShizukuReady`. En `parseShellStackList` (`TKT-011`) se excluye estrictamente `mHiddenTasks=[...]` (mono y multilínea), se acota `dumpsys activity recents` a `Recent tasks:` con guarda de indentación y rechazo de líneas `<campo>=Task{`, se extrae `visible=(true|false)` y `buildSnapshotFromTasks` publica `isTopTaskVisible = (firstVisibleLivePkg != null)` priorizando `isVisible && hasLiveActivities`. Asimismo, `ForegroundResolutionCoordinator` unifica: (1) `WindowPackageTracker` acotado en RAM con reconciliación sobre `TYPE_WINDOWS_CHANGED` y `GESTURE_DOWN`, (2) confirmación optimista post-lanzamiento (`PendingLaunchState`, `onLaunchConfirmed` / `onGlobalHomeConfirmed` y arbitraje por timestamps entre `tier1` y `tier2` filtrado por `isTopTaskVisible`), y (3) filtro de cierres fantasma `REASON_REJECTED_STALE_MISSING_WINDOW` en `WindowSnapshotAnalyzer` preservando *starting windows* legítimas y `App_0` desde `CATEGORY_HOME` y `MainActivity`.
   - **`4C`:** Cierre completo con guardas de paquetes protegidos (`ownPackage`, `systemui`, `android`, `moe.shizuku.privileged.api`, `CATEGORY_HOME`), `force-stop` + `removeTask(taskId)` cuando esté soportado en API 37 (degradando limpio a `force-stop`), limpieza síncrona de foreground y poda inmediata en `MruEngine` preservando apps fijadas.

---

## 8. Invariante 7 — Toolchain Docker Determinístico, Serialización `flock` y Gobernanza

1. **Compilación y Verificación Hermética:**
   - Toda compilación, lint, tests unitarios y auditoría de permisos ocurre dentro de Docker (`Dockerfile.build`: Ubuntu 24.04, JDK 21, Gradle `8.13` verificado por SHA-256, Android SDK `platforms;android-36`, `build-tools;36.0.0`, `platform-tools`, con `android.builder.sdkDownload=false`).
   - Gate oficial único: `bash scripts/verify.sh` (ejecuta `bash -n`, construye/reutiliza imagen por SHA-256 de `Dockerfile.build`, serializa acceso a `switchr-gradle-cache` en el host mediante `flock -w 240`, ejecuta `./gradlew --no-daemon --build-cache testDebugUnitTest lintDebug assembleDebug` con re-ejecución garantizada de `Test` sin falsos `UP-TO-DATE`/`FROM-CACHE`, y valida el APK con `verify.sh --check-apk`).
2. **Despliegue Desacoplado:**
   - El despliegue a Google Pixel 9 por ADB WiFi se realiza exclusivamente vía `bash scripts/deploy.sh` envolviendo `/usr/local/lib/android-platform-tools/adb` con validación fail-closed de flags, puertos `1..65535` y respuestas de estado/instalación.
3. **Portabilidad y Worktrees:**
   - Prohibido hardcodear rutas absolutas del repositorio en scripts, configuración Gradle o tests.
   - Prohibido incluir `.agents` o `AGENTS.md` en `.gitignore` (el aislamiento de herramientas de agentes vive exclusivamente en `.git/info/exclude`).
