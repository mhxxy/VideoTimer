package cn.orca.vtimer;

/** An in-memory boundary detector for the selected player's session only. */
final class EpisodeCounter {
    private String id = "", title = "";
    private boolean playingSeen, counted, endReported;

    /** Returns true once per observed boundary. A pause alone is not an end. */
    boolean observe(String nextId, String nextTitle, boolean playing, boolean stopped,
                    long durationMs, long positionMs) {
        boolean idsComparable = !id.isEmpty() && !nextId.isEmpty();
        boolean changed = idsComparable ? !id.equals(nextId)
                : !title.isEmpty() && !nextTitle.isEmpty() && !title.equals(nextTitle);
        if (playing) {
            boolean complete = playingSeen && changed && !counted;
            if (changed || (endReported && positionMs >= 0 && positionMs < 1000)) {
                id = title = "";
                counted = endReported = false;
            }
            // Some apps first report the title and add an ID later.
            if (!nextId.isEmpty()) id = nextId;
            if (!nextTitle.isEmpty()) title = nextTitle;
            playingSeen = true;
            return complete;
        }
        if (!playingSeen || changed || !stopped || durationMs < 1000 || positionMs < 0) return false;
        // Only use a reported position at the actual end. Never extrapolate a
        // timer from a stale seek position, which would include buffering time.
        long tolerance = Math.min(300, durationMs / 50);
        if (positionMs < durationMs - tolerance || positionMs > durationMs + 1000) return false;
        boolean complete = !counted;
        counted = endReported = true;
        return complete;
    }

    boolean manual() {
        if (endReported) return false;
        // If an app exposes no track information, the user's tap is the only
        // available signal. Allow further taps but suppress the next auto-count.
        if (playingSeen) counted = true;
        return true;
    }
}
