$ErrorActionPreference = "Stop"

Push-Location "$PSScriptRoot\rust-core"
try {
    Write-Host "1/3 Ejecutando pruebas Rust..."
    cargo test --release

    Write-Host "2/3 Compilando libphoto_core.so para arm64-v8a..."
    cargo ndk -t arm64-v8a -o ..\android-app\app\src\main\jniLibs build --release

    Write-Host "3/3 Generando bindings Kotlin con UniFFI..."
    .\target\release\uniffi-bindgen.exe generate src:photo_core `
        --language kotlin `
        --out-dir ..\android-app\app\src\main\java `
        --no-format

    Write-Host "Listo."
}
finally {
    Pop-Location
}
