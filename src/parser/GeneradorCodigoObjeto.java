package parser;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fase de Generacion de Codigo Objeto (backend 8086 / EMU8086).
 *
 * ENTRADA: el TAC en texto plano tal como lo produce GeneradorCodigoIntermedio.generar()
 * (el mismo formato que ya interpreta SortScriptVM.ejecutar(String tac)).
 *
 * SALIDA: un programa .asm (modelo SMALL, MASM/EMU8086) que:
 *   - Escanea carpetas reales con INT 21h AH=4Eh (FindFirst) / AH=4Fh (FindNext)
 *   - Filtra archivos por extension/nombre/tamano/fecha comparando contra la DTA
 *   - Ejecuta move/copy/delete/rename REALES sobre el sistema de archivos via INT 21h
 *   - Construye e imprime mensajes de log (con concatenacion) via INT 21h AH=02h
 *
 * Es un traductor GENERICO: no esta atado a ningun ejemplo .ss en particular. Cualquier
 * programa SortScript que use scan / let / if-else (con and/or y comparaciones) / for each /
 * move / copy / delete / rename / log deberia producir un .asm funcional.
 *
 * DECISIONES DE DISENO:
 *   - scan + for-each se traduce a FindFirst/FindNext real de DOS, con una DTA propia
 *     por cada iterador del programa (soporta loops anidados sin chocar).
 *   - Los atributos (.ext/.name/.size/.date) NO se copian: se resuelven como alias a
 *     offsets fijos de la DTA (1Eh nombre, 1Ah tamano, 18h fecha). Costo cero en runtime,
 *     excepto .ext que si requiere buscar el punto en el nombre (ver EXTRAER_EXT).
 *   - Comparaciones de texto son case-insensitive (DOS regresa nombres 8.3 en mayusculas).
 *   - move/rename -> INT 21h AH=56h (limitado al mismo drive, limitacion real de DOS).
 *     delete -> AH=41h. copy -> abrir + leer/escribir en bloques de 512 + cerrar.
 *   - Cada variable se asume de asignacion unica (no vi reasignacion en los ejemplos).
 *   - Si una linea de TAC no se reconoce, se anota como advertencia y se omite esa
 *     linea en vez de fallar la generacion completa.
 */
public class GeneradorCodigoObjeto {

    private enum Tipo {
        PATH, NUMERO, TEXTO, BOOL, SCAN, ITER, FILEVAR,
        ATTR_EXT, ATTR_NAME, ATTR_SIZE, ATTR_DATE,
        CONCAT, DESCONOCIDO
    }

    private static class Simbolo {
        Tipo tipo;
        String etiquetaDatos;
        long valorNumerico;
        String scanAsociado;
        Simbolo(Tipo t) { this.tipo = t; }
    }

    private final Map<String, Simbolo> tabla = new LinkedHashMap<>();
    private final Map<String, String> literalesTexto = new LinkedHashMap<>();
    private final Set<String> yaGenerado = new HashSet<>();
    private final List<String> advertencias = new ArrayList<>();

    private final StringBuilder data = new StringBuilder();
    private final StringBuilder code = new StringBuilder();

    private int contLit = 0;
    private int contEtq = 0;

    public String generar(String tac) {
        tabla.clear();
        literalesTexto.clear();
        yaGenerado.clear();
        advertencias.clear();
        data.setLength(0);
        code.setLength(0);
        contLit = 0;
        contEtq = 0;

        List<String> lineas = new ArrayList<>();
        if (tac != null) {
            for (String raw : tac.split("\\r?\\n")) {
                String l = raw.trim();
                if (!l.isEmpty()) lineas.add(l);
            }
        }

        for (String linea : lineas) inferirLinea(linea);
        for (String linea : lineas) traducirLinea(linea);

        StringBuilder asm = new StringBuilder();
        asm.append(".MODEL SMALL\n");
        asm.append(".STACK\n\n");
        asm.append(".DATA\n");
        asm.append(data);
        asm.append(bufferComunes());
        asm.append("\n.CODE\n");
        asm.append("MAIN PROC\n");
        asm.append("    MOV AX, @DATA\n");
        asm.append("    MOV DS, AX\n");
        asm.append("    MOV ES, AX\n\n");
        asm.append("    ; ---- device 3: Dot Matrix Display (2000h-2027h) - mensaje de inicio ----\n");
        asm.append("    LEA SI, DOT_MSG_INICIO\n");
        asm.append("    CALL MOSTRAR_DOT_MATRIX\n\n");
        asm.append(code);
        asm.append("\n    ; ---- device 3: Dot Matrix Display - mensaje de fin ----\n");
        asm.append("    LEA SI, DOT_MSG_FIN\n");
        asm.append("    CALL MOSTRAR_DOT_MATRIX\n\n");
        asm.append("    ; ---- device 2: mostrar contadores reales en el LCD (2040h-206Fh) ----\n");
        asm.append("    CALL CONSTRUIR_MENSAJE_LCD\n");
        asm.append("    CALL MOSTRAR_LCD\n\n");
        asm.append("    MOV AH, 4CH\n");
        asm.append("    INT 21H\n");
        asm.append("MAIN ENDP\n\n");
        asm.append(rutinasComunes());
        asm.append(rutinasLcd());
        asm.append(rutinasDotMatrix());
        asm.append("END MAIN\n");

        if (!advertencias.isEmpty()) {
            StringBuilder cab = new StringBuilder();
            cab.append("; ==================================================================\n");
            cab.append("; ADVERTENCIAS DEL TRADUCTOR (revisar antes de ensamblar):\n");
            for (String a : advertencias) cab.append(";   - ").append(a).append("\n");
            cab.append("; ==================================================================\n\n");
            return cab.toString() + asm;
        }
        return asm.toString();
    }

    public void generarArchivo(String tac, String rutaSalida) throws IOException {
        String codigoAsm = generar(tac);
        try (BufferedWriter w = new BufferedWriter(new FileWriter(rutaSalida))) {
            w.write(codigoAsm);
        }
    }

    private int indexOfTopLevel(String s, String needle) {
        boolean q = false; char qc = 0;
        for (int i = 0; i + needle.length() <= s.length(); i++) {
            char c = s.charAt(i);
            if (q) { if (c == qc) q = false; continue; }
            if (c == '"' || c == '\'') { q = true; qc = c; continue; }
            if (s.startsWith(needle, i)) return i;
        }
        return -1;
    }

