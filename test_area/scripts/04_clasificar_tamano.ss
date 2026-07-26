// Test 4: Clasificar por tamano
// Muestra archivos mayores a 1KB y clasifica por tipo

scan "test_area/origen" as carpeta

let item = 0
for each item in carpeta {
    if item.size > 1KB {
        log("Archivo grande: " + item.name + " (" + item.size + " bytes)")
    }
}

log("Clasificacion por tamano completada")
done()
