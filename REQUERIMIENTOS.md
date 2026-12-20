# Requerimientos — VisorFlashGrid (Kotlin + Rust)

> **Estado actual:** Fase 1 (MVP) y Fase 2 implementadas y verificadas (`v0.2.0`).

## 1. Visión y Contexto

### Problema
En varios teléfonos Motorola modernos no viene un visor de galería local dedicado, por lo que el usuario depende de Google Photos. Cuando la biblioteca crece a miles de fotos:
- El arranque de la app se vuelve lento por procesos en la nube, modelos de IA, telemetría y sincronización pesada.
- Las cuadrículas tardan en decodificar miniaturas o muestran espacios en blanco al hacer scroll rápido.

### Propuesta de Solución
Construir un **visor de imágenes 100 % local y sin conexión obligatoria**, con **arquitectura híbrida**:
- **Capa Kotlin (Android nativo ligero):** ciclo de vida, permisos de Android, consultas a `MediaStore`, `RecyclerView` optimizado, gestos táctiles de visor (`pinch-to-zoom`, `swipe`, rotación) e integración con `Intent.ACTION_VIEW` / `ACTION_SEND`.
- **Núcleo en Rust (`photo_core` + UniFFI):** índice local persistente para arranque instantáneo, sincronización incremental en segundo plano, extracción rápida de miniaturas EXIF, decodificación paralela con escalado DCT y caché multinivel sin *Garbage Collector*.

### Plataforma Objetivo
- **Dispositivo principal de prueba:** Motorola con **Android 17 (API 37)**.
- **Compatibilidad recomendada:** `minSdk = 33` (Android 13+, modelo moderno de permisos granulares `READ_MEDIA_IMAGES`) y `compileSdk / targetSdk = 37` (Android 17). *(Opcionalmente ajustable a `minSdk = 29` si se desea soporte para Android 10–12).*

---

## 2. Arquitectura Híbrida y Metas de Rendimiento

```text
+---------------------------------------------------------------+
|                    Android App (Kotlin)                       |
|  - MainActivity / Grid (RecyclerView + Prefetch)              |
|  - PhotoViewerActivity (Zoom, Pan, Swipe)                     |
|  - MediaStore Sync & Permisos (READ_MEDIA_IMAGES)             |
|  - Intent Handlers (ACTION_VIEW, Share, Delete Request)       |
+------------------------------+--------------------------------+
                               | UniFFI (Kotlin <-> Rust FFI)
+------------------------------v--------------------------------+
|                  Núcleo Nativo (Rust .so)                     |
|  - Índice local persistente (redb / SQLite)                   |
|  - Arranque en 2 fases (caché inmediata + delta background)   |
|  - Thumbnail pipeline paralelo (rayon + EXIF + zune-jpeg)     |
|  - Caché LRU en RAM + Blob Cache en disco                     |
+---------------------------------------------------------------+
```

### Objetivos No Negociables de Rendimiento (KPIs)
| Métrica | Meta MVP (Fase 1) | Meta Competitiva (Fase 2) |
| :--- | :--- | :--- |
| **Cold start** hasta pintar las primeras miniaturas | `< 200 ms` | `< 100 ms` |
| **Fluidez de scroll** con 10 000+ fotos | 60 fps estables sin trabas de GC | 90–120 fps sostenidos en pantallas adaptativas |
| **Apertura a pantalla completa** desde cuadrícula | `< 80 ms` | `< 50 ms` (con *prefetch* de vecinas) |
| **Permiso de red (`INTERNET`)** | No incluido (0 tráfico, 0 nube) | No incluido (offline-first estricto) |

---

## 3. Fase 1: MVP (Producto Mínimo Viable)

El objetivo de la Fase 1 es reemplazar a Google Photos para el uso diario básico: **abrir en milisegundos, ver todas tus fotos con fluidez, hacer zoom y compartir/borrar**.

### 3.1 Requisitos Funcionales (MVP)

