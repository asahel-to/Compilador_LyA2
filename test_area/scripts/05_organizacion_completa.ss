// Test 5: Organizacion completa del escritorio de pruebas
// Clasifica archivos por tipo en carpetas destino

scan "test_area/origen" as carpeta

let docs = "test_area/destino"
let media = "test_area/respaldo"

let item = 0

for each item in carpeta {
    if item.ext == .pdf || item.ext == .xlsx || item.ext == .pptx {
        move(item, docs)
        log("Documento movido: " + item.name)
    }
}

for each item in carpeta {
    if item.ext == .jpg || item.ext == .png {
        copy(item, media)
        log("Imagen copiada: " + item.name)
    }
}

log("Organizacion completada")
done()
