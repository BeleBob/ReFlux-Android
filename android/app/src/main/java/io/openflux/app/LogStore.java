package io.openflux.app;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

// The event log kept on the phone. The log screen, the connection services
// and the send-to-the-node path share one in-memory buffer, and that buffer
// used to die with the process: a frozen app, or one the system killed while
// the phone sat in a pocket, took with it exactly the lines that explain what
// went wrong - and by the time the person comes home and taps "send", there is
// nothing left to send.
//
// Every line is appended to a file as it comes and flushed at once, so the
// kernel holds it even if the process is killed a moment later. The files
// rotate at a fixed size, and the tail is read back into the buffer at the
// next start.
final class LogStore {
    private static final String DIR = "logs";
    private static final String CURRENT = "reflux.log";
    private static final String PREVIOUS = "reflux.log.1";
    // A day or so of ordinary lines, minutes of the verbose log; small enough
    // to read back fast and to send.
    private static final long MAX_BYTES = 512 * 1024;
    private static final int RESTORE_LINES = 1500;
    private static final String STAMP = "yyyy-MM-dd HH:mm:ss";

    private static File dir;
    private static FileOutputStream out;
    private static long written;
    private static boolean restored;
    private static final SimpleDateFormat STAMP_FORMAT = new SimpleDateFormat(STAMP, Locale.US);

    private LogStore() {
    }

    // Opens the log file and puts the tail of the previous run back into the
    // buffer. Called once per process, from the screen's start and from every
    // connection service (whichever comes first).
    static void init(Context context) {
        List<String> lines;
        synchronized (LogStore.class) {
            if (restored) return;
            restored = true;
            dir = new File(context.getFilesDir(), DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                dir = null;
                return;
            }
            File current = new File(dir, CURRENT);
            if (current.length() >= MAX_BYTES) rotate();
            open(current);
            written = current.length();
            lines = readTail();
        }
        // Outside the lock: LogBuffer.add is synchronized too, and its own
        // write path takes this lock - the other order would deadlock.
        // A local formatter: the shared one is only used under the lock.
        SimpleDateFormat parse = new SimpleDateFormat(STAMP, Locale.US);
        long newest = 0;
        for (String line : lines) {
            long at = System.currentTimeMillis();
            String text = line;
            int cut = line.indexOf("  ");
            if (cut > 0) {
                try {
                    at = parse.parse(line.substring(0, cut)).getTime();
                    text = line.substring(cut + 2);
                } catch (ParseException ignored) {
                    // Not one of ours: keep the whole line, stamped now.
                }
            }
            if (at > newest) newest = at;
            LogBuffer.restore(at, text);
        }
        if (!lines.isEmpty()) {
            LogBuffer.restore(newest + 1, "[ANDROID] " + context.getString(R.string.log_restored, lines.size()));
        }
    }

    // Adds a line to the file. Called from LogBuffer for every line it keeps,
    // so the two always hold the same text.
    static void append(long at, String text) {
        synchronized (LogStore.class) {
            if (out == null) return;
            String line = STAMP_FORMAT.format(new Date(at)) + "  " + text + "\n";
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            try {
                out.write(bytes);
                // The kernel keeps a flushed write even when the process dies
                // right after it: that is what makes the log survive a freeze.
                out.flush();
                written += bytes.length;
            } catch (IOException e) {
                return;
            }
            if (written >= MAX_BYTES) rotate();
        }
    }

    // The person asked for a clean log: the files go with the buffer.
    static void clear() {
        synchronized (LogStore.class) {
            close();
            if (dir != null) {
                //noinspection ResultOfMethodCallIgnored
                new File(dir, CURRENT).delete();
                //noinspection ResultOfMethodCallIgnored
                new File(dir, PREVIOUS).delete();
                open(new File(dir, CURRENT));
            }
            written = 0;
        }
    }

    private static void open(File file) {
        try {
            out = new FileOutputStream(file, true);
        } catch (IOException e) {
            out = null;
        }
    }

    private static void close() {
        if (out == null) return;
        try {
            out.close();
        } catch (IOException ignored) {
            // Nothing to do: the next open replaces it.
        }
        out = null;
    }

    // Keeps two files: the current one and the run before it.
    private static void rotate() {
        close();
        File current = new File(dir, CURRENT);
        File previous = new File(dir, PREVIOUS);
        //noinspection ResultOfMethodCallIgnored
        previous.delete();
        //noinspection ResultOfMethodCallIgnored
        current.renameTo(previous);
        open(current);
        written = 0;
    }

    // The last RESTORE_LINES lines of the run before and of this one, oldest
    // first.
    private static List<String> readTail() {
        ArrayDeque<String> ring = new ArrayDeque<>(RESTORE_LINES);
        readInto(new File(dir, PREVIOUS), ring);
        readInto(new File(dir, CURRENT), ring);
        return new ArrayList<>(ring);
    }

    private static void readInto(File file, ArrayDeque<String> ring) {
        if (!file.isFile()) return;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                ring.addLast(line);
                if (ring.size() > RESTORE_LINES) ring.removeFirst();
            }
        } catch (IOException ignored) {
            // A half-written file still yields what it has: the reader just
            // stops there.
        }
    }
}
