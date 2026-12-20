# VisorFlashGrid (Kotlin + Rust)

Galería y visor de fotos y videos **100 % local, privado y sin conexión** para Android (probado en Motorola con **Android 17 / API 37**), diseñado con **arquitectura híbrida** enfocada en arranque instantáneo y fluidez con bibliotecas de miles de archivos.

> **Cero permiso `INTERNET`:** ningún dato, foto o telemetría sale del dispositivo.

---

## Características Principales

### Navegación y Rendimiento
- **Arranque instantáneo en 2 fases:** el índice persistente en `redb` (Rust) muestra la cuadrícula al instante y sincroniza cambios con `MediaStore` en segundo plano.
- **Pipeline rápido de miniaturas:** lectura de cabecera EXIF (64 KB) en Rust para extraer miniaturas embebidas, respaldo con `BitmapFactory` (`inSampleSize` DCT), y caché multinivel en RAM (LRU) + disco.
- **4 pestañas deslizables (`ViewPager2`) con barra inferior flotante:** `Fotos` ↔ `Álbumes` ↔ `Videos` ↔ `Favoritos`.
- **División automática por mes** (*"Diciembre 2026"*, *"Noviembre 2026"*, …) con encabezados de ancho completo.
- **Scroll lateral interactivo con fecha (`FastScrollerView`):** arrastra la barra derecha para saltar por miles de fotos viendo la fecha exacta en una burbuja flotante.
- **Zoom de columnas con pellizco:** ajusta entre 2 y 5 columnas directamente sobre la cuadrícula.

### Organización, Privacidad y Multimedia
- **Categorías y Álbumes:** detección de carpetas (`WhatsApp Images`, `Camera`, `Screenshots`, etc.), chips de filtro rápido, opción de **fijar** u **ocultar** álbumes y **mover/copiar** archivos entre carpetas.
- **Búsqueda instantánea offline** sobre el índice Rust (por nombre, carpeta o formato).
- **Reproductor de video integrado:** `Media3 ExoPlayer` (`TextureView`) con miniaturas cacheadas en Rust y etiqueta de duración.
- **Compartir sin GPS/EXIF:** Rust elimina los segmentos `APP1..APP13` y comentarios en JPEG **sin recodificar ni perder calidad**.
- **Papelera segura (`MediaStore.createTrashRequest`)** en visor, selección múltiple y duplicados.

### Herramientas Avanzadas (Núcleo Rust)
- **Estudio de edición en Rust (`rayon` paralelo):**
  - Filtros de 1 toque: `Original`, `Belleza` (suavizado preservando bordes + tono cálido), `Vívido`, `Cálido`, `Frío`, `B&N Pro`, `Cine`.
  - Ajustes finos: `Suavizado de piel`, `Brillo`, `Contraste`, `Saturación`, `Calidez`, `Nitidez` y `Viñeta`.
  - Recorte táctil arrastrable (`Full`, `1:1`, `4:3`, `16:9` y libre) + rotación y volteo.
- **Detector de fotos duplicadas y similares:** hash perceptual `dHash` de 64 bits calculado en paralelo para limpiar ráfagas o copias.
- **Histograma RGB / Luminancia + EXIF técnico** dentro del panel de información.
- **Bóveda privada cifrada:** cifrado autenticado `ChaCha20-Poly1305` en Rust con llave maestra protegida en **Android Keystore** y acceso biométrico (`BiometricPrompt`).

---

## Arquitectura

```text
+-------------------------------------------------------------------+
|                     Android App (Kotlin / Material 3)             |
|  - MainActivity (ViewPager2: Fotos / Álbumes / Videos / Favs)     |
|  - PhotoViewerActivity (ZoomableImageView + Media3 ExoPlayer)     |
|  - PhotoEditorActivity + CropOverlayView                          |
|  - DuplicatesActivity / VaultActivity (BiometricPrompt)           |
+---------------------------------+---------------------------------+
                                  | UniFFI (Kotlin <-> Rust .so)
+---------------------------------v---------------------------------+
|                     Núcleo Nativo (Rust photo_core)               |
|  - index.rs   : índice persistente redb + preferencias            |
|  - decoder.rs : EXIF, miniaturas rápidas, limpieza de metadatos   |
|  - cache.rs   : caché LRU RAM + blobs .thumb atómicos en disco    |
|  - dhash.rs   : detección paralela de duplicados (rayon)          |
|  - editor.rs  : filtros de belleza, color, nitidez e histograma   |
|  - vault.rs   : bóveda cifrada ChaCha20-Poly1305                  |
+-------------------------------------------------------------------+
```

---

## Estructura del Repositorio

```text
visorImagenesPhone/
├── build-rust.ps1                    # Pruebas Rust + build ARM64 + bindings UniFFI
├── REQUERIMIENTOS.md                 # Especificación funcional (MVP + Fase 2)
├── DESARROLLO_Y_ENTORNO.md           # Guía de instalación del entorno en Windows
├── rust-core/                        # Workspace Rust
│   ├── Cargo.toml
│   ├── Cargo.lock
│   └── crates/photo_core/
└── android-app/                      # Proyecto Android Gradle (Kotlin)
    ├── keystore.properties.example   # Plantilla para firma Release local
    ├── build.gradle.kts
    └── app/
```

---

## Cómo Compilar desde Cero

### Requisitos
- **Rust** (`rustup`) con target `aarch64-linux-android` y `cargo-ndk`.
- **Android SDK** (`compileSdk = 37`, `minSdk = 33`) y **Android NDK r28+** (necesario para alineación de páginas de **16 KB**).
- **JDK 17**.

Consulta los pasos detallados de configuración en [DESARROLLO_Y_ENTORNO.md](./DESARROLLO_Y_ENTORNO.md).

### Pasos de Compilación (Windows PowerShell)
1. **Compilar el núcleo Rust, correr pruebas y generar bindings Kotlin:**
   ```powershell
   .\build-rust.ps1
   ```
2. **Compilar APK Debug:**
   ```powershell
   cd android-app
   .\gradlew.bat assembleDebug
   ```
3. **Compilar APK Release firmado (opcional):**
   - Crea tu keystore local en `android-app/keystore/visor_release.jks` con `keytool`.
   - Copia `android-app/keystore.properties.example` a `android-app/keystore.properties` con tus claves.
   - Ejecuta:
     ```powershell
     cd android-app
     .\gradlew.bat assembleRelease
     ```

---

## Documentación Adicional
- [Requerimientos (Fase 1 MVP y Fase 2)](./REQUERIMIENTOS.md)
- [Entorno, Instalación y Pasos de Desarrollo](./DESARROLLO_Y_ENTORNO.md)
