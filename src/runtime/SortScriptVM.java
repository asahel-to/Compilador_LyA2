package runtime;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class SortScriptVM {
    private static final Pattern ATTR_PATTERN = Pattern.compile("^(\\w+)\\.(ext|size|name|date)$");

    private final Map<String, Object> vars = new LinkedHashMap<>();
    private final Map<String, Integer> labelIndex = new HashMap<>();
    private final List<String> lines = new ArrayList<>();
    private final List<String> log = new ArrayList<>();
    private final PrintStream out;
    private BackupManager backup;
    private boolean dryRun = false;
    private int pc = 0;

    public SortScriptVM() { this(System.out); }
    public SortScriptVM(PrintStream out) { this.out = out; }

    public void setDryRun(boolean dry) { this.dryRun = dry; }
    public boolean isDryRun() { return dryRun; }
    public List<String> getLog() { return Collections.unmodifiableList(log); }
    public Map<String, Object> getVars() { return Collections.unmodifiableMap(vars); }

    public void ejecutar(String tac) throws IOException {
        lines.clear();
        labelIndex.clear();
        vars.clear();
        log.clear();
        pc = 0;

        for (String raw : tac.split("\\r?\\n")) {
            String line = raw.trim();
            if (!line.isEmpty()) lines.add(line);
        }

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.endsWith(":")) {
                labelIndex.put(line.substring(0, line.length() - 1).trim(), i);
            }
        }

        Path backupRoot = Paths.get("backups").toAbsolutePath();
        try {
            backup = new BackupManager(backupRoot);
        } catch (IOException e) {
            log.add("Advertencia: No se pudo crear backups: " + e.getMessage());
        }

        while (pc < lines.size()) {
            String line = lines.get(pc);
            pc++;
            executeLine(line);
        }

        if (backup != null && backup.getBackupCount() > 0) {
            try { backup.writeManifest(); } catch (IOException e) {}
        }
    }

    private void executeLine(String line) throws IOException {
        if (line.endsWith(":")) return;
        if (line.startsWith("if_false ")) { handleIfFalse(line); return; }
        if (line.startsWith("goto ")) { jump(line.substring(5).trim()); return; }
        if (line.startsWith("call ")) { handleCall(line); return; }
        if (line.contains("=")) { handleAssignment(line); return; }
    }

    private void handleIfFalse(String line) {
        String body = line.substring(9).trim();
        int gi = body.indexOf(" goto ");
        if (gi < 0) return;
        String condToken = body.substring(0, gi).trim();
        String label = body.substring(gi + 6).trim();
        Object val = resolveToken(condToken);
        boolean isFalse = val == null || val.equals(false) || val.equals(0)
                || "false".equals(val) || val.equals("");
        if (isFalse) jump(label);
    }

    private void jump(String label) {
        Integer idx = labelIndex.get(label);
        if (idx != null) pc = idx + 1;
    }

    private void handleAssignment(String line) {
        int eq = line.indexOf('=');
        String lhs = line.substring(0, eq).trim();
        String rhs = line.substring(eq + 1).trim();
        if (rhs.startsWith("call ")) {
            handleCallAsAssignment(lhs, rhs.substring(5).trim());
        } else {
            vars.put(lhs, evalExpression(rhs));
        }
    }

    private void handleCallAsAssignment(String lhs, String callBody) {
        String[] parts = splitArgs(callBody);
        String func = parts[0].trim();
        switch (func) {
            case "scan": {
                if (parts.length < 2) { vars.put(lhs, Collections.emptyList()); return; }
                Path dir = Paths.get(unquote(parts[1].trim())).toAbsolutePath();
                if (!Files.isDirectory(dir)) {
                    log.add("Error scan: '" + dir + "' no es directorio v\u00e1lido");
                    vars.put(lhs, Collections.emptyList()); return;
                }
                try (Stream<Path> s = Files.list(dir)) {
                    List<Path> files = s.filter(p -> !Files.isDirectory(p)).collect(Collectors.toList());
                    vars.put(lhs, files);
                    log.add("scan(" + dir + ") -> " + files.size() + " archivo(s)");
                } catch (IOException e) {
                    log.add("Error scan: " + e.getMessage());
                    vars.put(lhs, Collections.emptyList());
                }
                break;
            }
            case "inicializar_iterador": {
                Object src = resolveToken(parts.length > 1 ? parts[1].trim() : "");
                if (src instanceof List) vars.put(lhs, ((List<Path>) src).iterator());
                else vars.put(lhs, Collections.<Path>emptyList().iterator());
                break;
            }
            case "tiene_siguiente": {
                Object src = resolveToken(parts.length > 1 ? parts[1].trim() : "");
                if (src instanceof Iterator) vars.put(lhs, ((Iterator<?>) src).hasNext());
                else vars.put(lhs, false);
                break;
            }
            case "siguiente": {
                Object src = resolveToken(parts.length > 1 ? parts[1].trim() : "");
                if (src instanceof Iterator) {
                    Iterator<Path> it = (Iterator<Path>) src;
                    vars.put(lhs, it.hasNext() ? it.next() : null);
                } else vars.put(lhs, null);
                break;
            }
            default: vars.put(lhs, null);
        }
    }

    private void handleCall(String line) throws IOException {
        String callBody = line.substring(5).trim();
        if (callBody.equals("done")) { log.add("done()"); return; }
        String[] parts = splitArgs(callBody);
        String func = parts[0].trim();
        String[] args = parts.length > 1 ? Arrays.copyOfRange(parts, 1, parts.length) : new String[0];
        switch (func) {
            case "move": executeMove(args); break;
            case "copy": executeCopy(args); break;
            case "delete": executeDelete(args); break;
            case "rename": executeRename(args); break;
            case "log": executeLog(args); break;
            default: log.add("Funci\u00f3n desconocida: " + func);
        }
    }

    private void executeMove(String[] args) throws IOException {
        if (args.length < 2) { log.add("Error: move requiere 2 argumentos"); return; }
        Path src = toPath(args[0]);
        Path dest = toPath(args[1]);
        if (src == null) { log.add("Error move: source es null"); return; }
        if (dest == null) { log.add("Error move: dest es null"); return; }
        if (!Files.exists(src)) { log.add("Error move: '" + src + "' no existe"); return; }
        if (backup != null) backup.backupBeforeMove(src);
        if (Files.isDirectory(dest)) dest = dest.resolve(src.getFileName());
        if (dryRun) { log.add("[DRY-RUN] move " + src + " -> " + dest); return; }
        Files.createDirectories(dest.getParent());
        Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
        log.add("move " + src.getFileName() + " -> " + dest);
    }

    private void executeCopy(String[] args) throws IOException {
        if (args.length < 2) { log.add("Error: copy requiere 2 argumentos"); return; }
        Path src = toPath(args[0]);
        Path dest = toPath(args[1]);
        if (src == null) { log.add("Error copy: source es null"); return; }
        if (dest == null) { log.add("Error copy: dest es null"); return; }
        if (!Files.exists(src)) { log.add("Error copy: '" + src + "' no existe"); return; }
        if (Files.isDirectory(dest)) dest = dest.resolve(src.getFileName());
        if (dryRun) { log.add("[DRY-RUN] copy " + src + " -> " + dest); return; }
        Files.createDirectories(dest.getParent());
        Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING);
        log.add("copy " + src.getFileName() + " -> " + dest);
    }

    private void executeDelete(String[] args) throws IOException {
        if (args.length < 1) { log.add("Error: delete requiere 1 argumento"); return; }
        Path src = toPath(args[0]);
        if (src == null) { log.add("Error delete: source es null"); return; }
        if (!Files.exists(src)) { log.add("Error delete: '" + src + "' no existe"); return; }
        if (backup != null) backup.backupBeforeDelete(src);
        if (dryRun) { log.add("[DRY-RUN] delete " + src); return; }
        Files.delete(src);
        log.add("delete " + src.getFileName());
    }

    private void executeRename(String[] args) throws IOException {
        if (args.length < 2) { log.add("Error: rename requiere 2 argumentos"); return; }
        Path src = toPath(args[0]);
        String newName = unquote(args[1].trim());
        if (src == null) { log.add("Error rename: source es null"); return; }
        if (!Files.exists(src)) { log.add("Error rename: '" + src + "' no existe"); return; }
        if (backup != null) backup.backupBeforeRename(src);
        Path dest = src.getParent().resolve(newName);
        if (dryRun) { log.add("[DRY-RUN] rename " + src + " -> " + dest); return; }
        Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
        log.add("rename " + src.getFileName() + " -> " + dest.getFileName());
    }

    private void executeLog(String[] args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(" ");
            sb.append(unquote(args[i].trim()));
        }
        String msg = resolveConcat(sb.toString());
        log.add(msg);
        out.println(msg);
    }

    // ── Expression evaluation ──

    private Object evalExpression(String expr) {
        expr = expr.trim();
        if (expr.startsWith("call ")) {
            String[] parts = splitArgs(expr.substring(5).trim());
            String func = parts[0].trim();
            String[] args = parts.length > 1 ? Arrays.copyOfRange(parts, 1, parts.length) : new String[0];
            return resolveCallReturn(func, args);
        }
        if (containsOrAnd(expr)) return evalLogical(expr);
        if (containsComparison(expr)) return evalComparison(expr);
        if (expr.contains("+")) return resolveConcat(expr);
        return resolveToken(expr);
    }

    private boolean containsOrAnd(String expr) {
        boolean inQuote = false;
        char qch = 0;
        for (int i = 0; i < expr.length() - 4; i++) {
            char c = expr.charAt(i);
            if (inQuote) { if (c == qch) inQuote = false; continue; }
            if (c == '"' || c == '\'') { inQuote = true; qch = c; continue; }
            if (i > 0 && i < expr.length() - 4) {
                String sub = expr.substring(i);
                if (sub.startsWith(" or ") || sub.startsWith(" and ")) return true;
            }
        }
        return false;
    }

    private Object evalLogical(String expr) {
        List<String[]> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        char qch = 0;
        String lastOp = null;

        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (inQuote) { current.append(c); if (c == qch) inQuote = false; continue; }
            if (c == '"' || c == '\'') { inQuote = true; qch = c; current.append(c); continue; }

            if (i < expr.length() - 4 && expr.substring(i, i + 4).equals(" or ")) {
                parts.add(new String[]{current.toString().trim(), lastOp != null ? lastOp : "or"});
                current.setLength(0);
                lastOp = "or";
                i += 3;
                continue;
            }
            if (i < expr.length() - 5 && expr.substring(i, i + 5).equals(" and ")) {
                parts.add(new String[]{current.toString().trim(), lastOp != null ? lastOp : "and"});
                current.setLength(0);
                lastOp = "and";
                i += 4;
                continue;
            }
            current.append(c);
        }
        parts.add(new String[]{current.toString().trim(), lastOp != null ? lastOp : "or"});

        boolean result = toBool(resolveToken(parts.get(0)[0]));
        for (int i = 1; i < parts.size(); i++) {
            boolean right = toBool(resolveToken(parts.get(i)[0]));
            String op = parts.get(i)[1];
            if ("or".equals(op)) result = result || right;
            else result = result && right;
        }
        return result;
    }

    private boolean containsComparison(String expr) {
        boolean inQuote = false;
        char qch = 0;
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (inQuote) { if (c == qch) inQuote = false; continue; }
            if (c == '"' || c == '\'') { inQuote = true; qch = c; continue; }
            for (String op : new String[]{"==", "!=", ">=", "<=", ">", "<"}) {
                if (i + op.length() <= expr.length() && expr.substring(i, i + op.length()).equals(op)) {
                    return true;
                }
            }
        }
        return false;
    }

    private Object evalComparison(String expr) {
        boolean inQuote = false;
        char qch = 0;
        int depth = 0;

        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (inQuote) { if (c == qch) inQuote = false; continue; }
            if (c == '"' || c == '\'') { inQuote = true; qch = c; continue; }
            if (c == '(') depth++;
            if (c == ')') depth--;
            if (depth != 0) continue;

            for (String op : new String[]{"==", "!=", ">=", "<=", ">", "<"}) {
                if (i + op.length() > expr.length()) continue;
                if (!expr.substring(i, i + op.length()).equals(op)) continue;
                if (op.equals(">") && i + 1 < expr.length() && expr.charAt(i+1) == '=') continue;
                if (op.equals("<") && i + 1 < expr.length() && expr.charAt(i+1) == '=') continue;

                String left = expr.substring(0, i).trim();
                String right = expr.substring(i + op.length()).trim();
                Object lv = resolveToken(left);
                Object rv = resolveToken(right);
                return compare(lv, rv, op);
            }
        }
        return resolveToken(expr);
    }

    private boolean compare(Object left, Object right, String op) {
        if (left instanceof Number && right instanceof Number) {
            long l = ((Number) left).longValue();
            long r = ((Number) right).longValue();
            switch (op) {
                case "==": return l == r;
                case "!=": return l != r;
                case ">":  return l > r;
                case "<":  return l < r;
                case ">=": return l >= r;
                case "<=": return l <= r;
            }
        }
        String ls = left != null ? left.toString() : "";
        String rs = right != null ? right.toString() : "";
        int cmp = ls.compareTo(rs);
        switch (op) {
            case "==": return cmp == 0;
            case "!=": return cmp != 0;
            case ">":  return cmp > 0;
            case "<":  return cmp < 0;
            case ">=": return cmp >= 0;
            case "<=": return cmp <= 0;
        }
        return false;
    }

    private String resolveConcat(String expr) {
        String[] parts = expr.split("\\s*\\+\\s*", -1);
        if (parts.length <= 1) {
            Object val = resolveToken(parts[0]);
            return val instanceof Path ? ((Path) val).getFileName().toString() : String.valueOf(val);
        }
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            Object val = resolveToken(p.trim());
            if (val instanceof Path) sb.append(((Path) val).getFileName().toString());
            else if (val instanceof List) sb.append("[").append(((List<?>) val).size()).append(" items]");
            else sb.append(val != null ? val.toString() : p.trim());
        }
        return sb.toString();
    }

    // ── Token resolution ──

    private Object resolveToken(String token) {
        if (token == null) return null;
        token = token.trim();
        if (token.isEmpty()) return null;

        if (vars.containsKey(token)) return vars.get(token);

        Matcher attrM = ATTR_PATTERN.matcher(token);
        if (attrM.matches()) {
            String varName = attrM.group(1);
            String attr = attrM.group(2);
            Object val = vars.get(varName);
            if (val instanceof Path) return resolveFileAttribute((Path) val, attr);
            return null;
        }

        if (token.startsWith("\"") && token.endsWith("\""))
            return token.substring(1, token.length() - 1);
        if (token.startsWith("'") && token.endsWith("'"))
            return token.substring(1, token.length() - 1);

        long sizeBytes = SizeParser.toBytes(token);
        if (sizeBytes > 0 || token.matches("(?i)\\d+\\s*(B|KB|MB|GB|TB)"))
            return sizeBytes;

        if (token.matches("-?\\d+(\\.\\d+)?")) {
            try { return Integer.parseInt(token); } catch (NumberFormatException e) {
                try { return Double.parseDouble(token); } catch (NumberFormatException e2) { return token; }
            }
        }

        if (token.equals("true")) return true;
        if (token.equals("false")) return false;
        return token;
    }

    private Object resolveFileAttribute(Path file, String attr) {
        switch (attr) {
            case "ext":  return getFileExtension(file);
            case "size": return getFileSize(file);
            case "name": return getFileName(file);
            case "date": return getFileDate(file);
            default: return null;
        }
    }

    public long getFileSize(Path file) {
        try { return Files.exists(file) ? Files.size(file) : 0; } catch (IOException e) { return 0; }
    }

    public String getFileExtension(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot) : "";
    }

    public String getFileName(Path file) {
        return file.getFileName().toString();
    }

    public String getFileDate(Path file) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            return attrs.lastModifiedTime().toString();
        } catch (IOException e) { return ""; }
    }

    // ── Utility ──

    private Object resolveCallReturn(String func, String[] args) {
        switch (func) {
            case "scan": {
                if (args.length < 1) return Collections.emptyList();
                Path dir = Paths.get(unquote(args[0].trim())).toAbsolutePath();
                if (!Files.isDirectory(dir)) return Collections.emptyList();
                try (Stream<Path> s = Files.list(dir)) {
                    return s.filter(p -> !Files.isDirectory(p)).collect(Collectors.toList());
                } catch (IOException e) { return Collections.emptyList(); }
            }
            case "inicializar_iterador": {
                Object src = resolveToken(args.length > 0 ? args[0] : "");
                if (src instanceof List) return ((List<Path>) src).iterator();
                return Collections.<Path>emptyList().iterator();
            }
            case "tiene_siguiente": {
                Object src = resolveToken(args.length > 0 ? args[0] : "");
                if (src instanceof Iterator) return ((Iterator<?>) src).hasNext();
                return false;
            }
            case "siguiente": {
                Object src = resolveToken(args.length > 0 ? args[0] : "");
                if (src instanceof Iterator) { Iterator<Path> it = (Iterator<Path>) src; return it.hasNext() ? it.next() : null; }
                return null;
            }
            default: return null;
        }
    }

    private boolean toBool(Object val) {
        if (val == null) return false;
        if (val instanceof Boolean) return (Boolean) val;
        if (val instanceof Integer) return (Integer) val != 0;
        if (val instanceof Long) return (Long) val != 0;
        return Boolean.parseBoolean(val.toString());
    }

    private long toLong(Object val) {
        if (val == null) return 0;
        if (val instanceof Number) return ((Number) val).longValue();
        if (val instanceof Path) return getFileSize((Path) val);
        if (val instanceof Boolean) return (Boolean) val ? 1 : 0;
        try { return Long.parseLong(val.toString()); } catch (NumberFormatException e) {
            try { return (long) Double.parseDouble(val.toString()); } catch (NumberFormatException e2) { return 0; }
        }
    }

    private Path toPath(String arg) {
        String raw = arg.trim();
        Object val = resolveToken(raw);
        if (val instanceof Path) return (Path) val;
        if (val != null) return Paths.get(val.toString()).toAbsolutePath();
        return Paths.get(unquote(raw)).toAbsolutePath();
    }

    private String unquote(String s) {
        if (s == null) return "";
        if (s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
        if (s.startsWith("'") && s.endsWith("'")) return s.substring(1, s.length() - 1);
        return s;
    }

    private String[] splitArgs(String callBody) {
        List<String> args = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        boolean inQuote = false;
        char qch = 0;
        for (int i = 0; i < callBody.length(); i++) {
            char c = callBody.charAt(i);
            if (inQuote) { current.append(c); if (c == qch) inQuote = false; continue; }
            if (c == '"' || c == '\'') { inQuote = true; qch = c; current.append(c); }
            else if (c == '(') { depth++; current.append(c); }
            else if (c == ')') { depth--; current.append(c); }
            else if (c == ',' && depth == 0) { args.add(current.toString().trim()); current.setLength(0); }
            else current.append(c);
        }
        if (current.length() > 0) args.add(current.toString().trim());
        return args.toArray(new String[0]);
    }
}
