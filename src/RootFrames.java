package cn.keyra.community;

/** Strict, bounded protocol reader; unrelated app_process/SDK stdout is ignored. */
final class RootFrames {
    private final String prefix;
    private long sequence, sampleElapsed = -1, heartbeatElapsed = -1, callbacks;
    RootFrames(String token) {
        if (!token.matches("[0-9a-f]{32}")) throw new IllegalArgumentException();
        prefix = "HP1 " + token + " ";
    }
    static final class Frame {
        final String kind, status;
        final long count;
        final int level;
        final long captured;
        Frame(String kind, String status, long count, int level) {
            this(kind,status,count,level,-1);
        }
        Frame(String kind,String status,long count,int level,long captured) {
            this.captured=captured;
            this.kind = kind; this.status = status; this.count = count; this.level = level;
        }
    }
    Frame parse(String line) {
        if (line == null || !line.startsWith(prefix)) return null;
        if (line.length() > 256) return invalid();
        String[] parts = line.substring(prefix.length()).split(" ", -1);
        try {
            if (parts.length == 2 && "STATUS".equals(parts[0])
                    && parts[1].matches("opening|registered|sdk_unavailable|initial_read_denied|subscription_denied|failed|stopped|expired")) {
                return new Frame("STATUS", parts[1], 0, -1);
            }
            if (parts.length == 5 && "SAMPLE".equals(parts[0])) {
                long next = number(parts[1]), wall = number(parts[2]), elapsed = number(parts[3]);
                int level = "0".equals(parts[4]) ? 0 : "1".equals(parts[4]) ? 1 : -1;
                if (next != sequence + 1 || wall <= 0 || elapsed < sampleElapsed || level < 0) return invalid();
                sequence = next; sampleElapsed = elapsed;
                return new Frame("SAMPLE", "", next, level, elapsed);
            }
            if (parts.length == 3 && "HEARTBEAT".equals(parts[0])) {
                long elapsed = number(parts[1]), count = number(parts[2]);
                if (elapsed < heartbeatElapsed || count < callbacks) return invalid();
                heartbeatElapsed = elapsed; callbacks = count;
                return new Frame("HEARTBEAT", "", count, -1);
            }
        } catch (NumberFormatException invalid) { /* Discard malformed values. */ }
        return invalid();
    }
    private static Frame invalid() { return new Frame("ERROR", "protocol_error", 0, -1); }
    private static long number(String value) {
        if (!value.matches("[0-9]{1,19}")) throw new NumberFormatException();
        return Long.parseLong(value);
    }
}
