package uz.paradoks.gram;

import org.telegram.messenger.ApplicationLoader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Records real download events (no guessing): part results, server errors with their code and text, session
 * timeouts and session changes of the download balancer. Notable events are also appended to
 * files/paradoks_dl.log, so a report sent after a crash still has them. The verdict used by the error report is
 * computed ONLY from the recorded events.
 */
public final class ParadoksDlLog {

    private static final int MAX_EVENTS = 4000;
    private static final long KEEP_MS = 30L * 60 * 1000;
    private static final int SLOW_MS = 3000;
    private static final long LOG_EVERY_MS = 2000;
    private static final long FILE_MAX_BYTES = 256 * 1024;
    private static final long FILE_KEEP_BYTES = 96 * 1024;
    private static final int TAIL_BYTES = 60000;
    private static final int TOP_ERRORS = 5;

    private static final int OK = 0;
    private static final int SLOW = 1;
    private static final int ERROR = 2;
    private static final int TIMEOUT = 3;
    private static final int ADDED = 4;
    private static final int REMOVED = 5;
    private static final int FILE_FAILED = 6;

    private static final class Event {
        long at;
        int type;
        int dc;
        int value; // OK/SLOW: duration ms. ERROR: wait seconds or 0. Others: a count or a code.
        String key; // ERROR: "<code> <TYPE without number>". FILE_FAILED: "fayl <reason>".
    }

    private static final ArrayDeque<Event> events = new ArrayDeque<>();
    private static final HashMap<String, Long> lastLogged = new HashMap<>();
    private static final HashMap<String, Integer> skipped = new HashMap<>();
    private static final Object fileLock = new Object();

    private ParadoksDlLog() {
    }

    // ----- recording -----

    /** A part request finished fine. */
    public static void ok(int dc, long durationMs, int chunk, int inFlight) {
        boolean slow = durationMs >= SLOW_MS;
        push(slow ? SLOW : OK, dc, (int) Math.min(durationMs, Integer.MAX_VALUE), null);
        if (slow) {
            int s = throttle("slow");
            if (s >= 0) {
                write("sekin: dc=" + dc + " " + durationMs + " ms, bo'lak=" + chunk + ", havodagi so'rov=" + inFlight + skippedText(s));
            }
        }
    }

    /** The server (or the transport) answered a part request with an error. */
    public static void error(int dc, int code, String text) {
        String type = text == null ? "" : text;
        String key = code + " " + (type.isEmpty() ? "?" : type.replaceAll("_\\d+$", ""));
        push(ERROR, dc, waitSeconds(type), key);
        int s = throttle(key);
        if (s >= 0) {
            write("XATO: dc=" + dc + " kod=" + code + " tur=" + type + skippedText(s));
        }
    }

    /** A whole file failed to download. */
    public static void fileFailed(int dc, int reason) {
        String key = "fayl " + reason;
        push(FILE_FAILED, dc, reason, key);
        int s = throttle(key);
        if (s >= 0) {
            write("fayl yuklanmadi: dc=" + dc + " sabab kodi=" + reason + skippedText(s));
        }
    }

    /** The balancer decided that a session of this datacenter is too slow. */
    public static void sessionTimeout(int dc, int sessionsNow) {
        push(TIMEOUT, dc, sessionsNow, null);
        int s = throttle("timeout");
        if (s >= 0) {
            write("timeout: dc=" + dc + ", hozir sessiyalar=" + sessionsNow + skippedText(s));
        }
    }

    public static void sessionAdded(int dc, int sessionsNow) {
        push(ADDED, dc, sessionsNow, null);
        write("sessiya qo'shildi: dc=" + dc + ", hozir=" + sessionsNow);
    }

    public static void sessionRemoved(int dc, int sessionsNow) {
        push(REMOVED, dc, sessionsNow, null);
        write("sessiya olib tashlandi: dc=" + dc + ", hozir=" + sessionsNow);
    }

    // ----- reading -----

