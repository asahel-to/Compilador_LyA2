package parser;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.util.List;

/**
 * Fase de Generación de Código Objeto.
 *
 * Recorre los CuadruploTAC producidos por ParserTAC y, por cada llamada a
 * move/copy/delete/rename detectada (op == "CALL", arg1 == nombre de la función),
 * incrementa un contador INDEPENDIENTE para ese tipo de operación. Al final concatena
 * los 4 valores en un mensaje compacto y lo copia a la memoria mapeada del LCD.
 *
 * No genera la lógica real de mover/copiar/eliminar/renombrar archivos: eso ya lo
 * resuelve SortScriptVM en tiempo de interpretación. Aquí solo se cuenta cuántas
 * veces aparece cada operación en el programa.
 *
 * Nota sobre el LCD: la ventana de memoria mapeada mide solo 48 bytes (2040h..206Fh),
 * por eso el mensaje usa etiquetas cortas ("M:", "C:", "D:", "R:") en vez de palabras
 * completas -- con palabras completas el mensaje no cabria ni con un solo digito por contador.
 */
public class GeneradorCodigoObjeto {

    // Nombres de función tal como los emite GeneradorCodigoIntermedio.generarFuncion()
    // (ver ParserLL1: FUNC_MOVE -> "move", FUNC_COPY -> "copy", FUNC_DELETE -> "delete", FUNC_RENAME -> "rename")
    private static String contadorParaFuncion(String nombreFuncion) {
        if (nombreFuncion == null) return null;
        String n = nombreFuncion.trim().toLowerCase();
        switch (n) {
            case "move":   return "contador_move";
            case "copy":   return "contador_copy";
            case "delete": return "contador_delete";
            case "rename": return "contador_rename";
            default:       return null;
        }
    }

    /**
     * Genera el código objeto completo (.asm) a partir de los cuádruplos TAC ya parseados.
     */
    public String generar(List<ParserTAC.CuadruploTAC> cuadruplos) {
        StringBuilder asm = new StringBuilder();

        asm.append(".MODEL SMALL\n");
        asm.append(".STACK 100H\n\n");
        asm.append(".DATA\n");
        asm.append("    contador_move    DW  0\n");
        asm.append("    contador_copy    DW  0\n");
        asm.append("    contador_delete  DW  0\n");
        asm.append("    contador_rename  DW  0\n\n");
        asm.append("    etiqueta_move    DB  'M:'\n");
        asm.append("    LONG_ETQ_MOVE    EQU $ - etiqueta_move\n");
        asm.append("    etiqueta_copy    DB  ' C:'\n");
        asm.append("    LONG_ETQ_COPY    EQU $ - etiqueta_copy\n");
        asm.append("    etiqueta_delete  DB  ' D:'\n");
        asm.append("    LONG_ETQ_DELETE  EQU $ - etiqueta_delete\n");
        asm.append("    etiqueta_rename  DB  ' R:'\n");
        asm.append("    LONG_ETQ_RENAME  EQU $ - etiqueta_rename\n\n");
        asm.append("    mensaje_final    DB  48 DUP(' ')\n");
        asm.append("    longitud_msj     DW  0\n\n");
        asm.append(".CODE\n");
        asm.append("MAIN PROC\n");
        asm.append("    MOV AX, @DATA\n");
        asm.append("    MOV DS, AX\n");
        asm.append("    MOV ES, AX\n\n");

        asm.append("    ; ==== Instrucciones generadas a partir de los cuadruplos TAC ====\n");
        int totalOperaciones = 0;
        if (cuadruplos != null) {
            for (ParserTAC.CuadruploTAC c : cuadruplos) {
                String op = c.getOp() == null ? "" : c.getOp().trim();
                if ("CALL".equalsIgnoreCase(op)) {
                    String contador = contadorParaFuncion(c.getArg1());
                    if (contador != null) {
                        asm.append("    INC ").append(contador).append("        ; ").append(c.getArg1());
                        if (c.getArg2() != null && !c.getArg2().trim().isEmpty()) {
                            asm.append(" (").append(c.getArg2()).append(")");
                        }
                        asm.append("\n");
                        totalOperaciones++;
                    }
                }
            }
        }
        asm.append("    ; total de operaciones detectadas en tiempo de compilacion: ")
           .append(totalOperaciones).append("\n\n");

        asm.append("    CALL CONSTRUIR_MENSAJE\n");
        asm.append("    CALL MOSTRAR_LCD\n\n");
        asm.append("    MOV AH, 4CH\n");
        asm.append("    INT 21H\n");
        asm.append("MAIN ENDP\n\n");

        asm.append(rutinaConvertirNum());
        asm.append(rutinaConstruirMensaje());
        asm.append(rutinaMostrarLcd());
        asm.append("END MAIN\n");

        return asm.toString();
    }

    /** Atajo cuando ya tienes el ResultadoTAC completo (res.getCuadruplos()). */
    public String generarDesdeResultadoTAC(ParserTAC.ResultadoTAC resultado) {
        if (resultado == null) return generar(null);
        return generar(resultado.getCuadruplos());
    }

