// Test 6: Renombrar archivos de texto
// Renombra archivos .txt con prefijo "backup_"

scan "test_area/origen" as carpeta

let item = 0
for each item in carpeta {
    if item.ext == .txt {
        rename(item, "backup_nota.txt")
        log("Renombrado: " + item.name)
    }
}

log("Renombrado completado")
done()
