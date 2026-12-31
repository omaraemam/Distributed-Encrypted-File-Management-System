public enum SchedulingMode {
    FCFS, SJN, PRIORITY;

    public static SchedulingMode fromEnv(String v) {
        if (v == null) return FCFS;
        v = v.trim().toUpperCase();
        try {
            return SchedulingMode.valueOf(v);
        } catch (Exception e) {
            return FCFS;
        }
    }
}