| ID | Requisito | Detalle Técnico / Comportamiento Esperado |
| :--- | :--- | :--- |
| **RF-1.1** | **Gestión de permisos moderna (Android 13–17)** | Solicitar `READ_MEDIA_IMAGES`. Soportar acceso completo y acceso parcial (`READ_MEDIA_VISUAL_USER_SELECTED`, introducido en Android 14 y vigente en Android 17), mostrando un aviso claro si el usuario solo autorizó algunas fotos. |
| **RF-1.2** | **Arranque instantáneo en 2 fases** | **Fase A (0 ms–150 ms):** al abrir la app, Rust lee el índice local en disco y entrega de inmediato los primeros ítems ordenados por fecha descendente.<br>**Fase B (background):** Kotlin consulta `MediaStore` (`DATE_MODIFIED` / `GENERATION_MODIFIED`) y Rust actualiza solo fotos nuevas, modificadas o eliminadas sin bloquear la UI. |
| **RF-1.3** | **Cuadrícula principal (Timeline)** | Cuadrícula responsiva (por defecto 3 o 4 columnas) ordenada de más reciente a más antigua, con barra de desplazamiento rápido (*fast scroller*) que muestre mes/año mientras se arrastra. |
| **RF-1.4** | **Pipeline rápido de miniaturas en Rust** | 1) Revisar caché en RAM/disco.<br>2) Si no existe, extraer primero la **miniatura EXIF embebida** si cumple resolución mínima.<br>3) Si no, decodificar con escalado rápido (DCT downscale en JPEG) en pool paralelo (`rayon`) cancelando tareas fuera del viewport al hacer scroll rápido. |
| **RF-1.5** | **Orientación EXIF correcta** | Respetar los 8 valores del tag EXIF `Orientation` tanto en las miniaturas como en la vista a pantalla completa. |
| **RF-1.6** | **Visor a pantalla completa** | Soporte para tocar una foto y abrirla sin parpadeos; *pinch-to-zoom* (pellizcar), doble toque (zoom 1x ↔ 2.5x), paneo fluido y *swipe* horizontal entre foto anterior y siguiente. |
| **RF-1.7** | **Prefetching en visor** | Mientras el usuario ve la foto `N`, Rust decodifica y deja listas en RAM las fotos `N-1`, `N+1` (y opcionalmente `N-2`, `N+2`) a resolución de pantalla para que el *swipe* sea instantáneo. |
| **RF-1.8** | **Acciones esenciales** | **Compartir** (`Intent.ACTION_SEND`), **Eliminar** usando `MediaStore.createDeleteRequest()` (flujo obligatorio de Scoped Storage en Android 11–17) y panel simple de **Información** (nombre, fecha, resolución, peso en MB, ruta). |
| **RF-1.9** | **Abrir desde otras apps (`ACTION_VIEW`)** | Registrar `intent-filter` para `image/*` para poder abrir imágenes directamente desde WhatsApp, Archivos o navegador y configurar la app como visor predeterminado en Android. |

### 3.2 Requisitos No Funcionales (MVP)
- **RNF-1.1 Formatos soportados en Fase 1:** JPEG, PNG, WebP y GIF (estático en cuadrícula; animado o decodificado en visor), además de HEIC/HEIF mediante fallback nativo `ImageDecoder` si el decoder Rust no lo cubre aún.
- **RNF-1.2 Tema OLED oscuro por defecto + soporte sistema:** Fondo negro/gris oscuro en el visor para comodidad visual y ahorro de batería, respetando modo claro/oscuro en la cuadrícula.
- **RNF-1.3 Alineación de memoria a 16 KB:** Binarios nativos `.so` compilados con Android NDK r28+ para cumplir la compatibilidad de páginas de memoria de 16 KB en dispositivos modernos Android 15–17.
- **RNF-1.4 Privacidad total:** Sin `android.permission.INTERNET` en el `AndroidManifest.xml`.

### 3.3 Criterios de Aceptación del MVP
1. Con **5 000+ fotos reales** en el dispositivo, la segunda apertura de la app muestra la primera pantalla de miniaturas en **menos de 200 ms**.
2. El scroll rápido de arriba a abajo no congela la UI ni produce caídas graves de cuadros.
3. Hacer zoom sobre una foto de 12–50 MP mantiene nitidez sin provocar `OutOfMemoryError` (decodificación por regiones o resolución adecuada).
4. Se puede compartir y eliminar una foto correctamente en Android 17 sin errores de permisos.

---

## 4. Fase 2: Funcionalidades Adicionales y Competitivas

Esta fase convierte el visor en una galería completa capaz de competir con referentes del mercado (*Fossify/Simple Gallery*, *Piktures*, *Aves*, *Google Photos offline* y galerías OEM como *Samsung Gallery*), **manteniendo la velocidad del núcleo Rust como ventaja principal**.

### 4.1 Organización y Gestión de Biblioteca

