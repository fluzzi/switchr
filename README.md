# Switchr

**Switchr** (`com.switchr.app`) es un conmutador de aplicaciones moderno y **100% offline** para Android 12–17 (diseñado y optimizado para pantallas **120 Hz** y motor háptico LRA como en Google Pixel 9), inspirado en el análisis forense de Switchr v5.0 y reconstruido desde cero en Kotlin con aislamiento estricto de privacidad.

Repositorio oficial: `https://github.com/fluzzi/switchr`

---

## Características Principales

- **Superficie de Overlays Nativa a 120 Hz (`View + Canvas`):**
  - **Slide:** Tarjeta flotante centrada verticalmente con físicas `SpringAnimation`, *Live Switching* (`110 ms` + rollback automático), *Quick Flip* (`<80 ms`) y acciones configurables arriba/abajo más cierre en borde opuesto.
  - **Slidebar:** Barra finita de 3 secciones (*Apps Fijadas*, *MRU anclado al centro del pulgar* y *Inicio*), expansión animada, micro-badges locales de notificaciones (`2E`), *App Pairs* / *Split-Screen* (`3B`) y búsqueda rápida `🔍` (`3C`).
- **Configuración en Jetpack Compose + Material 3 Dynamic Color:**
  - Editor visual interactivo de triggers en bordes izquierdo/derecho (`1C`), política inteligente sobre teclado IME (`1B`), listas de exclusión por borde (`5A`) y perfiles Portrait/Landscape (`5B`).
- **Motor MRU Híbrido Multi-Perfil + PWAs/WebAPKs:**
  - Seguimiento reactivo basado en `AccessibilityService` + bootstrap vía `UsageStatsManager`, con soporte aislado para perfil Personal/Trabajo y WebAPKs independientes.
- **Icon Packs + Formas Adaptive (`2F`):**
  - Soporte dual `appfilter.xml`, composición `PorterDuff`, extracción de acentos `Palette`, overrides individuales (`2D`) y máscaras/formas Adaptive + *Reshape Legacy Icons*.
- **Coexistencia con Gestos del Sistema e Integración Opcional Shizuku:**
  - Modo estándar `<= 200 dp` compatible sin privilegios con Predictive Back y modo extendido opcional con delegación de Back o control vía **Shizuku** (`4A`–`4D`).

---

## Garantías de Privacidad Verificables

Switchr se audita automáticamente en cada build mediante `ManifestSecurityTest` y `scripts/verify.sh` (`aapt2 dump permissions` + `apksigner`):

| Garantía | Implementación y Auditoría |
|---|---|
| **Cero acceso a red** | Prohibición fail-closed de `android.permission.INTERNET` y `android.permission.ACCESS_NETWORK_STATE`. |
| **Cero visibilidad universal** | Prohibición fail-closed de `android.permission.QUERY_ALL_PACKAGES`; consultas declaradas explícitamente en `<queries>`. |
| **Cero auto-instalador** | Prohibición fail-closed de `android.permission.REQUEST_INSTALL_PACKAGES`; las actualizaciones se delegan fuera de la app. |
| **Cero telemetría ni backups** | `android:allowBackup="false"`, `data_extraction_rules.xml` bloqueando nube/transferencias y trazas debug exclusivamente opt-in en RAM. |
| **Sin lectura de contenido UI** | `SwitchrAccessibilityService` nunca invoca `getRootInActiveWindow()`, `event.source` ni `findAccessibilityNodeInfos*`; solo lee geometría de `getWindows()`. |

---

## Instalación y Actualizaciones Offline (Obtainium + GitHub Releases)

