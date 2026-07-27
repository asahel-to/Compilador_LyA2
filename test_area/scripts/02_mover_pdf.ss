// Test 2: Mover archivos PDF a carpeta docs
// Mueve todos los archivos .pdf a test_area/destino/docs

scan "test_area/origen" as carpeta

let item = 0
for each item in carpeta {
    if item.ext == .pdf {
        move(item, "test_area/destino")
        log("Movido a destino: " + item.name)
    }
}

log("Proceso de movimiento completado")
done()