| ID | Requisito | Valor Competitivo |
| :--- | :--- | :--- |
| **RF-2.1** | **Vista por Álbumes / Carpetas** | Agrupación automática por carpeta (`Camera`, `WhatsApp Images`, `Screenshots`, `Download`, etc.) con contador de elementos y miniatura de portada. |
| **RF-2.2** | **Fijar y ocultar carpetas** | Posibilidad de fijar álbumes favoritos arriba y ocultar carpetas ruidosas (stickers, cachés, miniaturas de otras apps) desde el índice local sin tocar archivos `.nomedia`, o creando `.nomedia` opcionalmente. |
| **RF-2.3** | **Selección múltiple y acciones en lote** | Pulsación larga + arrastre para seleccionar múltiples fotos: compartir en lote, mover/copiar entre carpetas o enviar a papelera. |
| **RF-2.4** | **Papelera segura (`Trash`)** | Integración con `MediaStore.createTrashRequest()` para recuperación en 30 días antes de borrado permanente. |
| **RF-2.5** | **Zoom dinámico de cuadrícula** | Gesto *pinch* sobre la cuadrícula para cambiar en vivo entre 2, 3, 4 o 5 columnas (como Google Photos / iOS Photos). |

### 4.2 Formatos Avanzados, Multimedia y Fotografía Pro

| ID | Requisito | Valor Competitivo |
| :--- | :--- | :--- |
| **RF-2.6** | **Soporte completo de formatos modernos y RAW** | Decodificación optimizada en Rust/nativo para **HEIC/HEIF**, **AVIF**, **RAW (DNG)** (ideal para modo Pro de cámaras Motorola) y extracción de fotogramas de **Motion Photos**. |
| **RF-2.7** | **Reproducción de Video integrada** | Mostrar videos en la misma línea de tiempo (opcionalmente filtrables) con reproducción fluida mediante `Media3 / ExoPlayer` y miniaturas generadas sin frenar la cuadrícula. |
| **RF-2.8** | **Metadatos EXIF avanzados + Histograma** | Panel técnico para fotógrafos: ISO, apertura (`f/`), velocidad de obturación, distancia focal, modelo de cámara/lente, ubicación GPS (con vista rápida opcional) e **histograma RGB calculado en Rust**. |

### 4.3 Inteligencia Local (100 % Offline en Rust)

| ID | Requisito | Valor Competitivo |
| :--- | :--- | :--- |
| **RF-2.9** | **Búsqueda instantánea offline** | Filtrado en `< 10 ms` sobre el índice Rust por nombre, fecha/rango, carpeta, extensión (`DNG`, `PNG`, `JPEG`), tamaño o modelo de cámara. |
| **RF-2.10** | **Detector de duplicados y fotos similares** | Cálculo en segundo plano de *perceptual hashes* (*dHash* / *pHash*) en Rust para detectar ráfagas, capturas repetidas o archivos duplicados y ayudar a liberar almacenamiento. |
| **RF-2.11** | **Limpieza de privacidad al compartir** | Opción de "Compartir sin metadatos" que genera una copia temporal en Rust eliminando GPS, modelo de teléfono y fecha exacta antes de enviarla a redes o mensajería. |

### 4.4 Edición Rápida y Privacidad

| ID | Requisito | Valor Competitivo |
| :--- | :--- | :--- |
| **RF-2.12** | **Editor rápido en Rust** | Recorte (libre y proporciones 1:1, 4:3, 16:9), rotación libre/90°, volteo y ajustes rápidos (exposición, contraste, saturación, nitidez) ejecutados en paralelo en Rust, guardando como copia o reemplazando original. |
| **RF-2.13** | **Bóveda privada cifrada** | Carpeta oculta local cifrada desde Rust (ej. `ChaCha20-Poly1305` o `AES-256-GCM`) desbloqueable mediante `BiometricPrompt` (huella/rostro del Motorola). |
| **RF-2.14** | **Mejoras de UX del visor** | Brillo máximo automático opcional al abrir fotos (para ver bien en exteriores), bloqueo de rotación en visor, modo presentación (*slideshow*) y soporte de **Favoritos** locales. |

---

## 5. Alcance Fuera de Objetivos (Anti-Bloat)
Para preservar la razón de ser del proyecto, **no se incluirá** ni en Fase 1 ni en Fase 2:
- Respaldo automático en la nube ni cuentas de usuario.
- Telemetría, analíticas o publicidad.
- Procesamiento pesado de IA en la nube o indexación obligatoria que consuma batería en primer plano.