Dado que Switchr carece por diseño de permisos de red y de instalación de paquetes, las actualizaciones se gestionan externamente mediante **GitHub Releases** o **[Obtainium](https://github.com/ImranR98/Obtainium)** (recomendado).

### Opción recomendada: Obtainium

1. Instala **Obtainium** en tu dispositivo.
2. En Switchr, ve a la pestaña **Iconos → Versión y Actualizaciones Offline** y toca **«Copiar URL para Obtainium»** (o copia manualmente `https://github.com/fluzzi/switchr`).
3. En Obtainium, pulsa **Añadir app**, pega la URL del repositorio y guarda (Obtainium detecta automáticamente los APKs firmados en GitHub Releases).
4. **Opcional (actualizaciones silenciosas):** si usas **Shizuku**, puedes configurar Shizuku como instalador dentro de Obtainium para actualizar Switchr de forma desatendida sin conceder permisos de instalación a Switchr.

### Instalación inicial en Android 16/17 (Ajustes Restringidos)

Al instalar un APK fuera de una tienda con sesión gestionada, Android bloquea temporalmente el Servicio de Accesibilidad y el acceso a Datos de Uso:

1. Instala `Switchr-v<version>-release.apk` desde [GitHub Releases](https://github.com/fluzzi/switchr/releases/latest) o desde Obtainium.
2. Abre **Ajustes del sistema → Apps → Switchr** (o pulsa **Info de la app** en el asistente inicial de Switchr).
3. Toca el menú **⋮** arriba a la derecha y selecciona **Permitir ajustes restringidos**.
4. Activa el Servicio de Accesibilidad de Switchr y, opcionalmente, el acceso a Datos de Uso y Notificaciones.

---

## Verificación Criptográfica de Descargas

Cada release en GitHub publica dos artefactos:
- `Switchr-v<version>-release.apk`
- `Switchr-v<version>-release.apk.sha256`

Verifica la integridad SHA-256 y la firma v2/v3 del APK descargado antes de instalarlo:

```bash
sha256sum -c Switchr-v<version>-release.apk.sha256
apksigner verify --verbose --print-certs Switchr-v<version>-release.apk
```

En la salida de `apksigner`, confirma que verifica mediante **APK Signature Scheme v2 o v3** y que el certificado no corresponde a `CN=Android Debug`. También puedes auditar los permisos con:

```bash
aapt2 dump permissions Switchr-v<version>-release.apk
```

---

## Compilación Determinística con Docker y Publicación CI/CD

El proyecto compila de forma hermética en Docker (`Dockerfile.build` con JDK 21, Gradle `8.13` y Android SDK 36):

```bash
# Suite unitaria JVM, lintDebug, assembleDebug y auditoría de permisos
bash scripts/verify.sh

# Release firmado localmente (requiere SWITCHR_KEYSTORE_PATH/PASSWORD, SWITCHR_KEY_ALIAS/PASSWORD)
bash scripts/release.sh --version-name 1.0.1 --version-code 10001

# Despliegue local por ADB / ADB WiFi
bash scripts/deploy.sh --connect <host>:<port>
```

`scripts/release.sh` publica de forma atómica en `dist/`:
- `dist/Switchr-v<version>-release.apk`
- `dist/Switchr-v<version>-release.apk.sha256`

### Automatización en GitHub Actions (`.github/workflows/release.yml`)

Para habilitar la publicación automática de releases firmados al crear un tag SemVer (`vMAJOR.MINOR.PATCH`), configura estos 4 **GitHub Repository Secrets**:

| Secret | Descripción |
|---|---|
| `SWITCHR_KEYSTORE_BASE64` | Contenido del keystore de release en Base64 en una sola línea (`base64 -w 0 release.jks`). |
| `SWITCHR_KEYSTORE_PASSWORD` | Contraseña del keystore. |
| `SWITCHR_KEY_ALIAS` | Alias de la clave de firma dentro del keystore. |
| `SWITCHR_KEY_PASSWORD` | Contraseña de la clave privada. |

Al hacer push de un tag SemVer estricto (`v1.0.1`, `MINOR <= 99`, `PATCH <= 99`), el workflow:
1. Valida el tag y calcula `versionCode = MAJOR * 10000 + MINOR * 100 + PATCH`.
2. Decodifica el keystore en un archivo temporal `0600` y ejecuta `scripts/release.sh` dentro del builder Docker oficial.
3. Verifica el sidecar `.sha256`, elimina el keystore temporal siempre (`if: always()`) y publica el Release con `gh release create --verify-tag`.
