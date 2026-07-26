// Test 3: Copiar archivos multimedia
// Copia imagenes y archivos de audio a test_area/respaldo

scan "test_area/origen" as carpeta

let item = 0
for each item in carpeta {
    if item.ext == .jpg || item.ext == .png {
        copy(item, "test_area/respaldo")
        log("Copiado: " + item.name)
    }
    if item.ext == .mp3 {
        copy(item, "test_area/respaldo")
        log("Copiado musica: " + item.name)
    }
}

log("Copia de multimedia completada")
done()
