# Entorno, Instalación y Pasos de Desarrollo — VisorFlashGrid (Windows + Android 17 + Rust)

Este documento describe **qué ya tienes instalado en tu PC**, **qué falta instalar/configurar** y el **flujo paso a paso** para construir y probar la aplicación híbrida (Kotlin + Rust) en tu Motorola con **Android 17 (API 37)**.

---

## 1. Diagnóstico Actual de tu PC (Windows)

Verificación realizada directamente en tu sistema:

| Herramienta | Estado | Ubicación / Versión Detectada |
| :--- | :--- | :--- |
| **Android Studio** | Instalado | `C:\Program Files\Android\Android Studio\bin\studio64.exe` |
| **Java JDK** | Instalado | OpenJDK Temurin `17.0.20.1` (`C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot\`) |
| **Git** | Instalado | `C:\Program Files\Git\cmd\git.exe` |
| **Android SDK** | Instalado | `C:\Users\carte\AppData\Local\Android\Sdk` |
| **Plataformas Android** | Instalado | `android-33`, `android-34`, `android-36`, `android-37.0` (Android 17) |
| **Android NDK** | Instalado | `28.2.13676358` (compatible nativamente con páginas de 16 KB) |
| **Android Build-Tools** | Instalado | `35.0.0`, `36.0.0` |
| **ADB (`platform-tools`)** | Instalado y en `Path` | `C:\Users\carte\AppData\Local\Android\Sdk\platform-tools\adb.exe` (`37.0.1`) |
| **Variables `ANDROID_HOME` / `ANDROID_NDK_HOME`** | Configuradas (Usuario) | `ANDROID_HOME` y `ANDROID_NDK_HOME` apuntando al SDK y al NDK `28.2.13676358` |
| **Rust (`rustup`, `rustc`, `cargo`)** | Instalado | `rustc 1.100.1` / `cargo 1.100.1` (`stable-x86_64-pc-windows-gnu` por defecto) |
| **`cargo-ndk` y targets Android** | Instalado | `cargo-ndk 4.1.2`; targets `aarch64-linux-android`, `x86_64-linux-android` |

> **Entorno listo:** Todas las herramientas base y variables de entorno ya quedaron configuradas. Se dejó activo el toolchain `stable-x86_64-pc-windows-gnu` junto con `WinLibs (MinGW-w64)` para tener `gcc`, `as` y `dlltool` completos en pruebas locales de Windows sin requerir descargar varios GB de Visual Studio Build Tools (la compilación cruzada para Android usa Clang/LLD del Android NDK `28.2.13676358`). Si en el futuro usas crates con dependencias exclusivamente MSVC en Windows, podrías instalar opcionalmente Visual Studio Build Tools.

---

## 2. Qué Instalar y Configurar (Paso a Paso)

### Paso 1: Configurar Variables de Entorno de Android en Windows
Esto permite que `cargo-ndk` y la terminal encuentren tu SDK, NDK y `adb` automáticamente.

1. Abre **Editar las variables de entorno del sistema** en Windows -> **Variables de entorno...**
2. En **Variables de usuario**, crea:
   - `ANDROID_HOME` = `C:\Users\carte\AppData\Local\Android\Sdk`
   - `ANDROID_NDK_HOME` = `C:\Users\carte\AppData\Local\Android\Sdk\ndk\28.2.13676358`
3. Edita la variable `Path` del usuario y agrega:
   - `C:\Users\carte\AppData\Local\Android\Sdk\platform-tools`
4. Abre una terminal nueva (PowerShell) y verifica:
   ```powershell
   adb version
   ```

*(Opcional recomendado: en Android Studio -> **SDK Manager -> SDK Tools**, verifica o instala `Android SDK Command-line Tools (latest)` por si quieres compilar o diagnosticar desde consola sin abrir todo el IDE).*

---

### Paso 2: Instalar Rust y Herramientas de Compilación C++ en Windows
1. **Visual Studio Build Tools (si aún no lo tienes):**
   Rust en Windows necesita el enlazador MSVC para compilar herramientas del host (como `cargo-ndk` o ejecutar `cargo test` en tu PC).
   - Descarga **Build Tools for Visual Studio** (o usa `winget install Microsoft.VisualStudio.2022.BuildTools`) e instala la carga **Desarrollo para el escritorio con C++** (*Desktop development with C++*).
2. **Instalar Rust (`rustup`):**
   - Descarga `rustup-init.exe` desde [rustup.rs](https://rustup.rs/) o ejecuta en PowerShell:
     ```powershell
     winget install Rustlang.Rustup
     ```
   - Reinicia PowerShell y comprueba:
     ```powershell
     rustc --version
     cargo --version
     ```

---

### Paso 3: Agregar los Targets de Rust para Android
Tu Motorola moderno usa procesadores **ARM de 64 bits (`arm64-v8a`)**. Agrega el target principal (y opcionalmente el de emulador x86_64):

```powershell
rustup target add aarch64-linux-android
rustup target add x86_64-linux-android
```
*(Si quisieras soportar celulares muy antiguos de 32 bits en el futuro: `rustup target add armv7-linux-androideabi`).*

---

### Paso 4: Instalar `cargo-ndk`
`cargo-ndk` conecta Cargo con el Android NDK `28.2.13676358` para compilar librerías `.so` listas para Gradle:

```powershell
cargo install cargo-ndk
```

**Resumen de qué hace cada pieza que instalaste:**
- `rustup`: administra versiones de Rust y targets de compilación cruzada (`aarch64-linux-android`).
- `cargo` / `rustc`: compila tu núcleo `photo_core` y corre pruebas unitarias directamente en tu PC.
- `cargo-ndk`: invoca el compilador/linker del NDK 28.2 y coloca `libphoto_core.so` en `android-app/app/src/main/jniLibs/arm64-v8a/` (ya alineado a **16 KB** automáticamente por NDK r28+).
- **UniFFI** *(dependencia de Cargo, no requiere instalación global obligatoria si se usa como crate + CLI del proyecto)*: genera automáticamente el código Kotlin que llama a tus funciones de Rust de forma segura.

---

### Paso 5: Preparar tu Motorola (Android 17) para Pruebas Reales
1. En tu Motorola ve a **Configuración -> Acerca del teléfono** y toca **7 veces** en *Número de compilación* para activar las Opciones de desarrollador.
2. Ve a **Sistema -> Opciones para desarrolladores** y activa **Depuración por USB** (y opcionalmente *Depuración inalámbrica*).
3. Conecta el celular por USB, acepta la huella RSA en la pantalla del teléfono y verifica en PowerShell:
   ```powershell
   adb devices
   ```
   Debe aparecer tu dispositivo como `device` (no `unauthorized`).

---

## 3. Estructura Recomendada del Proyecto

```text
visorImagenesPhone/
├── REQUERIMIENTOS.md
├── DESARROLLO_Y_ENTORNO.md
├── rust-core/                      # Workspace de Rust (lógica y rendimiento)
│   ├── Cargo.toml
│   └── crates/
│       └── photo_core/
│           ├── Cargo.toml          # crate-type = ["cdylib", "staticlib", "rlib"]
│           └── src/
│               ├── lib.rs          # API pública expuesta vía UniFFI
│               ├── index.rs        # Índice persistente (redb / SQLite)
│               ├── thumb.rs        # Extracción EXIF + decodificación paralela
│               └── cache.rs        # Caché LRU RAM + blob en disco
└── android-app/                    # Proyecto Android (Kotlin + Gradle)
    ├── build.gradle.kts
    └── app/
        ├── build.gradle.kts        # compileSdk 37, targetSdk 37, minSdk 33
        └── src/main/
            ├── AndroidManifest.xml
            ├── java/.../           # UI ligera, MediaStore, RecyclerView, Visor
            └── jniLibs/
                └── arm64-v8a/
                    └── libphoto_core.so
```

---

## 4. Pasos de Desarrollo (Ciclo Completo)

### Etapa 1 — Inicializar el Esqueleto Híbrido
1. Crear el proyecto Android en `android-app/` (Kotlin, XML Views o Compose minimalista con `RecyclerView` para máxima velocidad de scroll inicial, AGP `8.5.1+`).
2. Crear el crate Rust `rust-core/crates/photo_core` configurado con `uniffi` y optimizaciones de perfil release (`lto = "thin"`, `opt-level = 3`, `codegen-units = 1`).
3. Agregar una tarea en Gradle (`build.gradle.kts`) que ejecute `cargo ndk` y genere los bindings Kotlin de UniFFI antes de compilar el APK.

### Etapa 2 — Desarrollar y Medir el Núcleo Rust en PC (Iteración Rápida)
Antes de compilar para el teléfono en cada cambio:
1. Copia una carpeta de prueba con 500–1 000 fotos reales (JPEG, PNG, WebP, fotos verticales con rotación EXIF) en una carpeta temporal local (fuera de git).
2. Ejecuta pruebas y benchmarks en tu PC:
   ```powershell
   cargo test --release
   ```
3. Valida ahí mismo:
   - Tiempo de indexación inicial y lectura de caché.
   - Tiempo de extracción de miniaturas EXIF vs decodificación escalada DCT.
   - Uso de memoria y correcta rotación EXIF.

### Etapa 3 — Construir la Capa Kotlin (UI + Android APIs)
1. **Permisos:** Flujo de solicitud de `READ_MEDIA_IMAGES` y soporte para acceso parcial (`READ_MEDIA_VISUAL_USER_SELECTED`) en Android 14–17.
2. **Arranque en 2 fases:**
   - En `onCreate()` de `MainActivity`, pedir a Rust las primeras fotos del índice en caché y poblar el `RecyclerView` inmediatamente.
   - En una corrutina `Dispatchers.IO`, consultar `MediaStore.Images.Media` y enviar las diferencias a Rust.
3. **Visor a pantalla completa:**
   - `ViewPager2` + vista de imagen con zoom/pan fluido y subsampling para imágenes enormes.
   - Al cambiar de página (`onPageSelected`), notificar a Rust para hacer *prefetch* de `N-1`, `N+1`.
4. **Intenciones del sistema:**
   - `ACTION_VIEW` para abrir imágenes desde otras apps.
   - `ACTION_SEND` para compartir y `MediaStore.createDeleteRequest` para borrar en Android 17.

### Etapa 4 — Compilar, Instalar y Medir Rendimiento Real en el Motorola
> **Regla de oro en Rust + Android:** Nunca midas la velocidad de la app usando compilación `debug` de Rust; en modo debug el decodificador de imágenes puede ser **10x–30x más lento** que en `--release`.

1. Compilar la librería Rust en modo release para ARM64:
   ```powershell
   cargo ndk -t arm64-v8a -o ..\android-app\app\src\main\jniLibs build --release
   ```
2. Verificar alineación de 16 KB (usando `llvm-objdump` incluido en tu NDK `28.2.13676358`):
   ```powershell
   & "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-objdump.exe" -p ..\android-app\app\src\main\jniLibs\arm64-v8a\libphoto_core.so | Select-String "LOAD"
   ```
   *(Debe mostrar `align 2**14`, equivalente a 16 KB).*
3. Instalar y probar en tu Motorola:
   ```powershell
   .\gradlew installRelease   # o installDebug con Rust compilado en --release
   ```
4. Medir tiempo real de arranque en frío (*cold start*) desde terminal:
   ```powershell
   adb shell am force-stop com.tuapp.visor
   adb shell am start -W -n com.tuapp.visor/.MainActivity
   ```
   Revisa los valores `TotalTime` y `WaitTime` y compáralos contra la meta del MVP (`< 200 ms`).

---

## 5. Notas Importantes para Android 17 (API 37)

1. **Permisos granulares y acceso parcial:** En Android 14–17 el usuario puede elegir "Permitir acceso limitado" a ciertas fotos en lugar de toda la galería. Tu UI debe detectar ese estado y ofrecer un botón discreto para ampliar el acceso cuando el usuario quiera ver el resto.
2. **Scoped Storage obligatorio:** Nunca accedas por rutas directas tipo `/sdcard/DCIM/...` asumiendo permisos totales; lee mediante `ContentResolver` usando los `content://` URI o `FileDescriptor` (`ParcelFileDescriptor.detachFd()` / `openFileDescriptor`) pasados a Rust cuando sea necesario.
3. **Páginas de memoria de 16 KB:** Como ya cuentas con el NDK `28.2.13676358`, tus `.so` salen compatibles por defecto, pero evita asumir `4096` bytes fijos si llegas a usar `mmap` directo en Rust.
4. **Distribución personal vs Google Play:** Para instalar directamente en tu Motorola vía APK (`adb install`), `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO` funcionan sin restricciones de tienda; si más adelante decides publicarla en Google Play, la app calificará como app de galería cuya funcionalidad central requiere acceso amplio a medios locales.

---

## 6. Compilación Automatizada y Firma Release

1. **Recompilar Rust + Pruebas + Bindings UniFFI:** ejecuta desde la raíz:
   ```powershell
   .\build-rust.ps1
   ```
2. **Compilación Release firmada:**
   - Copia `android-app/keystore.properties.example` a `android-app/keystore.properties` y apunta a tu `.jks` local en `android-app/keystore/` (ambos están excluidos en `.gitignore`).
   - Ejecuta en `android-app/`:
     ```powershell
     .\gradlew.bat assembleRelease
     ```
