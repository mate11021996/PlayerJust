package com.brouken.player;

import java.io.BufferedWriter;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Session-scoped disk cache for completed 60-second catch-up HLS transport-stream
 * segments. The cache is deliberately isolated from live, VOD and 10-second HLS.
 */
final class Catchup60sDiskCache {
    static final long MAX_TOTAL_BYTES = 96L * 1024L * 1024L;
    static final long MAX_SEGMENT_BYTES = 24L * 1024L * 1024L;
    static final int MAX_ENTRIES = 6;
    private static final int TS_PACKET_SIZE = 188;
    private static final int MAX_INDEX_ENTRIES = 256;

    static final class Keyframe {
        final long offset;
        final long timeMs;

        Keyframe(long offset, long timeMs) {
            this.offset = offset;
            this.timeMs = timeMs;
        }
    }

    static final class CacheEntry {
        final File file;
        final long length;
        final String codec;
        final List<Keyframe> keyframes;

        CacheEntry(File file, long length, String codec, List<Keyframe> keyframes) {
            this.file = file;
            this.length = length;
            this.codec = codec;
            this.keyframes = keyframes;
        }

        boolean hasKeyframeIndex() {
            return keyframes != null && keyframes.size() >= 2
                    && ("H264".equals(codec) || "HEVC".equals(codec));
        }

        boolean hasIndependentStartKeyframe() {
            if (keyframes == null || keyframes.isEmpty()
                    || (!"H264".equals(codec) && !"HEVC".equals(codec))) {
                return false;
            }
            Keyframe first = keyframes.get(0);
            // Require a random-access picture near the beginning of the segment.
            return first.timeMs <= 1_000L && first.offset <= 2L * 1024L * 1024L;
        }

        long getProbeOffset() {
            if (!hasKeyframeIndex()) return -1L;
            Keyframe keyframe = keyframes.get(keyframes.size() / 2);
            return keyframe.offset;
        }

        Keyframe findPreviousKeyframe(long targetTimeMs) {
            if (!hasKeyframeIndex() || targetTimeMs < 0L) return null;
            Keyframe previous = null;
            for (Keyframe keyframe : keyframes) {
                if (keyframe.timeMs > targetTimeMs) break;
                previous = keyframe;
            }
            if (previous == null || targetTimeMs - previous.timeMs > 15_000L
                    || previous.offset < 2L * TS_PACKET_SIZE
                    || previous.offset >= length - TS_PACKET_SIZE
                    || previous.offset % TS_PACKET_SIZE != 0L) {
                return null;
            }
            return previous;
        }

        /**
         * Returns the PAT and PMT transport packets needed to initialize a TS
         * extractor before it receives data beginning at an indexed video keyframe.
         * If either table cannot be verified, the caller must use the full segment.
         */
        byte[] buildRangePrefix() {
            byte[] patPacket = null;
            byte[] pmtPacket = null;
            int pmtPid = -1;
            byte[] packet = new byte[TS_PACKET_SIZE];
            try (DataInputStream input = new DataInputStream(new BufferedInputStream(
                    new FileInputStream(file), 16 * 1024))) {
                long offset = 0L;
                while (offset + TS_PACKET_SIZE <= length
                        && (patPacket == null || pmtPacket == null)) {
                    input.readFully(packet);
                    offset += TS_PACKET_SIZE;
                    if ((packet[0] & 0xff) != 0x47) continue;
                    int pid = ((packet[1] & 0x1f) << 8) | (packet[2] & 0xff);
                    boolean payloadStart = (packet[1] & 0x40) != 0;
                    int adaptationControl = (packet[3] >> 4) & 0x03;
                    if (!payloadStart || adaptationControl == 0 || adaptationControl == 2) {
                        continue;
                    }
                    int payloadOffset = 4;
                    if (adaptationControl == 3) {
                        int adaptationLength = packet[4] & 0xff;
                        payloadOffset = 5 + adaptationLength;
                    }
                    if (payloadOffset >= TS_PACKET_SIZE) continue;
                    if (pid == 0 && pmtPid < 0) {
                        int parsedPmtPid = parsePatPmtPid(packet, payloadOffset);
                        if (parsedPmtPid >= 0) {
                            patPacket = packet.clone();
                            pmtPid = parsedPmtPid;
                        }
                    } else if (pid == pmtPid && pmtPid >= 0) {
                        int[] parsedVideo = parsePmtVideoStream(packet, payloadOffset);
                        if (parsedVideo != null) pmtPacket = packet.clone();
                    }
                }
            } catch (IOException ignored) {
                return null;
            }
            if (patPacket == null || pmtPacket == null) return null;
            byte[] prefix = new byte[TS_PACKET_SIZE * 2];
            System.arraycopy(patPacket, 0, prefix, 0, TS_PACKET_SIZE);
            System.arraycopy(pmtPacket, 0, prefix, TS_PACKET_SIZE, TS_PACKET_SIZE);
            return prefix;
        }
    }