    private int indexOfTopLevelOp(String s, String[] ops, String[] foundOp) {
        boolean q = false; char qc = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (q) { if (c == qc) q = false; continue; }
            if (c == '"' || c == '\'') { q = true; qc = c; continue; }
            for (String op : ops) {
                if (i + op.length() <= s.length() && s.startsWith(op, i)) {
                    if ((op.equals(">") || op.equals("<")) && i + 1 < s.length() && s.charAt(i + 1) == '=') continue;
                    foundOp[0] = op;
                    return i;
                }
            }
        }
        return -1;
    }

    private static final Pattern P_SCAN   = Pattern.compile("^(\\w+)\\s*=\\s*call\\s+scan\\s*,\\s*(.+)$");
    private static final Pattern P_ITER   = Pattern.compile("^(\\w+)\\s*=\\s*call\\s+inicializar_iterador\\s*,\\s*(\\w+)$");
    private static final Pattern P_TIENE  = Pattern.compile("^(\\w+)\\s*=\\s*call\\s+tiene_siguiente\\s*,\\s*(\\w+)$");
    private static final Pattern P_SIG    = Pattern.compile("^(\\w+)\\s*=\\s*call\\s+siguiente\\s*,\\s*(\\w+)$");
    private static final Pattern P_ATTR   = Pattern.compile("^(\\w+)\\s*=\\s*(\\w+)\\.(ext|size|name|date)\\s*$");
    private static final Pattern P_ASSIGN = Pattern.compile("^(\\w+)\\s*=\\s*(.+)$");

    private void inferirLinea(String linea) {
        Matcher m;

        if ((m = P_SCAN.matcher(linea)).matches()) {
            String var = m.group(1);
            Simbolo s = simboloDe(var, Tipo.SCAN);
            s.etiquetaDatos = etiquetaPath(var, m.group(2).trim());
            return;
        }
        if ((m = P_ITER.matcher(linea)).matches()) {
            String var = m.group(1);
            Simbolo s = simboloDe(var, Tipo.ITER);
            s.scanAsociado = m.group(2);
            return;
        }
        if ((m = P_TIENE.matcher(linea)).matches()) {
            simboloDe(m.group(1), Tipo.BOOL);
            return;
        }
        if ((m = P_SIG.matcher(linea)).matches()) {
            String var = m.group(1);
            String iter = m.group(2);
            Simbolo s = simboloDe(var, Tipo.FILEVAR);
            Simbolo si = tabla.get(iter);
            s.scanAsociado = (si != null) ? si.scanAsociado : null;
            return;
        }
        if ((m = P_ATTR.matcher(linea)).matches()) {
            String var = m.group(1);
            String fileVar = m.group(2);
            String attr = m.group(3);
            Tipo t;
            switch (attr) {
                case "ext":  t = Tipo.ATTR_EXT;  break;
                case "name": t = Tipo.ATTR_NAME; break;
                case "size": t = Tipo.ATTR_SIZE; break;
                default:     t = Tipo.ATTR_DATE; break;
            }
            Simbolo s = simboloDe(var, t);
            Simbolo sf = tabla.get(fileVar);
            s.scanAsociado = (sf != null) ? sf.scanAsociado : null;
            return;
        }

        if ((m = P_ASSIGN.matcher(linea)).matches()) {
            String var = m.group(1);
            String rhs = m.group(2).trim();
            String[] opFound = new String[1];

            if (indexOfTopLevelOp(rhs, new String[]{" and ", " or "}, opFound) >= 0) {
                simboloDe(var, Tipo.BOOL);
                return;
            }
            if (indexOfTopLevelOp(rhs, new String[]{"==", "!=", ">=", "<=", ">", "<"}, opFound) >= 0) {
                simboloDe(var, Tipo.BOOL);
                return;
            }
            if (indexOfTopLevel(rhs, "+") >= 0) {
                Simbolo s = simboloDe(var, Tipo.CONCAT);
                s.etiquetaDatos = "BUF_" + var;
                return;
            }
            if (esCadena(rhs)) {
                Simbolo s = simboloDe(var, Tipo.PATH);
                s.etiquetaDatos = etiquetaPath(var, rhs);
                return;
            }
            Long n = parseNumeroConSufijo(rhs);
            if (n != null) {
                Simbolo s = simboloDe(var, Tipo.NUMERO);
                s.valorNumerico = n;
                return;
            }
            Simbolo origen = tabla.get(rhs);
            if (origen != null) {
                tabla.put(var, origen);
                return;
            }
            Simbolo s = simboloDe(var, Tipo.TEXTO);
            s.etiquetaDatos = etiquetaPath(var, rhs);
        }
    }

    private Simbolo simboloDe(String nombre, Tipo t) {
        Simbolo s = tabla.get(nombre);
        if (s == null) { s = new Simbolo(t); tabla.put(nombre, s); }
        else s.tipo = t;
        return s;
    }

    private static final Pattern P_LABEL    = Pattern.compile("^(\\w+):$");
    private static final Pattern P_IFFALSE  = Pattern.compile("^if_false\\s+(\\S+)\\s+goto\\s+(\\w+)$");
    private static final Pattern P_GOTO     = Pattern.compile("^goto\\s+(\\w+)$");
    private static final Pattern P_CALLSTMT = Pattern.compile("^call\\s+(\\w+)(?:\\s*,\\s*(.*))?$");

    private void traducirLinea(String linea) {
        Matcher m;

        if ((m = P_LABEL.matcher(linea)).matches()) { emit(m.group(1) + ":"); return; }

        if ((m = P_IFFALSE.matcher(linea)).matches()) {
            emitc("si '" + m.group(1) + "' es falso, salta");
            emit("CMP WORD PTR [" + m.group(1) + "], 0");
            emit("JE " + m.group(2));
            return;
        }
        if ((m = P_GOTO.matcher(linea)).matches()) { emit("JMP " + m.group(1)); return; }

        if ((m = P_SCAN.matcher(linea)).matches()) {
            emitc("scan: '" + m.group(1) + "' ligado a " + tabla.get(m.group(1)).etiquetaDatos);
            return;
        }
        if ((m = P_ITER.matcher(linea)).matches()) { traducirIterInit(m.group(1), m.group(2)); return; }
        if ((m = P_TIENE.matcher(linea)).matches()) { traducirTieneSiguiente(m.group(1), m.group(2)); return; }
        if ((m = P_SIG.matcher(linea)).matches()) {
            emitc(m.group(1) + " ligado a la entrada actual de la DTA de " + m.group(2));
            return;
        }
        if ((m = P_ATTR.matcher(linea)).matches()) {
            emitc(m.group(1) + " = " + m.group(2) + "." + m.group(3) + " (alias, sin costo)");
            return;
        }
        if ((m = P_CALLSTMT.matcher(linea)).matches()) { traducirCall(m.group(1), m.group(2)); return; }
        if ((m = P_ASSIGN.matcher(linea)).matches()) { traducirAsignacion(m.group(1), m.group(2).trim()); return; }

        advertencias.add("Linea TAC no reconocida, se omite: " + linea);
        emitc("NO RECONOCIDA: " + linea);
    }

    private void traducirIterInit(String iterVar, String scanVar) {
        asegurarBufferIter(iterVar);
        emitc("inicializar_iterador(" + scanVar + ") -> " + iterVar);
        emit("MOV BYTE PTR [PRIMERA_" + iterVar + "], 1");
        asegurarPatronEnCodigo(scanVar);
    }

    private void traducirTieneSiguiente(String boolVar, String iterVar) {
        Simbolo si = tabla.get(iterVar);
        String scanVar = (si != null) ? si.scanAsociado : null;
        if (scanVar == null) {
            advertencias.add("tiene_siguiente sobre '" + iterVar + "' sin scan asociado, se omite");
            return;
        }
        String dta = "DTA_" + iterVar;
        String primera = "PRIMERA_" + iterVar;
        String patron = "PATRON_" + scanVar;
        int n = contEtq++;
        String lFindNext = "FN_" + n;
        String lDespues  = "FN_LISTO_" + n;
        String lFin      = "FN_FIN_" + n;

        emitc("tiene_siguiente(" + iterVar + ") -> " + boolVar + " (FindFirst/FindNext real)");
        emit("MOV AH, 1AH");
        emit("LEA DX, " + dta);
        emit("INT 21H                 ; fija la DTA de este iterador");
        emit("CMP BYTE PTR [" + primera + "], 1");
        emit("JNE " + lFindNext);
        emit("MOV BYTE PTR [" + primera + "], 0");
        emit("MOV AH, 4EH             ; FindFirst");
        emit("MOV CX, 0               ; solo archivos normales (excluye subcarpetas)");
        emit("LEA DX, " + patron);
        emit("INT 21H");
        emit("JMP " + lDespues);
        emit(lFindNext + ":");
        emit("MOV AH, 4FH             ; FindNext");
        emit("INT 21H");
        emit(lDespues + ":");
        emit("MOV WORD PTR [" + boolVar + "], 0");
        emit("JC " + lFin);
        emit("MOV WORD PTR [" + boolVar + "], 1");
        emit(lFin + ":");
    }

    private void traducirCall(String func, String argsRaw) {
        List<String> args = splitArgsTopLevel(argsRaw == null ? "" : argsRaw);
        switch (func) {
            case "done": emitc("done() -> fin de programa"); break;
            case "log": traducirLog(args); break;
            case "move": traducirMoverOCopiar(args, true); break;
            case "rename": traducirRenombrar(args); break;
            case "copy": traducirMoverOCopiar(args, false); break;
            case "delete": traducirBorrar(args); break;
            default:
                advertencias.add("Funcion no soportada por el backend 8086: " + func);
                emitc("Funcion no soportada: " + func);
        }
    }

    private void traducirMoverOCopiar(List<String> args, boolean esMove) {
        String nombreFn = esMove ? "move" : "copy";
        if (args.size() < 2) { advertencias.add(nombreFn + " requiere 2 argumentos"); return; }
        String origenVar = args.get(0);
        String destVar = args.get(1);
        Simbolo sOrigen = tabla.get(origenVar);
        if (sOrigen == null || sOrigen.scanAsociado == null) {
            advertencias.add(nombreFn + ": '" + origenVar + "' no esta ligado a un archivo escaneado, se omite");
            return;
        }
        Simbolo sDest = tabla.get(destVar);
        if (sDest == null || sDest.etiquetaDatos == null) {
            advertencias.add(nombreFn + ": destino '" + destVar + "' no reconocido, se omite");
            return;
        }
        String scanVar = sOrigen.scanAsociado;
        String dtaNombre = "DTA_" + iterDe(scanVar) + " + 1EH";

        emitc(nombreFn + "(" + origenVar + ", " + destVar + ")");
        construirRuta("RUTA_ORIGEN", tabla.get(scanVar).etiquetaDatos, dtaNombre);
        construirRuta("RUTA_DESTINO", sDest.etiquetaDatos, dtaNombre);

        if (esMove) {
            emit("MOV AH, 56H             ; rename/move (mismo drive)");
            emit("LEA DX, RUTA_ORIGEN");
            emit("LEA DI, RUTA_DESTINO");
            emit("INT 21H");
            emit("JC SKIP_CONT_" + (contEtq));
            emit("INC contador_move       ; contador para el LCD (device 2)");
            emit("SKIP_CONT_" + (contEtq++) + ":");
        } else {
            emit("CALL COPIAR_ARCHIVO_REAL");
            emit("INC contador_copy       ; contador para el LCD (device 2)");
        }
    }

    private void traducirRenombrar(List<String> args) {
        if (args.size() < 2) { advertencias.add("rename requiere 2 argumentos"); return; }
        String origenVar = args.get(0);
        String nuevoNombre = args.get(1);
        Simbolo sOrigen = tabla.get(origenVar);
        if (sOrigen == null || sOrigen.scanAsociado == null) {
            advertencias.add("rename: '" + origenVar + "' no esta ligado a un archivo escaneado, se omite");
            return;
        }
        String scanVar = sOrigen.scanAsociado;
        String dtaNombre = "DTA_" + iterDe(scanVar) + " + 1EH";
        String etiquetaNuevoNombre = resolverOperandoTexto(nuevoNombre);
        if (etiquetaNuevoNombre == null) return;

        emitc("rename(" + origenVar + ", " + nuevoNombre + ")");
        construirRuta("RUTA_ORIGEN", tabla.get(scanVar).etiquetaDatos, dtaNombre);
        construirRuta("RUTA_DESTINO", tabla.get(scanVar).etiquetaDatos, etiquetaNuevoNombre);
        emit("MOV AH, 56H");
        emit("LEA DX, RUTA_ORIGEN");
        emit("LEA DI, RUTA_DESTINO");
        emit("INT 21H");
        emit("JC SKIP_CONT_" + (contEtq));
        emit("INC contador_rename     ; contador para el LCD (device 2)");
        emit("SKIP_CONT_" + (contEtq++) + ":");
    }

    private void traducirBorrar(List<String> args) {
        if (args.isEmpty()) { advertencias.add("delete requiere 1 argumento"); return; }
        String origenVar = args.get(0);
        Simbolo sOrigen = tabla.get(origenVar);
        if (sOrigen == null || sOrigen.scanAsociado == null) {
            advertencias.add("delete: '" + origenVar + "' no esta ligado a un archivo escaneado, se omite");
            return;
        }
        String scanVar = sOrigen.scanAsociado;
        String dtaNombre = "DTA_" + iterDe(scanVar) + " + 1EH";
        emitc("delete(" + origenVar + ")");
        construirRuta("RUTA_ORIGEN", tabla.get(scanVar).etiquetaDatos, dtaNombre);
        emit("MOV AH, 41H");
        emit("LEA DX, RUTA_ORIGEN");
        emit("INT 21H");
        emit("JC SKIP_CONT_" + (contEtq));
        emit("INC contador_delete     ; contador para el LCD (device 2)");
        emit("SKIP_CONT_" + (contEtq++) + ":");
    }

    private void traducirLog(List<String> args) {
        if (args.isEmpty()) return;
        emitc("log(...)");
        for (String a : args) {
            emitPunteroTexto("SI", a);
            emit("CALL IMPRIMIR_ASCIIZ");
        }
        emit("MOV AH, 02H");
        emit("MOV DL, 0DH");
        emit("INT 21H");
        emit("MOV DL, 0AH");
        emit("INT 21H                 ; salto de linea");
    }

    private void traducirAsignacion(String var, String rhs) {
        String[] opFound = new String[1];
        int idx;

        if ((idx = indexOfTopLevelOp(rhs, new String[]{" and ", " or "}, opFound)) >= 0) {
            String izq = rhs.substring(0, idx).trim();
            String der = rhs.substring(idx + opFound[0].length()).trim();
            boolean esAnd = opFound[0].trim().equals("and");
            emitc(var + " = " + izq + " " + opFound[0].trim() + " " + der);
            emit("MOV AX, [" + izq + "]");
            emit((esAnd ? "AND" : "OR") + " AX, [" + der + "]");
            emit("MOV [" + var + "], AX");
            return;
        }

        if ((idx = indexOfTopLevelOp(rhs, new String[]{"==", "!=", ">=", "<=", ">", "<"}, opFound)) >= 0) {
            String izq = rhs.substring(0, idx).trim();
            String der = rhs.substring(idx + opFound[0].length()).trim();
            traducirComparacion(var, izq, opFound[0], der);
            return;
        }

        if ((idx = indexOfTopLevel(rhs, "+")) >= 0) {
            String izq = rhs.substring(0, idx).trim();
            String der = rhs.substring(idx + 1).trim();
            traducirConcatenacion(var, izq, der);
            return;
        }

        emitc(var + " = " + rhs + " (constante, resuelta en compilacion)");
    }

    private void traducirComparacion(String destBool, String izq, String op, String der) {
        Tipo tIzq = tipoDeOperando(izq);
        boolean esTexto = (tIzq == Tipo.ATTR_EXT || tIzq == Tipo.ATTR_NAME || tIzq == Tipo.PATH || tIzq == Tipo.TEXTO || esCadena(izq));

        emitc(destBool + " = " + izq + " " + op + " " + der);

        if (esTexto) {
            emitPunteroTexto("SI", izq);
            emitPunteroTexto("DI", der);
            emit("CALL COMPARAR_TEXTO_CI  ; AX=0 si son iguales");
            int n = contEtq++;
            String lFin = "CMPT_FIN_" + n;
            emit("MOV WORD PTR [" + destBool + "], 0");
            if (op.equals("==")) {
                emit("CMP AX, 0"); emit("JNE " + lFin);
                emit("MOV WORD PTR [" + destBool + "], 1");
            } else if (op.equals("!=")) {
                emit("CMP AX, 0"); emit("JE " + lFin);
                emit("MOV WORD PTR [" + destBool + "], 1");
            } else {
                advertencias.add("Operador '" + op + "' no soportado para texto (" + izq + " " + op + " " + der + ")");
            }
            emit(lFin + ":");
            return;
        }

        cargarDword(izq, "CX", "BX");
        cargarDword(der, "AX", "DX");
        emitc("comparacion 32 bits: (BX:CX) " + op + " (DX:AX)");
        int n = contEtq++;
        String lTrue = "CMPN_TRUE_" + n;
        String lFin  = "CMPN_FIN_" + n;
        emit("MOV WORD PTR [" + destBool + "], 0");
        switch (op) {
            case "==":
                emit("CMP BX, DX"); emit("JNE " + lFin);
                emit("CMP CX, AX"); emit("JNE " + lFin);
                emit("MOV WORD PTR [" + destBool + "], 1"); emit(lFin + ":");
                break;
            case "!=":
                emit("CMP BX, DX"); emit("JNE " + lTrue);
                emit("CMP CX, AX"); emit("JE " + lFin);
                emit(lTrue + ":"); emit("MOV WORD PTR [" + destBool + "], 1"); emit(lFin + ":");
                break;
            case ">":
                emit("CMP BX, DX"); emit("JA " + lTrue); emit("JB " + lFin);
                emit("CMP CX, AX"); emit("JBE " + lFin);
                emit(lTrue + ":"); emit("MOV WORD PTR [" + destBool + "], 1"); emit(lFin + ":");
                break;
            case "<":
                emit("CMP BX, DX"); emit("JB " + lTrue); emit("JA " + lFin);
                emit("CMP CX, AX"); emit("JAE " + lFin);
                emit(lTrue + ":"); emit("MOV WORD PTR [" + destBool + "], 1"); emit(lFin + ":");
                break;
            case ">=":
                emit("CMP BX, DX"); emit("JA " + lTrue); emit("JB " + lFin);
                emit("CMP CX, AX"); emit("JB " + lFin);
                emit(lTrue + ":"); emit("MOV WORD PTR [" + destBool + "], 1"); emit(lFin + ":");
                break;
            case "<=":
                emit("CMP BX, DX"); emit("JB " + lTrue); emit("JA " + lFin);
                emit("CMP CX, AX"); emit("JA " + lFin);
                emit(lTrue + ":"); emit("MOV WORD PTR [" + destBool + "], 1"); emit(lFin + ":");
                break;
        }
    }

    private void traducirConcatenacion(String destVar, String izq, String der) {
        String buf = "BUF_" + destVar;
        emitc(destVar + " = " + izq + " + " + der + " (concatenacion en runtime)");
        emit("LEA DI, " + buf);
        emitPunteroTexto("SI", izq);
        emit("CALL ANEXAR_ASCIIZ");
        emitPunteroTexto("SI", der);
        emit("CALL ANEXAR_ASCIIZ");
        emit("MOV BYTE PTR [DI], 0");
    }

    // Patron para atributos usados EN LINEA sin pasar antes por una temporal explicita,
    // p.ej. dentro de una concatenacion: log("Archivo grande: " + item.name).
    // El generador de TAC solo crea una temporal para atributos dentro de condiciones (if);
    // en concatenacion/log el atributo aparece tal cual ("item.name"), asi que hay que
    // resolverlo aqui igual que si fuera un simbolo ya registrado.
    private static final Pattern P_INLINE_ATTR = Pattern.compile("^(\\w+)\\.(ext|size|name|date)$");

    private Simbolo resolverSimbolo(String tok) {
        Simbolo s = tabla.get(tok);
        if (s != null) return s;
        Matcher m = P_INLINE_ATTR.matcher(tok);
        if (m.matches()) {
            Simbolo base = tabla.get(m.group(1));
            if (base != null && base.scanAsociado != null) {
                Tipo t;
                switch (m.group(2)) {
                    case "ext":  t = Tipo.ATTR_EXT;  break;
                    case "name": t = Tipo.ATTR_NAME; break;
                    case "size": t = Tipo.ATTR_SIZE; break;
                    default:     t = Tipo.ATTR_DATE; break;
                }
                Simbolo sintetico = new Simbolo(t);
                sintetico.scanAsociado = base.scanAsociado;
                return sintetico;
            }
        }
        return null;
    }

    private Tipo tipoDeOperando(String tok) {
        if (esCadena(tok)) return Tipo.TEXTO;
        Simbolo s = resolverSimbolo(tok);
        return (s != null) ? s.tipo : Tipo.DESCONOCIDO;
    }

    private void emitPunteroTexto(String reg, String tok) {
        if (esCadena(tok)) { emit("LEA " + reg + ", " + etiquetaLiteral(tok)); return; }
        Simbolo s = resolverSimbolo(tok);
        if (s == null) { advertencias.add("Operando de texto no reconocido: " + tok); emit("MOV " + reg + ", 0"); return; }
        switch (s.tipo) {
            case ATTR_NAME:
                emit("LEA " + reg + ", DTA_" + iterDe(s.scanAsociado) + " + 1EH");
                return;
            case ATTR_EXT:
                emit("LEA SI, DTA_" + iterDe(s.scanAsociado) + " + 1EH");
                emit("CALL EXTRAER_EXT           ; SI queda apuntando a '.' + extension");
                if (!reg.equals("SI")) emit("MOV " + reg + ", SI");
                return;
            case PATH:
            case TEXTO:
            case CONCAT:
                emit("LEA " + reg + ", " + s.etiquetaDatos);
                return;
            default:
                advertencias.add("Operando '" + tok + "' no es de tipo texto (tipo=" + s.tipo + ")");
                emit("MOV " + reg + ", 0");
        }
    }

    private String resolverOperandoTexto(String tok) {
        if (esCadena(tok)) return etiquetaLiteral(tok);
        Simbolo s = resolverSimbolo(tok);
        if (s == null) { advertencias.add("Operando de texto no reconocido: " + tok); return null; }
        if (s.tipo == Tipo.ATTR_NAME) return "DTA_" + iterDe(s.scanAsociado) + " + 1EH";
        if (s.tipo == Tipo.PATH || s.tipo == Tipo.TEXTO || s.tipo == Tipo.CONCAT) return s.etiquetaDatos;
        if (s.tipo == Tipo.ATTR_EXT) return "__ATTR_EXT__:" + tok;
        advertencias.add("Operando '" + tok + "' no es de tipo texto imprimible (tipo=" + s.tipo + ")");
        return null;
    }

    private void cargarDword(String tok, String regBajo, String regAlto) {
        Tipo t = tipoDeOperando(tok);
        if (t == Tipo.ATTR_SIZE) {
            Simbolo s = resolverSimbolo(tok);
            String dta = "DTA_" + iterDe(s.scanAsociado);
            emit("MOV " + regBajo + ", WORD PTR [" + dta + " + 1AH]");
            emit("MOV " + regAlto + ", WORD PTR [" + dta + " + 1CH]");
            return;
        }
        if (t == Tipo.ATTR_DATE) {
            Simbolo s = resolverSimbolo(tok);
            String dta = "DTA_" + iterDe(s.scanAsociado);
            emit("MOV " + regBajo + ", WORD PTR [" + dta + " + 18H]");
            emit("MOV " + regAlto + ", 0");
            return;
        }
        if (t == Tipo.NUMERO) {
            long v = resolverSimbolo(tok).valorNumerico;
            emit("MOV " + regBajo + ", " + (v & 0xFFFF));
            emit("MOV " + regAlto + ", " + ((v >> 16) & 0xFFFF));
            return;
        }
        Long n = parseNumeroConSufijo(tok);
        if (n != null) {
            emit("MOV " + regBajo + ", " + (n & 0xFFFF));
            emit("MOV " + regAlto + ", " + ((n >> 16) & 0xFFFF));
            return;
        }
        advertencias.add("No se pudo resolver operando numerico: " + tok + " (se usa 0)");
        emit("MOV " + regBajo + ", 0");
        emit("MOV " + regAlto + ", 0");
    }

    private String iterDe(String scanVar) {
        for (Map.Entry<String, Simbolo> e : tabla.entrySet()) {
            if (e.getValue().tipo == Tipo.ITER && scanVar.equals(e.getValue().scanAsociado)) return e.getKey();
        }
        return scanVar;
    }

    private void asegurarBufferIter(String iterVar) {
        String key = "iterbuf:" + iterVar;
        if (yaGenerado.contains(key)) return;
        yaGenerado.add(key);
        data.append("    DTA_").append(iterVar).append("      DB 44 DUP(0)\n");
        data.append("    PRIMERA_").append(iterVar).append("  DB 1\n");
    }

    private void asegurarPatronEnCodigo(String scanVar) {
        String keyData = "patrondata:" + scanVar;
        if (!yaGenerado.contains(keyData)) {
            yaGenerado.add(keyData);
            data.append("    PATRON_").append(scanVar).append(" DB 128 DUP(0)\n");
        }
        String keyCode = "patroncode:" + scanVar;
        if (yaGenerado.contains(keyCode)) return;
        yaGenerado.add(keyCode);
        Simbolo s = tabla.get(scanVar);
        String ruta = (s != null && s.etiquetaDatos != null) ? s.etiquetaDatos : ("VAR_" + scanVar);
        emitc("construir PATRON_" + scanVar + " = " + ruta + " + \\*.* (una sola vez)");
        emit("LEA DI, PATRON_" + scanVar);
        emit("LEA SI, " + ruta);
        emit("CALL ANEXAR_ASCIIZ");
        emit("MOV AL, '\\'");
        emit("MOV [DI], AL");
        emit("INC DI");
        emit("LEA SI, PATRON_COMODIN");
        emit("CALL ANEXAR_ASCIIZ");
        emit("MOV BYTE PTR [DI], 0");
    }

    private void construirRuta(String bufferDestino, String rutaBaseEtiqueta, String nombreOEtiqueta) {
        emit("LEA DI, " + bufferDestino);
        emit("LEA SI, " + rutaBaseEtiqueta);
        emit("CALL ANEXAR_ASCIIZ");
        emit("MOV AL, '\\'");
        emit("MOV [DI], AL");
        emit("INC DI");
        if (nombreOEtiqueta.startsWith("__ATTR_EXT__:")) {
            advertencias.add("Ruta construida a partir de '.ext' no soportada directamente: " + nombreOEtiqueta);
        } else {
            emit("LEA SI, " + nombreOEtiqueta);
            emit("CALL ANEXAR_ASCIIZ");
        }
        emit("MOV BYTE PTR [DI], 0");
    }

    private boolean esCadena(String tok) {
        return tok.length() >= 2 && ((tok.startsWith("\"") && tok.endsWith("\"")) || (tok.startsWith("'") && tok.endsWith("'")));
    }

    private String contenidoCadena(String tok) { return tok.substring(1, tok.length() - 1); }

    private boolean pareceRuta(String contenido) { return contenido.matches("^[A-Za-z]:[/\\\\].*"); }

    private String etiquetaLiteral(String tokCadena) {
        String contenido = contenidoCadena(tokCadena);
        String normalizado = pareceRuta(contenido) ? contenido.replace('/', '\\') : contenido;
        String etiqueta = literalesTexto.get(normalizado);
        if (etiqueta != null) return etiqueta;
        etiqueta = "STRLIT_" + (contLit++);
        literalesTexto.put(normalizado, etiqueta);
        data.append("    ").append(etiqueta).append(" DB '").append(escaparApostrofe(normalizado)).append("',0\n");
        return etiqueta;
    }

    private String etiquetaPath(String nombreVar, String tokLiteral) {
        String etiqueta = "VAR_" + nombreVar;
        if (esCadena(tokLiteral)) {
            String contenido = contenidoCadena(tokLiteral);
            String normalizado = pareceRuta(contenido) ? contenido.replace('/', '\\') : contenido;
            data.append("    ").append(etiqueta).append(" DB '").append(escaparApostrofe(normalizado)).append("',0\n");
        } else {
            data.append("    ").append(etiqueta).append(" DB '").append(escaparApostrofe(tokLiteral)).append("',0\n");
        }
        return etiqueta;
    }

    private String escaparApostrofe(String s) { return s.replace("'", "''"); }

    private Long parseNumeroConSufijo(String tok) {
        Matcher m = Pattern.compile("^(\\d+)\\s*(B|KB|MB|GB|TB)?$", Pattern.CASE_INSENSITIVE).matcher(tok.trim());
        if (!m.matches()) return null;
        long base = Long.parseLong(m.group(1));
        String suf = m.group(2) == null ? "B" : m.group(2).toUpperCase();
        switch (suf) {
            case "B":  return base;
            case "KB": return base * 1024L;
            case "MB": return base * 1024L * 1024L;
            case "GB": return base * 1024L * 1024L * 1024L;
            case "TB": return base * 1024L * 1024L * 1024L * 1024L;
            default:   return base;
        }
    }

    private List<String> splitArgsTopLevel(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean q = false; char qc = 0; int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (q) { cur.append(c); if (c == qc) q = false; continue; }
            if (c == '"' || c == '\'') { q = true; qc = c; cur.append(c); continue; }
            if (c == '(') { depth++; cur.append(c); continue; }
            if (c == ')') { depth--; cur.append(c); continue; }
            if (c == ',' && depth == 0) { out.add(cur.toString().trim()); cur.setLength(0); continue; }
            cur.append(c);
        }
        if (cur.length() > 0) out.add(cur.toString().trim());
        out.removeIf(String::isEmpty);
        return out;
    }

    private void emit(String instr) { code.append("    ").append(instr).append("\n"); }
    private void emitc(String comentario) { code.append("    ; ").append(comentario).append("\n"); }

    private String bufferComunes() {
        StringBuilder sb = new StringBuilder();
        sb.append("\n    ; ---- buffers y variables de trabajo comunes ----\n");
        sb.append("    PATRON_COMODIN   DB '*.*',0\n");
        sb.append("    RUTA_ORIGEN      DB 128 DUP(0)\n");
        sb.append("    RUTA_DESTINO     DB 128 DUP(0)\n");
        sb.append("    HANDLE_ORIGEN    DW 0\n");
        sb.append("    HANDLE_DESTINO   DW 0\n");
        sb.append("    BUF_COPIA        DB 512 DUP(0)\n");
        sb.append("    BYTES_LEIDOS     DW 0\n\n");
        sb.append("    ; ---- contadores para el LCD (dispositivo 2, puertos 2040h-206Fh) ----\n");
        sb.append("    ; se incrementan en runtime cada vez que la operacion SE EJECUTA de verdad\n");
        sb.append("    ; (a diferencia del conteo estatico original, esto refleja cuantas veces\n");
        sb.append("    ; corrio dentro de los for-each, no solo cuantas veces aparece en el codigo)\n");
        sb.append("    contador_move    DW 0\n");
        sb.append("    contador_copy    DW 0\n");
        sb.append("    contador_delete  DW 0\n");
        sb.append("    contador_rename  DW 0\n");
        sb.append("    etiqueta_move    DB 'M:'\n");
        sb.append("    LONG_ETQ_MOVE    EQU $ - etiqueta_move\n");
        sb.append("    etiqueta_copy    DB ' C:'\n");
        sb.append("    LONG_ETQ_COPY    EQU $ - etiqueta_copy\n");
        sb.append("    etiqueta_delete  DB ' D:'\n");
        sb.append("    LONG_ETQ_DELETE  EQU $ - etiqueta_delete\n");
        sb.append("    etiqueta_rename  DB ' R:'\n");
        sb.append("    LONG_ETQ_RENAME  EQU $ - etiqueta_rename\n");
        sb.append("    mensaje_lcd      DB 48 DUP(' ')\n");
        sb.append("    longitud_msj_lcd DW 0\n");

        sb.append("    ; ---- device 3: Dot Matrix Display (2000h-2027h), 8 casillas de 5x7 puntos ----\n");
        sb.append("    ; fuente 5x7 propia: cada letra = 5 bytes (uno por columna), bit0=fila de arriba\n");
        sb.append("    DOT_MSG_INICIO DB 'EMPEZO',0\n");
        sb.append("    DOT_MSG_FIN    DB 'TERMINO',0\n");
        sb.append("    FUENTE_E DB 07FH,049H,049H,041H,000H\n");
        sb.append("    FUENTE_M DB 07FH,002H,002H,07FH,000H\n");
        sb.append("    FUENTE_P DB 07FH,009H,009H,00FH,000H\n");
        sb.append("    FUENTE_Z DB 071H,049H,045H,043H,000H\n");
        sb.append("    FUENTE_O DB 03EH,041H,041H,03EH,000H\n");
        sb.append("    FUENTE_T DB 001H,001H,07FH,001H,000H\n");
        sb.append("    FUENTE_R DB 07FH,009H,029H,04FH,000H\n");
        sb.append("    FUENTE_I DB 041H,07FH,07FH,041H,000H\n");
        sb.append("    FUENTE_N DB 07FH,00EH,038H,07FH,000H\n");

        for (Map.Entry<String, Simbolo> e : tabla.entrySet()) {
            String nombre = e.getKey();
            Simbolo s = e.getValue();
            if (s.tipo == Tipo.BOOL) sb.append("    ").append(nombre).append(" DW 0\n");
            else if (s.tipo == Tipo.CONCAT) sb.append("    BUF_").append(nombre).append(" DB 128 DUP(0)\n");
        }
        return sb.toString();
    }

    private String rutinasComunes() {
        StringBuilder r = new StringBuilder();

        r.append("; ==== ANEXAR_ASCIIZ: copia DS:SI a ES:DI hasta el 0 (sin escribirlo), avanza DI ====\n");
        r.append("ANEXAR_ASCIIZ PROC\n    PUSH AX\nAA_LOOP:\n    MOV AL, [SI]\n    CMP AL, 0\n    JE AA_FIN\n");
        r.append("    MOV [DI], AL\n    INC SI\n    INC DI\n    JMP AA_LOOP\nAA_FIN:\n    POP AX\n    RET\nANEXAR_ASCIIZ ENDP\n\n");

        r.append("; ==== IMPRIMIR_ASCIIZ: imprime DS:SI byte a byte hasta el 0 (INT 21h/02h) ====\n");
        r.append("IMPRIMIR_ASCIIZ PROC\n    PUSH AX\nIA_LOOP:\n    MOV DL, [SI]\n    CMP DL, 0\n    JE IA_FIN\n");
        r.append("    MOV AH, 02H\n    INT 21H\n    INC SI\n    JMP IA_LOOP\nIA_FIN:\n    POP AX\n    RET\nIMPRIMIR_ASCIIZ ENDP\n\n");

        r.append("; ==== EXTRAER_EXT: dado un ASCIIZ 8.3 en DS:SI, deja SI apuntando al '.' de la extension ====\n");
        r.append("; (si no hay punto, deja SI apuntando al byte 0 final, extension vacia)\n");
        r.append("EXTRAER_EXT PROC\n    PUSH AX\nEE_LOOP:\n    MOV AL, [SI]\n    CMP AL, 0\n    JE EE_FIN\n");
        r.append("    CMP AL, '.'\n    JE EE_FIN\n    INC SI\n    JMP EE_LOOP\nEE_FIN:\n    POP AX\n    RET\nEXTRAER_EXT ENDP\n\n");

        r.append("; ==== COMPARAR_TEXTO_CI: compara ASCIIZ en DS:SI vs DS:DI, insensible a mayus/minus ====\n");
        r.append("; Devuelve AX=0 si son iguales, distinto de 0 si no.\n");
        r.append("COMPARAR_TEXTO_CI PROC\n    PUSH SI\n    PUSH DI\n    PUSH BX\nCT_LOOP:\n");
        r.append("    MOV AL, [SI]\n    MOV BL, [DI]\n");
        r.append("    CMP AL, 'a'\n    JB CT_SKIP1\n    CMP AL, 'z'\n    JA CT_SKIP1\n    SUB AL, 20H\nCT_SKIP1:\n");
        r.append("    CMP BL, 'a'\n    JB CT_SKIP2\n    CMP BL, 'z'\n    JA CT_SKIP2\n    SUB BL, 20H\nCT_SKIP2:\n");
        r.append("    CMP AL, BL\n    JNE CT_DIFF\n    CMP AL, 0\n    JE CT_IGUAL\n    INC SI\n    INC DI\n    JMP CT_LOOP\n");
        r.append("CT_IGUAL:\n    MOV AX, 0\n    JMP CT_FIN\nCT_DIFF:\n    MOV AX, 1\nCT_FIN:\n");
        r.append("    POP BX\n    POP DI\n    POP SI\n    RET\nCOMPARAR_TEXTO_CI ENDP\n\n");

        r.append("; ==== COPIAR_ARCHIVO_REAL: copia RUTA_ORIGEN -> RUTA_DESTINO real (abrir+leer+escribir+cerrar) ====\n");
        r.append("COPIAR_ARCHIVO_REAL PROC\n    PUSH AX\n    PUSH BX\n    PUSH CX\n    PUSH DX\n\n");
        r.append("    MOV AH, 3DH\n    MOV AL, 0\n    LEA DX, RUTA_ORIGEN\n    INT 21H\n    JC CAR_FIN\n");
        r.append("    MOV HANDLE_ORIGEN, AX\n\n");
        r.append("    MOV AH, 3CH\n    MOV CX, 0\n    LEA DX, RUTA_DESTINO\n    INT 21H\n    JC CAR_CERRAR_ORIGEN\n");
        r.append("    MOV HANDLE_DESTINO, AX\n\n");
        r.append("CAR_LOOP:\n    MOV AH, 3FH\n    MOV BX, HANDLE_ORIGEN\n    MOV CX, 512\n    LEA DX, BUF_COPIA\n    INT 21H\n");
        r.append("    JC CAR_CERRAR_AMBOS\n    MOV BYTES_LEIDOS, AX\n    CMP AX, 0\n    JE CAR_CERRAR_AMBOS\n\n");
        r.append("    MOV AH, 40H\n    MOV BX, HANDLE_DESTINO\n    MOV CX, BYTES_LEIDOS\n    LEA DX, BUF_COPIA\n    INT 21H\n");
        r.append("    JMP CAR_LOOP\n\n");
        r.append("CAR_CERRAR_AMBOS:\n    MOV AH, 3EH\n    MOV BX, HANDLE_DESTINO\n    INT 21H\n");
        r.append("CAR_CERRAR_ORIGEN:\n    MOV AH, 3EH\n    MOV BX, HANDLE_ORIGEN\n    INT 21H\n");
        r.append("CAR_FIN:\n    POP DX\n    POP CX\n    POP BX\n    POP AX\n    RET\nCOPIAR_ARCHIVO_REAL ENDP\n\n");

        return r.toString();
    }

    // ==================== Device 2: LCD (adaptado de la version original del equipo) ====================
    // A diferencia de la version original (que contaba ocurrencias de move/copy/delete/rename
    // en el TEXTO del TAC, sin importar si en verdad se ejecutaban), aqui los contadores se
    // incrementan en runtime justo despues de que el INT 21h correspondiente tuvo exito
    // (ver traducirMoverOCopiar/traducirBorrar/traducirRenombrar). Si un for-each mueve 5
    // archivos, el LCD va a mostrar M:5, no M:1.

    private String rutinasLcd() {
        StringBuilder r = new StringBuilder();

        r.append("; ==== CONVERTIR_NUM: convierte el numero en AX a digitos ASCII en ES:[DI], avanza DI ====\n");
        r.append("CONVERTIR_NUM PROC\n");
        r.append("    PUSH BX\n    PUSH DX\n\n");
        r.append("    MOV CX, 0\n\n");
        r.append("    CMP AX, 0\n    JNE CN_CONVERTIR\n");
        r.append("    MOV DL, '0'\n    PUSH DX\n    INC CX\n    JMP CN_ESCRIBIR\n\n");
        r.append("CN_CONVERTIR:\n    MOV BX, 10\n");
        r.append("CN_DIVIDIR:\n    CMP AX, 0\n    JE CN_ESCRIBIR\n");
        r.append("    XOR DX, DX\n    DIV BX\n    ADD DL, '0'\n    PUSH DX\n    INC CX\n    JMP CN_DIVIDIR\n\n");
        r.append("CN_ESCRIBIR:\n    MOV BX, CX\n");
        r.append("CN_POP_LOOP:\n    CMP CX, 0\n    JE CN_FIN\n");
        r.append("    POP DX\n    MOV ES:[DI], DL\n    INC DI\n    DEC CX\n    JMP CN_POP_LOOP\n\n");
        r.append("CN_FIN:\n    MOV CX, BX\n\n    POP DX\n    POP BX\n    RET\nCONVERTIR_NUM ENDP\n\n");

        r.append("; ==== CONSTRUIR_MENSAJE_LCD: arma 'mensaje_lcd' = M:<n> C:<n> D:<n> R:<n> ====\n");
        r.append("CONSTRUIR_MENSAJE_LCD PROC\n");
        r.append("    PUSH AX\n    PUSH CX\n    PUSH SI\n    PUSH DI\n\n");
        r.append("    CLD\n    LEA DI, mensaje_lcd\n\n");
        r.append("    LEA SI, etiqueta_move\n    MOV CX, LONG_ETQ_MOVE\n    REP MOVSB\n");
        r.append("    MOV AX, contador_move\n    CALL CONVERTIR_NUM\n\n");
        r.append("    LEA SI, etiqueta_copy\n    MOV CX, LONG_ETQ_COPY\n    REP MOVSB\n");
        r.append("    MOV AX, contador_copy\n    CALL CONVERTIR_NUM\n\n");
        r.append("    LEA SI, etiqueta_delete\n    MOV CX, LONG_ETQ_DELETE\n    REP MOVSB\n");
        r.append("    MOV AX, contador_delete\n    CALL CONVERTIR_NUM\n\n");
        r.append("    LEA SI, etiqueta_rename\n    MOV CX, LONG_ETQ_RENAME\n    REP MOVSB\n");
        r.append("    MOV AX, contador_rename\n    CALL CONVERTIR_NUM\n\n");
        r.append("    MOV AX, DI\n    LEA BX, mensaje_lcd\n    SUB AX, BX\n    MOV longitud_msj_lcd, AX\n\n");
        r.append("    POP DI\n    POP SI\n    POP CX\n    POP AX\n    RET\nCONSTRUIR_MENSAJE_LCD ENDP\n\n");

        r.append("; ==== MOSTRAR_LCD: envia 'mensaje_lcd' al LCD mapeado por puertos 2040h-206Fh ====\n");
        r.append("MOSTRAR_LCD PROC\n");
        r.append("    PUSH AX\n    PUSH CX\n    PUSH DX\n    PUSH SI\n\n");
        r.append("    LEA SI, mensaje_lcd\n    MOV CX, longitud_msj_lcd\n    MOV DX, 2040H\n\n");
        r.append("MLCD_LOOP:\n    CMP CX, 0\n    JE MLCD_FIN\n");
        r.append("    MOV AL, [SI]\n    OUT DX, AL\n    INC SI\n    INC DX\n    DEC CX\n    JMP MLCD_LOOP\n\n");
        r.append("MLCD_FIN:\n    POP SI\n    POP DX\n    POP CX\n    POP AX\n    RET\nMOSTRAR_LCD ENDP\n\n");

        return r.toString();
    }

    // ==================== Device 3: Dot Matrix Display (2000h-2027h) ====================
    // Mismo mecanismo que el LCD (puertos, OUT DX,AL), pero 8 casillas de 5 columnas cada
    // una (40 puertos = 8 caracteres x 5 columnas). Fuente 5x7 propia, solo con las letras
    // que se usan en "EMPEZO" / "TERMINO". Si aparece una letra no soportada, se deja en blanco.
    private String rutinasDotMatrix() {
        StringBuilder r = new StringBuilder();

        r.append("; ==== MOSTRAR_DOT_MATRIX: escribe un mensaje (hasta 8 letras) en el Dot Matrix ====\n");
        r.append("; Entrada: DS:SI = ASCIIZ del mensaje (mayusculas). Rellena con blanco lo que sobre.\n");
        r.append("MOSTRAR_DOT_MATRIX PROC\n");
        r.append("    PUSH AX\n    PUSH BX\n    PUSH CX\n    PUSH DX\n    PUSH SI\n\n");
        r.append("    MOV DX, 2000H\n    MOV CX, 8\n");
        r.append("MDM_LOOP:\n");
        r.append("    CMP CX, 0\n    JE MDM_FIN\n");
        r.append("    MOV AL, [SI]\n");
        r.append("    CMP AL, 0\n    JE MDM_BLANCO\n");
        r.append("    CALL DOT_BUSCAR_LETRA\n");
        r.append("    CMP BX, -1\n    JE MDM_BLANCO\n");
        r.append("    CALL DOT_ENVIAR_5\n");
        r.append("    INC SI\n");
        r.append("    JMP MDM_SIGUIENTE\n");
        r.append("MDM_BLANCO:\n");
        r.append("    CALL DOT_ENVIAR_BLANCO\n");
        r.append("MDM_SIGUIENTE:\n");
        r.append("    ADD DX, 5\n    DEC CX\n    JMP MDM_LOOP\n");
        r.append("MDM_FIN:\n");
        r.append("    POP SI\n    POP DX\n    POP CX\n    POP BX\n    POP AX\n    RET\n");
        r.append("MOSTRAR_DOT_MATRIX ENDP\n\n");

        r.append("; ==== DOT_BUSCAR_LETRA: AL=letra -> BX=offset a sus 5 bytes de fuente (o BX=-1) ====\n");
        r.append("DOT_BUSCAR_LETRA PROC\n");
        r.append("    CMP AL, 'E'\n    JNE DBL_M\n    LEA BX, FUENTE_E\n    RET\n");
        r.append("DBL_M:\n    CMP AL, 'M'\n    JNE DBL_P\n    LEA BX, FUENTE_M\n    RET\n");
        r.append("DBL_P:\n    CMP AL, 'P'\n    JNE DBL_Z\n    LEA BX, FUENTE_P\n    RET\n");
        r.append("DBL_Z:\n    CMP AL, 'Z'\n    JNE DBL_O\n    LEA BX, FUENTE_Z\n    RET\n");
        r.append("DBL_O:\n    CMP AL, 'O'\n    JNE DBL_T\n    LEA BX, FUENTE_O\n    RET\n");
        r.append("DBL_T:\n    CMP AL, 'T'\n    JNE DBL_R\n    LEA BX, FUENTE_T\n    RET\n");
        r.append("DBL_R:\n    CMP AL, 'R'\n    JNE DBL_I\n    LEA BX, FUENTE_R\n    RET\n");
        r.append("DBL_I:\n    CMP AL, 'I'\n    JNE DBL_N\n    LEA BX, FUENTE_I\n    RET\n");
        r.append("DBL_N:\n    CMP AL, 'N'\n    JNE DBL_NONE\n    LEA BX, FUENTE_N\n    RET\n");
        r.append("DBL_NONE:\n    MOV BX, -1\n    RET\n");
        r.append("DOT_BUSCAR_LETRA ENDP\n\n");

        r.append("; ==== DOT_ENVIAR_5: envia los 5 bytes en DS:[BX] a los puertos DX..DX+4 ====\n");
        r.append("DOT_ENVIAR_5 PROC\n");
        r.append("    PUSH AX\n    PUSH DX\n");
        r.append("    MOV AL, [BX]\n    OUT DX, AL\n    INC DX\n");
        r.append("    MOV AL, [BX+1]\n    OUT DX, AL\n    INC DX\n");
        r.append("    MOV AL, [BX+2]\n    OUT DX, AL\n    INC DX\n");
        r.append("    MOV AL, [BX+3]\n    OUT DX, AL\n    INC DX\n");
        r.append("    MOV AL, [BX+4]\n    OUT DX, AL\n");
        r.append("    POP DX\n    POP AX\n    RET\n");
        r.append("DOT_ENVIAR_5 ENDP\n\n");

        r.append("; ==== DOT_ENVIAR_BLANCO: apaga las 5 columnas en los puertos DX..DX+4 ====\n");
        r.append("DOT_ENVIAR_BLANCO PROC\n");
        r.append("    PUSH AX\n    PUSH DX\n");
        r.append("    MOV AL, 0\n");
        r.append("    OUT DX, AL\n    INC DX\n");
        r.append("    OUT DX, AL\n    INC DX\n");
        r.append("    OUT DX, AL\n    INC DX\n");
        r.append("    OUT DX, AL\n    INC DX\n");
        r.append("    OUT DX, AL\n");
        r.append("    POP DX\n    POP AX\n    RET\n");
        r.append("DOT_ENVIAR_BLANCO ENDP\n\n");

        return r.toString();
    }

    // ==================== Entrada alternativa: desde cuadruplos (List<ParserTAC.CuadruploTAC>) ====================
    // Reconstruye el TAC en texto a partir de los cuadruplos ya parseados por ParserTAC
    // (los mismos que alimentan las tablas de Tripletas/Cuadruplos en la UI) y delega en
    // generar(String). No requiere cambiar nada de ParserTAC ni de la UI existente.

    public String generar(List<ParserTAC.CuadruploTAC> cuadruplos) {
        return generar(cuadruplosATexto(cuadruplos));
    }

    public String generarDesdeResultadoTAC(ParserTAC.ResultadoTAC resultado) {
        if (resultado == null) return generar((String) null);
        return generar(resultado.getCuadruplos());
    }

    public void generarArchivo(List<ParserTAC.CuadruploTAC> cuadruplos, String rutaSalida) throws IOException {
        generarArchivo(cuadruplosATexto(cuadruplos), rutaSalida);
    }

    private String cuadruplosATexto(List<ParserTAC.CuadruploTAC> cuadruplos) {
        if (cuadruplos == null) return "";
        StringBuilder sb = new StringBuilder();
        for (ParserTAC.CuadruploTAC c : cuadruplos) {
            String op = c.getOp() == null ? "" : c.getOp();
            String arg1 = c.getArg1() == null ? "" : c.getArg1();
            String arg2 = c.getArg2() == null ? "" : c.getArg2();
            String resultado = c.getResultado() == null ? "" : c.getResultado();

            switch (op) {
                case "LABEL":
                    sb.append(resultado).append(":\n");
                    break;
                case "IF_FALSE":
                    sb.append("if_false ").append(arg1).append(" goto ").append(resultado).append("\n");
                    break;
                case "GOTO":
                    sb.append("goto ").append(resultado).append("\n");
                    break;
                case "CALL":
                    String llamada = arg2.isEmpty() ? ("call " + arg1) : ("call " + arg1 + ", " + arg2);
                    if (resultado != null && !resultado.isEmpty()) {
                        sb.append(resultado).append(" = ").append(llamada).append("\n");
                    } else {
                        sb.append(llamada).append("\n");
                    }
                    break;
                case "ATTR":
                    sb.append(resultado).append(" = ").append(arg1).append(".").append(arg2).append("\n");
                    break;
                case "=":
                    sb.append(resultado).append(" = ").append(arg1).append("\n");
                    break;
                default:
                    sb.append(resultado).append(" = ").append(arg1).append(" ").append(op).append(" ").append(arg2).append("\n");
            }
        }
        return sb.toString();
    }
}
