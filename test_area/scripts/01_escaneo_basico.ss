// Test 1: Escaneo basico
// Escanea la carpeta origen y muestra los archivos

scan "test_area/origen" as carpeta

let item = 0
for each item in carpeta {
    log("Encontrado: " + item.name)
}

log("Total de archivos escaneados")
done()