    static final class Capture {
        final String key;
        final File tempFile;
        final FileOutputStream output;
        long bytes;
        boolean closed;

        Capture(String key, File tempFile, FileOutputStream output) {
            this.key = key;
            this.tempFile = tempFile;
            this.output = output;
        }
    }

    private static final class IndexResult {
        final String codec;
        final List<Keyframe> keyframes;

        IndexResult(String codec, List<Keyframe> keyframes) {
            this.codec = codec;
            this.keyframes = keyframes;
        }
    }

    private final File sessionDirectory;
    private final LinkedHashMap<String, CacheEntry> entries =
            new LinkedHashMap<>(16, 0.75f, true);
    private long totalBytes;

    Catchup60sDiskCache(File cacheDirectory) throws IOException {
        File root = new File(cacheDirectory, "catchup-60s");
        if (!root.exists() && !root.mkdirs()) {
            throw new IOException("Cannot create 60-second HLS cache directory");
        }
        pruneOldSessions(root);
        String session = "session-" + System.currentTimeMillis()
                + "-" + Integer.toHexString(System.identityHashCode(this));
        sessionDirectory = new File(root, session);
        if (!sessionDirectory.mkdirs()) {
            throw new IOException("Cannot create 60-second HLS cache session");
        }
    }

    private static void pruneOldSessions(File root) {
        File[] children = root.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory() && child.getName().startsWith("session-")) {
                deleteRecursively(child);
            }
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        // Cache cleanup is best effort; a later session will try again.
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    synchronized Capture beginCapture(String key) throws IOException {
        if (key == null || key.isEmpty() || entries.containsKey(key)) return null;
        File temp = new File(sessionDirectory, hash(key) + ".part");
        if (temp.exists()) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
        }
        return new Capture(key, temp, new FileOutputStream(temp));
    }

    synchronized boolean write(Capture capture, byte[] bytes, int offset, int length) {
        if (capture == null || capture.closed || length <= 0) return capture != null;
        if (capture.bytes + length > MAX_SEGMENT_BYTES) {
            abort(capture);
            return false;
        }
        try {
            capture.output.write(bytes, offset, length);
            capture.bytes += length;
            return true;
        } catch (IOException error) {
            abort(capture);
            HlsDiagnostics.log("CATCHUP_60S_DISK_CACHE_WRITE_ERROR "
                    + error.getClass().getSimpleName());
            return false;
        }
    }

    synchronized CacheEntry finish(Capture capture) throws IOException {
        if (capture == null || capture.closed) return null;
        capture.closed = true;
        capture.output.flush();
        capture.output.close();
        if (capture.bytes <= 0L || capture.bytes > MAX_SEGMENT_BYTES
                || capture.tempFile.length() != capture.bytes) {
            //noinspection ResultOfMethodCallIgnored
            capture.tempFile.delete();
            return null;
        }

        File destination = new File(sessionDirectory, hash(capture.key) + ".ts");
        CacheEntry previous = entries.remove(capture.key);
        if (previous != null) {
            totalBytes -= previous.length;
            //noinspection ResultOfMethodCallIgnored
            previous.file.delete();
            new File(previous.file.getPath() + ".idx").delete();
        }
        evictFor(capture.bytes);
        if (!capture.tempFile.renameTo(destination)) {
            copyFile(capture.tempFile, destination);
            //noinspection ResultOfMethodCallIgnored
            capture.tempFile.delete();
        }

        IndexResult index = indexTransportStream(destination);
        CacheEntry entry = new CacheEntry(destination, destination.length(),
                index.codec, index.keyframes);
        entries.put(capture.key, entry);
        totalBytes += entry.length;
        writeIndexFile(destination, index);
        return entry;
    }

    synchronized void abort(Capture capture) {
        if (capture == null || capture.closed) return;
        capture.closed = true;
        try {
            capture.output.close();
        } catch (IOException ignored) {
        }
        //noinspection ResultOfMethodCallIgnored
        capture.tempFile.delete();
    }

    synchronized void clear() {
        for (CacheEntry entry : entries.values()) {
            //noinspection ResultOfMethodCallIgnored
            entry.file.delete();
            //noinspection ResultOfMethodCallIgnored
            new File(entry.file.getPath() + ".idx").delete();
        }
        entries.clear();
        totalBytes = 0L;
        deleteRecursively(sessionDirectory);
    }

    synchronized CacheEntry get(String key) {
        if (key == null) return null;
        CacheEntry entry = entries.get(key);
        if (entry == null) return null;
        if (!entry.file.isFile() || entry.file.length() != entry.length) {
            entries.remove(key);
            totalBytes = Math.max(0L, totalBytes - entry.length);
            return null;
        }
        return entry;
    }

    private void evictFor(long incomingBytes) {
        java.util.Iterator<Map.Entry<String, CacheEntry>> iterator =
                entries.entrySet().iterator();
        while ((entries.size() >= MAX_ENTRIES || totalBytes + incomingBytes > MAX_TOTAL_BYTES)
                && iterator.hasNext()) {
            CacheEntry oldest = iterator.next().getValue();
            iterator.remove();
            totalBytes = Math.max(0L, totalBytes - oldest.length);
            //noinspection ResultOfMethodCallIgnored
            oldest.file.delete();
            //noinspection ResultOfMethodCallIgnored
            new File(oldest.file.getPath() + ".idx").delete();
            HlsDiagnostics.log("CATCHUP_60S_DISK_CACHE_EVICTED bytes="
                    + oldest.length + " entries=" + entries.size());
        }
    }

    private static void copyFile(File source, File destination) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        try (FileInputStream input = new FileInputStream(source);
             FileOutputStream output = new FileOutputStream(destination)) {
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                result.append(String.format(java.util.Locale.US, "%02x", item & 0xff));
            }
            return result.toString();
        } catch (Exception unavailable) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static void writeIndexFile(File segment, IndexResult index) {
        File indexFile = new File(segment.getPath() + ".idx");
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(indexFile), StandardCharsets.UTF_8))) {
            writer.write("codec=" + index.codec);
            writer.newLine();
            for (Keyframe keyframe : index.keyframes) {
                writer.write(keyframe.offset + "," + keyframe.timeMs);
                writer.newLine();
            }
        } catch (IOException ignored) {
            // The in-memory index remains usable for the current player session.
        }
    }

    /**
     * Builds a conservative H.264/H.265 random-access index from MPEG-TS PES
     * packets. Unsupported containers/codecs return an empty index and are never
     * candidates for a byte-range seek.
     */
    private static IndexResult indexTransportStream(File file) {
        List<Keyframe> keyframes = new ArrayList<>();
        String codec = "UNKNOWN";
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(
                new FileInputStream(file), 64 * 1024))) {
            long length = file.length();
            if (length < TS_PACKET_SIZE * 4L) return new IndexResult(codec, keyframes);

            int pmtPid = -1;
            int videoPid = -1;
            int streamType = -1;
            long firstPts = -1L;
            long pesOffset = -1L;
            long pesPts = -1L;
            ByteArrayOutputStreamPes pes = null;
            byte[] packet = new byte[TS_PACKET_SIZE];

            for (long offset = 0L; offset + TS_PACKET_SIZE <= length; offset += TS_PACKET_SIZE) {
                input.readFully(packet);
                if ((packet[0] & 0xff) != 0x47) continue;

                int pid = ((packet[1] & 0x1f) << 8) | (packet[2] & 0xff);
                boolean payloadStart = (packet[1] & 0x40) != 0;
                int adaptationControl = (packet[3] >> 4) & 0x03;
                if (adaptationControl == 0 || adaptationControl == 2) continue;
                int payloadOffset = 4;
                if (adaptationControl == 3) {
                    int adaptationLength = packet[4] & 0xff;
                    payloadOffset = 5 + adaptationLength;
                }
                if (payloadOffset >= TS_PACKET_SIZE) continue;

                if (pid == 0 && payloadStart) {
                    int parsedPmtPid = parsePatPmtPid(packet, payloadOffset);
                    if (parsedPmtPid >= 0) pmtPid = parsedPmtPid;
                } else if (pid == pmtPid && pmtPid >= 0 && payloadStart) {
                    int[] parsedVideo = parsePmtVideoStream(packet, payloadOffset);
                    if (parsedVideo != null) {
                        streamType = parsedVideo[0];
                        videoPid = parsedVideo[1];
                        codec = streamType == 0x24 ? "HEVC"
                                : streamType == 0x1b ? "H264" : "UNKNOWN";
                    }
                }

                if (pid != videoPid || videoPid < 0
                        || (!"H264".equals(codec) && !"HEVC".equals(codec))) {
                    continue;
                }

                if (payloadStart) {
                    if (pes != null && containsRandomAccessPicture(pes, streamType)) {
                        long relativeMs = relativePtsMillis(pesPts, firstPts);
                        if (relativeMs >= 0L && keyframes.size() < MAX_INDEX_ENTRIES) {
                            keyframes.add(new Keyframe(pesOffset, relativeMs));
                        }
                    }
                    pes = new ByteArrayOutputStreamPes();
                    pesOffset = offset;
                    pesPts = -1L;
                    int payloadLength = TS_PACKET_SIZE - payloadOffset;
                    if (payloadLength > 0) {
                        byte[] payload = new byte[payloadLength];
                        System.arraycopy(packet, payloadOffset, payload, 0, payloadLength);
                        pes.write(payload);
                        pesPts = parsePesPts(payload);
                        if (firstPts < 0L && pesPts >= 0L) firstPts = pesPts;
                    }
                } else if (pes != null) {
                    int payloadLength = TS_PACKET_SIZE - payloadOffset;
                    if (payloadLength > 0
                            && pes.size() + payloadLength <= 2 * 1024 * 1024) {
                        pes.write(packet, payloadOffset, payloadLength);
                    }
                }
            }

            if (pes != null && containsRandomAccessPicture(pes, streamType)) {
                long relativeMs = relativePtsMillis(pesPts, firstPts);
                if (relativeMs >= 0L && keyframes.size() < MAX_INDEX_ENTRIES) {
                    keyframes.add(new Keyframe(pesOffset, relativeMs));
                }
            }
        } catch (IOException ignored) {
            return new IndexResult("UNKNOWN", new ArrayList<>());
        }

        if (!"H264".equals(codec) && !"HEVC".equals(codec)) {
            return new IndexResult("UNKNOWN", new ArrayList<>());
        }
        return new IndexResult(codec, keyframes);
    }

    private static int parsePatPmtPid(byte[] packet, int payloadOffset) {
        int pointer = packet[payloadOffset] & 0xff;
        int section = payloadOffset + 1 + pointer;
        if (section + 12 >= TS_PACKET_SIZE || (packet[section] & 0xff) != 0x00) return -1;
        int sectionLength = ((packet[section + 1] & 0x0f) << 8)
                | (packet[section + 2] & 0xff);
        int end = Math.min(TS_PACKET_SIZE - 4, section + 3 + sectionLength);
        for (int position = section + 8; position + 4 <= end; position += 4) {
            int programNumber = ((packet[position] & 0xff) << 8)
                    | (packet[position + 1] & 0xff);
            if (programNumber != 0) {
                return ((packet[position + 2] & 0x1f) << 8)
                        | (packet[position + 3] & 0xff);
            }
        }
        return -1;
    }

    private static int[] parsePmtVideoStream(byte[] packet, int payloadOffset) {
        int pointer = packet[payloadOffset] & 0xff;
        int section = payloadOffset + 1 + pointer;
        if (section + 12 >= TS_PACKET_SIZE || (packet[section] & 0xff) != 0x02) return null;
        int sectionLength = ((packet[section + 1] & 0x0f) << 8)
                | (packet[section + 2] & 0xff);
        int end = Math.min(TS_PACKET_SIZE - 4, section + 3 + sectionLength);
        int programInfoLength = ((packet[section + 10] & 0x0f) << 8)
                | (packet[section + 11] & 0xff);
        int position = section + 12 + programInfoLength;
        while (position + 5 <= end) {
            int type = packet[position] & 0xff;
            int elementaryPid = ((packet[position + 1] & 0x1f) << 8)
                    | (packet[position + 2] & 0xff);
            int infoLength = ((packet[position + 3] & 0x0f) << 8)
                    | (packet[position + 4] & 0xff);
            if (type == 0x1b || type == 0x24) return new int[] {type, elementaryPid};
            position += 5 + infoLength;
        }
        return null;
    }

    private static long parsePesPts(byte[] payload) {
        if (payload.length < 14 || payload[0] != 0 || payload[1] != 0
                || payload[2] != 1 || (payload[7] & 0x80) == 0) return -1L;
        return ((long) (payload[9] & 0x0e) << 29)
                | ((long) (payload[10] & 0xff) << 22)
                | ((long) (payload[11] & 0xfe) << 14)
                | ((long) (payload[12] & 0xff) << 7)
                | ((long) (payload[13] & 0xfe) >> 1);
    }

    private static long relativePtsMillis(long pts, long firstPts) {
        if (pts < 0L || firstPts < 0L) return -1L;
        long wrap = 1L << 33;
        long delta = (pts - firstPts + wrap) % wrap;
        return delta / 90L;
    }

    private static boolean containsRandomAccessPicture(ByteArrayOutputStreamPes pes, int streamType) {
        if (pes == null || pes.size() < 8) return false;
        byte[] data = pes.buffer();
        int length = pes.size();
        int start = 9;
        if (length > 8) start = Math.min(length, 9 + (data[8] & 0xff));
        for (int i = start; i + 4 < length; i++) {
            int nalOffset = -1;
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                nalOffset = i + 3;
            } else if (i + 4 < length && data[i] == 0 && data[i + 1] == 0
                    && data[i + 2] == 0 && data[i + 3] == 1) {
                nalOffset = i + 4;
            }
            if (nalOffset < 0 || nalOffset >= length) continue;
            int firstByte = data[nalOffset] & 0xff;
            if (streamType == 0x1b && (firstByte & 0x1f) == 5) return true;
            if (streamType == 0x24) {
                int nalType = (firstByte >> 1) & 0x3f;
                if (nalType == 19 || nalType == 20 || nalType == 21) return true;
            }
        }
        return false;
    }

    private static final class ByteArrayOutputStreamPes {
        private byte[] bytes = new byte[8192];
        private int size;

        void write(byte[] source) {
            ensureCapacity(size + source.length);
            System.arraycopy(source, 0, bytes, size, source.length);
            size += source.length;
        }

        void write(byte[] source, int offset, int length) {
            ensureCapacity(size + length);
            System.arraycopy(source, offset, bytes, size, length);
            size += length;
        }

        int size() {
            return size;
        }

        byte[] buffer() {
            return bytes;
        }

        byte[] toByteArray() {
            byte[] copy = new byte[size];
            System.arraycopy(bytes, 0, copy, 0, size);
            return copy;
        }

        private void ensureCapacity(int required) {
            if (required <= bytes.length) return;
            int capacity = bytes.length;
            while (capacity < required) capacity = Math.min(2 * 1024 * 1024, capacity * 2);
            if (capacity < required) return;
            byte[] grown = new byte[capacity];
            System.arraycopy(bytes, 0, grown, 0, size);
            bytes = grown;
        }
    }
}
