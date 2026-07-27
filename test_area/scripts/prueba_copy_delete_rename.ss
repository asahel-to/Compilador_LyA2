scan "C:\Carpeta1" as origen
let destino = "C:\Carpeta2"
let limite = 1KB

log("Prueba de copy/delete/rename")

for each item in origen {
    if item.ext == .txt {
        if item.size > limite {
            copy(item, destino)
        } else {
            rename(item, "chico_renombrado.txt")
        }
    }
    if item.ext == .doc {
        delete(item)
    }
}

log("Prueba completada")
done()