    /** Plain-language conclusion computed only from recorded events (this app run). */
    public static String verdict(int windowSeconds) {
        long from = System.currentTimeMillis() - windowSeconds * 1000L;
        int okCount = 0;
        int slowCount = 0;
        int timeoutCount = 0;
        int addedCount = 0;
        int removedCount = 0;
        int errorCount = 0;
        int floodCount = 0;
        int floodMaxWait = 0;
        int fileFailCount = 0;
        long sumMs = 0;
        int maxMs = 0;
        HashMap<String, Integer> byKey = new HashMap<>();
        synchronized (events) {
            for (Event e : events) {
                if (e.at < from) {
                    continue;
                }
                switch (e.type) {
                    case OK:
                    case SLOW:
                        okCount++;
                        sumMs += e.value;
                        maxMs = Math.max(maxMs, e.value);
                        if (e.type == SLOW) {
                            slowCount++;
                        }
                        break;
                    case ERROR:
                        errorCount++;
                        Integer n = byKey.get(e.key);
                        byKey.put(e.key, n == null ? 1 : n + 1);
                        if (e.key.contains("FLOOD")) {
                            floodCount++;
                            floodMaxWait = Math.max(floodMaxWait, e.value);
                        }
                        break;
                    case FILE_FAILED:
                        fileFailCount++;
                        break;
                    case TIMEOUT:
                        timeoutCount++;
                        break;
                    case ADDED:
                        addedCount++;
                        break;
                    case REMOVED:
                        removedCount++;
                        break;
                    default:
                        break;
                }
            }
        }
        int minutes = Math.max(1, windowSeconds / 60);
        if (okCount == 0 && errorCount == 0 && timeoutCount == 0 && fileFailCount == 0) {
            return "- Yuklash o'lchovi (so'nggi " + minutes + " daqiqa): yuklash hodisasi qayd etilmagan, ya'ni bu hisobot yuklash tufayli emas";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("- Yuklash o'lchovi (so'nggi ").append(minutes).append(" daqiqa):\n");
        sb.append("- muvaffaqiyatli bo'laklar: ").append(okCount)
                .append(" (o'rtacha ").append(okCount > 0 ? (int) (sumMs / okCount) : 0)
                .append(" ms, eng sekin ").append(maxMs)
                .append(" ms, 3 s dan sekin: ").append(slowCount).append(")\n");
        String topError = "";
        if (errorCount > 0) {
            ArrayList<Map.Entry<String, Integer>> sorted = new ArrayList<>(byKey.entrySet());
            Collections.sort(sorted, (a, b) -> b.getValue() - a.getValue());
            topError = sorted.get(0).getKey();
            StringBuilder parts = new StringBuilder();
            for (int i = 0; i < sorted.size() && i < TOP_ERRORS; i++) {
                if (i > 0) {
                    parts.append(", ");
                }
                parts.append(sorted.get(i).getKey()).append(" x").append(sorted.get(i).getValue());
            }
            sb.append("- server xatolari: ").append(errorCount).append(" ta (").append(parts).append(")\n");
        } else {
            sb.append("- server xatolari: yo'q\n");
        }
        sb.append("- sessiya timeoutlari: ").append(timeoutCount)
                .append(", qo'shilgan sessiyalar: ").append(addedCount)
                .append(", olib tashlangan: ").append(removedCount)
                .append(", butunlay yuklanmagan fayllar: ").append(fileFailCount).append('\n');

        String conclusion;
        if (floodCount > 0) {
            conclusion = "server so'rovlarni cheklayapti (FLOOD) " + floodCount + " marta, eng uzoq kutish " + floodMaxWait
                    + " s: bir vaqtdagi so'rovlar ko'p";
        } else if (errorCount > 0) {
            conclusion = "server xato qaytarayapti, eng ko'pi: " + topError;
        } else if (timeoutCount >= 3 || (okCount > 0 && slowCount * 3 >= okCount)) {
            conclusion = "server xato bermayapti, lekin javoblar sekin yoki timeoutga tushyapti: tarmoq sekin yoki navbatda juda ko'p so'rov turibdi";
        } else if (fileFailCount > 0) {
            conclusion = "server xatosi qayd etilmagan, lekin " + fileFailCount + " ta fayl yuklanmadi (sabab kodlari logda)";
        } else {
            conclusion = "yuklash sog'lom: xato ham, timeout ham qayd etilmagan";
        }
        sb.append("Xulosa: ").append(conclusion);
        return sb.toString();
    }

    /** Last notable events (survives a crash), for the report. */
    public static String tail() {
        synchronized (fileLock) {
            try {
                File f = file();
                if (f == null || !f.exists() || f.length() == 0) {
                    return "(yuklash hodisalari yo'q)";
                }
                try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                    long length = raf.length();
                    long start = Math.max(0, length - TAIL_BYTES);
                    raf.seek(start);
                    byte[] data = new byte[(int) (length - start)];
                    raf.readFully(data);
                    return new String(data, StandardCharsets.UTF_8);
                }
            } catch (Throwable t) {
                return "(log o'qilmadi: " + t.getClass().getSimpleName() + ")";
            }
        }
    }