    // Rutina generica: convierte el numero en AX a digitos ASCII y los escribe
    // directamente en ES:[DI], avanzando DI. Devuelve en CX cuantos digitos escribio.
    // AX y DI se usan como entrada/salida a proposito (no se restauran).
    private String rutinaConvertirNum() {
        return
            "CONVERTIR_NUM PROC\n" +
            "    PUSH BX\n" +
            "    PUSH DX\n\n" +
            "    MOV CX, 0\n\n" +
            "    CMP AX, 0\n" +
            "    JNE CN_CONVERTIR\n" +
            "    MOV DL, '0'\n" +
            "    PUSH DX\n" +
            "    INC CX\n" +
            "    JMP CN_ESCRIBIR\n\n" +
            "CN_CONVERTIR:\n" +
            "    MOV BX, 10\n" +
            "CN_DIVIDIR:\n" +
            "    CMP AX, 0\n" +
            "    JE CN_ESCRIBIR\n" +
            "    XOR DX, DX\n" +
            "    DIV BX\n" +
            "    ADD DL, '0'\n" +
            "    PUSH DX\n" +
            "    INC CX\n" +
            "    JMP CN_DIVIDIR\n\n" +
            "CN_ESCRIBIR:\n" +
            "    MOV BX, CX          ; guardamos cuantos digitos hay antes de usar CX como contador de pops\n" +
            "CN_POP_LOOP:\n" +
            "    CMP CX, 0\n" +
            "    JE CN_FIN\n" +
            "    POP DX\n" +
            "    MOV ES:[DI], DL\n" +
            "    INC DI\n" +
            "    DEC CX\n" +
            "    JMP CN_POP_LOOP\n\n" +
            "CN_FIN:\n" +
            "    MOV CX, BX          ; CX = cantidad de digitos escritos (valor de retorno)\n\n" +
            "    POP DX\n" +
            "    POP BX\n" +
            "    RET\n" +
            "CONVERTIR_NUM ENDP\n\n";
    }

    // Arma 'mensaje_final' como "M:<n> C:<n> D:<n> R:<n>" usando los 4 contadores,
    // y guarda la longitud total resultante en 'longitud_msj'.
    private String rutinaConstruirMensaje() {
        return
            "CONSTRUIR_MENSAJE PROC\n" +
            "    PUSH AX\n" +
            "    PUSH CX\n" +
            "    PUSH SI\n" +
            "    PUSH DI\n\n" +
            "    CLD\n" +
            "    LEA DI, mensaje_final\n\n" +
            "    LEA SI, etiqueta_move\n" +
            "    MOV CX, LONG_ETQ_MOVE\n" +
            "    REP MOVSB                 ; \"M:\"\n" +
            "    MOV AX, contador_move\n" +
            "    CALL CONVERTIR_NUM        ; escribe digitos en ES:[DI], avanza DI\n\n" +
            "    LEA SI, etiqueta_copy\n" +
            "    MOV CX, LONG_ETQ_COPY\n" +
            "    REP MOVSB                 ; \" C:\"\n" +
            "    MOV AX, contador_copy\n" +
            "    CALL CONVERTIR_NUM\n\n" +
            "    LEA SI, etiqueta_delete\n" +
            "    MOV CX, LONG_ETQ_DELETE\n" +
            "    REP MOVSB                 ; \" D:\"\n" +
            "    MOV AX, contador_delete\n" +
            "    CALL CONVERTIR_NUM\n\n" +
            "    LEA SI, etiqueta_rename\n" +
            "    MOV CX, LONG_ETQ_RENAME\n" +
            "    REP MOVSB                 ; \" R:\"\n" +
            "    MOV AX, contador_rename\n" +
            "    CALL CONVERTIR_NUM\n\n" +
            "    MOV AX, DI\n" +
            "    LEA BX, mensaje_final\n" +
            "    SUB AX, BX\n" +
            "    MOV longitud_msj, AX      ; longitud total = DI final - inicio del buffer\n\n" +
            "    POP DI\n" +
            "    POP SI\n" +
            "    POP CX\n" +
            "    POP AX\n" +
            "    RET\n" +
            "CONSTRUIR_MENSAJE ENDP\n\n";
    }

    // Envia 'mensaje_final' al dispositivo LCD de EMU8086, que esta MAPEADO POR
    // PUERTOS DE E/S (no por memoria): cada caracter va a un puerto distinto,
    // empezando en 2040h y hasta 206Fh (48 puertos = 48 caracteres del LCD).
    // Por eso se usa OUT DX,AL en un bucle en vez de copiar a memoria con MOVSB
    // (los puertos >255 obligan a usar DX como registro de puerto).
    private String rutinaMostrarLcd() {
        return
            "MOSTRAR_LCD PROC\n" +
            "    PUSH AX\n" +
            "    PUSH CX\n" +
            "    PUSH DX\n" +
            "    PUSH SI\n\n" +
            "    LEA SI, mensaje_final\n" +
            "    MOV CX, longitud_msj\n" +
            "    MOV DX, 2040H       ; primer puerto del LCD (AJUSTAR si tu simulador usa otro rango)\n\n" +
            "MLCD_LOOP:\n" +
            "    CMP CX, 0\n" +
            "    JE MLCD_FIN\n" +
            "    MOV AL, [SI]\n" +
            "    OUT DX, AL          ; envia el caracter al puerto DX del LCD\n" +
            "    INC SI\n" +
            "    INC DX              ; siguiente caracter -> siguiente puerto\n" +
            "    DEC CX\n" +
            "    JMP MLCD_LOOP\n\n" +
            "MLCD_FIN:\n" +
            "    POP SI\n" +
            "    POP DX\n" +
            "    POP CX\n" +
            "    POP AX\n" +
            "    RET\n" +
            "MOSTRAR_LCD ENDP\n\n";
    }

    public void generarArchivo(List<ParserTAC.CuadruploTAC> cuadruplos, String rutaSalida) throws IOException {
        String codigo = generar(cuadruplos);
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(rutaSalida))) {
            writer.write(codigo);
        }
    }
}
