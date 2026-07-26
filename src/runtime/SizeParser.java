package runtime;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SizeParser {
    private static final Pattern SIZE_PATTERN = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)\\s*(B|KB|MB|GB|TB)?\\s*$", Pattern.CASE_INSENSITIVE);

    public static long toBytes(String sizeStr) {
        if (sizeStr == null || sizeStr.trim().isEmpty()) return -1;
        Matcher m = SIZE_PATTERN.matcher(sizeStr);
        if (!m.matches()) return -1;
        double value = Double.parseDouble(m.group(1));
        String unit = m.group(2);
        if (unit == null) return (long) value;
        switch (unit.toUpperCase()) {
            case "KB": return (long) (value * 1024);
            case "MB": return (long) (value * 1024 * 1024);
            case "GB": return (long) (value * 1024 * 1024 * 1024);
            case "TB": return (long) (value * 1024L * 1024 * 1024 * 1024);
            default: return (long) value;
        }
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