    // ----- internals -----

    private static void push(int type, int dc, int value, String key) {
        long now = System.currentTimeMillis();
        Event e = new Event();
        e.at = now;
        e.type = type;
        e.dc = dc;
        e.value = value;
        e.key = key;
        synchronized (events) {
            events.addLast(e);
            while (events.size() > MAX_EVENTS || (!events.isEmpty() && events.peekFirst().at < now - KEEP_MS)) {
                events.pollFirst();
            }
        }
    }

    /** -1 when the line for this key must be skipped now, else how many equal lines were skipped before it. */
    private static int throttle(String key) {
        long now = System.currentTimeMillis();
        synchronized (events) {
            Long last = lastLogged.get(key);
            if (last == null || now - last >= LOG_EVERY_MS) {
                Integer s = skipped.remove(key);
                lastLogged.put(key, now);
                return s == null ? 0 : s;
            }
            Integer s = skipped.get(key);
            skipped.put(key, s == null ? 1 : s + 1);
            return -1;
        }
    }

    private static String skippedText(int skippedCount) {
        return skippedCount > 0 ? " (+" + skippedCount + " xuddi shunday)" : "";
    }

    private static int waitSeconds(String type) {
        int underscore = type.lastIndexOf('_');
        if (underscore < 0 || underscore == type.length() - 1) {
            return 0;
        }
        try {
            return Integer.parseInt(type.substring(underscore + 1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static File file() {
        try {
            return new File(ApplicationLoader.applicationContext.getFilesDir(), "paradoks_dl.log");
        } catch (Throwable t) {
            return null;
        }
    }

    private static void write(String text) {
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " DL " + text + "\n";
        synchronized (fileLock) {
            try {
                File f = file();
                if (f == null) {
                    return;
                }
                if (f.length() > FILE_MAX_BYTES) {
                    trim(f);
                }
                try (FileOutputStream out = new FileOutputStream(f, true)) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignore) {
            }
        }
    }

    /** Keeps only the newest part of the file, starting at a line boundary. */
    private static void trim(File f) throws Exception {
        byte[] keep;
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long length = raf.length();
            long start = Math.max(0, length - FILE_KEEP_BYTES);
            raf.seek(start);
            byte[] data = new byte[(int) (length - start)];
            raf.readFully(data);
            int skip = 0;
            if (start > 0) {
                while (skip < data.length && data[skip] != '\n') {
                    skip++;
                }
                skip = Math.min(skip + 1, data.length);
            }
            keep = new byte[data.length - skip];
            System.arraycopy(data, skip, keep, 0, keep.length);
        }
        try (FileOutputStream out = new FileOutputStream(f, false)) {
            out.write(keep);
        }
    }
}
