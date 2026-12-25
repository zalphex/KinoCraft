package ru.kinocraft;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** One server-thread playback clock. All times, including player positions, are in ms. */
public final class WatchRoom {
    private static final long TIMEOUT = 30_000;
    private static final long REPORT_GAP = 3_000;
    private static final long STALL = 1_500;
    private static final long SYNC_TOLERANCE = 1_500;
    private static final long MAX_REWIND = 5_000;
    private static final long MAX_POSITION = Integer.MAX_VALUE * 1000L;

    private static final class Viewer {
        long lastSeen, lastMotion, filmPosition;
        boolean playing;

        Viewer(long now, long position) {
            lastSeen = lastMotion = now;
            filmPosition = position;
        }
    }

    private enum Hold { AUTOMATIC, MANUAL_AD }

    private final Map<UUID, Viewer> viewers = new HashMap<>();
    private final LinkedHashMap<UUID, Hold> holds = new LinkedHashMap<>();
    private long anchorTime, anchorPosition, waitStart;
    private boolean paused;

    public WatchRoom(long now) {
        anchorTime = now;
    }

    public long position(long now) {
        if (paused || waiting()) return anchorPosition;
        return Math.min(MAX_POSITION, anchorPosition + Math.clamp(now - anchorTime, 0, MAX_POSITION));
    }

    public boolean paused() { return paused; }
    public boolean waiting() { return !holds.isEmpty(); }
    public UUID waitingFor() { return waiting() ? holds.firstEntry().getKey() : null; }
    public long waitLeft(long now) {
        return waiting() ? Math.clamp(TIMEOUT - (now - waitStart), 0, TIMEOUT) : 0;
    }

    public void command(UUID who, String action, long value, long now) {
        expire(now);
        switch (action) {
            case "pause" -> {
                anchorPosition = position(now);
                paused = true;
            }
            case "play" -> {
                if (paused) {
                    paused = false;
                    resume(now);
                }
            }
            case "seek" -> {
                anchorPosition = Math.clamp(value, 0, MAX_POSITION);
                anchorTime = now;
                viewers.clear(); // In-flight reports for the old position cannot start a new wait.
            }
            case "ad" -> hold(who, value, Hold.MANUAL_AD, now);
            case "ready" -> release(who, now);
            case "skipwait" -> {
                if (waiting()) {
                    holds.clear();
                    resume(now);
                }
            }
        }
    }

    public void report(UUID who, String status, long position, long now) {
        expire(now);
        Viewer viewer = viewers.get(who);
        switch (status) {
            case "ad", "loading", "buffer", "error" -> {
                // A failed startup or an ad before joining must not stop another player's film.
                if (viewer != null && viewer.playing && !paused)
                    hold(who, viewer.filmPosition, Hold.AUTOMATIC, now);
                viewers.remove(who);
            }
            case "ok" -> {
                if (holds.get(who) == Hold.AUTOMATIC) release(who, now);
                if (paused || waiting()) return;

                if (position < 0 || position > MAX_POSITION) return;
                boolean close = Math.abs(position - position(now)) <= SYNC_TOLERANCE;
                if (viewer == null) {
                    if (close) viewers.put(who, new Viewer(now, position));
                    return;
                }
                viewer.lastSeen = now;
                if (Math.abs(position - viewer.filmPosition) < 80) {
                    if (viewer.playing && now - viewer.lastMotion >= STALL)
                        hold(who, viewer.filmPosition, Hold.AUTOMATIC, now);
                    return;
                }
                if (!close) {
                    viewers.remove(who);
                    return;
                }
                // Require progress before a newcomer or previously skipped viewer can block.
                viewer.playing = position > viewer.filmPosition;
                viewer.filmPosition = position;
                viewer.lastMotion = now;
            }
        }
    }

    public void remove(UUID who, long now) {
        expire(now);
        viewers.remove(who);
        release(who, now);
    }

    public void tick(long now) {
        expire(now);
        if (waiting() || paused) return;
        var it = viewers.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            Viewer viewer = entry.getValue();
            if (now - viewer.lastSeen < REPORT_GAP) continue;
            if (viewer.playing) hold(entry.getKey(), viewer.filmPosition, Hold.AUTOMATIC, now);
            it.remove();
        }
    }

    private void hold(UUID who, long lastGood, Hold reason, long now) {
        if (!waiting()) {
            long current = position(now);
            if (!paused && lastGood >= 0 && lastGood <= current && current - lastGood <= MAX_REWIND)
                current = lastGood;
            anchorPosition = current;
            waitStart = now; // More reports or another ad do not extend the group deadline.
        }
        if (reason == Hold.MANUAL_AD) holds.put(who, reason);
        else holds.putIfAbsent(who, reason);
    }

    private void release(UUID who, long now) {
        if (holds.remove(who) != null && !waiting()) resume(now);
    }

    private void expire(long now) {
        if (waiting() && waitLeft(now) == 0) {
            holds.clear();
            resume(waitStart + TIMEOUT);
        }
    }

    private void resume(long now) {
        anchorTime = now;
        viewers.clear(); // Reconfirm playback. Old or repeated failures must not retrigger.
    }
}
