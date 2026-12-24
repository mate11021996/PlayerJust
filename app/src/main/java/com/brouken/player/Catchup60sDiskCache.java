package com.brouken.player;

import java.io.BufferedWriter;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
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
    // 60-second TS segments on this portal are approximately 35-42 MB (decimal).
    // 48 MiB accepts those files while the 144 MiB total cap retains roughly three segments.
    static final long MAX_TOTAL_BYTES = 144L * 1024L * 1024L;
    static final long MAX_SEGMENT_BYTES = 48L * 1024L * 1024L;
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
        final long syncOffset;
        final byte[] rangePrefix;
        final int pmtPid;
        final int videoPid;
        final int streamType;
        final int audioPid;
        final int audioPidCount;
        final long packetsScanned;
        final String indexReason;

        CacheEntry(File file, long length, IndexResult index) {
            this.file = file;
            this.length = length;
            this.codec = index.codec;
            this.keyframes = index.keyframes;
            this.syncOffset = index.syncOffset;
            this.rangePrefix = index.rangePrefix;
            this.pmtPid = index.pmtPid;
            this.videoPid = index.videoPid;
            this.streamType = index.streamType;
            this.audioPid = index.audioPid;
            this.audioPidCount = index.audioPidCount;
            this.packetsScanned = index.packetsScanned;
            this.indexReason = index.reason;
        }

        boolean hasKeyframeIndex() {
            return keyframes != null && keyframes.size() >= 2 && isSupportedVideoCodec(codec);
        }

        boolean hasIndependentStartKeyframe() {
            if (keyframes == null || keyframes.isEmpty() || !isSupportedVideoCodec(codec)) return false;
            Keyframe first = keyframes.get(0);
            return first.timeMs <= 1_000L && first.offset <= 2L * 1024L * 1024L;
        }

        long getProbeOffset() {
            if (!hasKeyframeIndex() || rangePrefix == null || rangePrefix.length == 0) return -1L;
            return keyframes.get(keyframes.size() / 2).offset;
        }

        Keyframe findPreviousKeyframe(long targetTimeMs) {
            if (!hasKeyframeIndex() || targetTimeMs < 0L) return null;
            Keyframe previous = null;
            for (Keyframe keyframe : keyframes) {
                if (keyframe.timeMs > targetTimeMs) break;
                previous = keyframe;
            }
            long alignment = syncOffset < 0L ? 0L : syncOffset;
            if (previous == null || targetTimeMs - previous.timeMs > 15_000L
                    || previous.offset < alignment + 2L * TS_PACKET_SIZE
                    || previous.offset >= length - TS_PACKET_SIZE
                    || (previous.offset - alignment) % TS_PACKET_SIZE != 0L) return null;
            return previous;
        }

        byte[] buildRangePrefix() {
            return rangePrefix == null || rangePrefix.length == 0 ? null : rangePrefix.clone();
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
        final long syncOffset;
        final byte[] rangePrefix;
        final int pmtPid;
        final int videoPid;
        final int streamType;
        final int audioPid;
        final int audioPidCount;
        final long packetsScanned;
        final String reason;

        IndexResult(String codec, List<Keyframe> keyframes, long syncOffset, byte[] rangePrefix,
                    int pmtPid, int videoPid, int streamType, int audioPid, int audioPidCount,
                    long packetsScanned, String reason) {
            this.codec=codec; this.keyframes=keyframes; this.syncOffset=syncOffset;
            this.rangePrefix=rangePrefix; this.pmtPid=pmtPid; this.videoPid=videoPid;
            this.streamType=streamType; this.audioPid=audioPid; this.audioPidCount=audioPidCount;
            this.packetsScanned=packetsScanned; this.reason=reason;
        }

        IndexResult withRangePrefix(byte[] prefix, String updatedReason) {
            return new IndexResult(codec, keyframes, syncOffset,
                    prefix == null ? null : prefix.clone(), pmtPid, videoPid,
                    streamType, audioPid, audioPidCount, packetsScanned, updatedReason);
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
            HlsDiagnostics.log("CATCHUP_60S_DISK_CACHE_SEGMENT_TOO_LARGE"
                    + " capturedBytes=" + capture.bytes
                    + " incomingBytes=" + length
                    + " attemptedBytes=" + (capture.bytes + length)
                    + " maxSegmentBytes=" + MAX_SEGMENT_BYTES);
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
        long fileBytes = capture.tempFile.isFile() ? capture.tempFile.length() : -1L;
        if (capture.bytes <= 0L || capture.bytes > MAX_SEGMENT_BYTES
                || fileBytes != capture.bytes) {
            String reason = capture.bytes <= 0L ? "EMPTY_CAPTURE"
                    : capture.bytes > MAX_SEGMENT_BYTES ? "SEGMENT_LIMIT_EXCEEDED"
                    : "FILE_LENGTH_MISMATCH";
            HlsDiagnostics.log("CATCHUP_60S_DISK_CACHE_FINISH_REJECTED reason=" + reason
                    + " capturedBytes=" + capture.bytes + " fileBytes=" + fileBytes
                    + " maxSegmentBytes=" + MAX_SEGMENT_BYTES);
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
        if (!capture.tempFile.renameTo(destination)) {
            copyFile(capture.tempFile, destination);
            //noinspection ResultOfMethodCallIgnored
            capture.tempFile.delete();
        }

        IndexResult index = indexTransportStream(destination);
        if ((index.rangePrefix == null || index.rangePrefix.length == 0)
                && isSupportedVideoCodec(index.codec) && index.videoPid >= 0) {
            byte[] reusablePrefix = findReusableRangePrefix(index.codec, index.videoPid);
            if (reusablePrefix != null) {
                index = index.withRangePrefix(reusablePrefix, "OK_REUSED_PREVIOUS_PSI_PREFIX");
                HlsDiagnostics.log("CATCHUP_60S_PSI_PREFIX_REUSED codec=" + index.codec
                        + " videoPid=" + index.videoPid
                        + " prefixBytes=" + reusablePrefix.length);
            } else {
                HlsDiagnostics.log("CATCHUP_60S_PSI_PREFIX_NOT_AVAILABLE codec=" + index.codec
                        + " videoPid=" + index.videoPid
                        + " reason=no_compatible_cached_segment");
            }
        }
        evictFor(capture.bytes);
        CacheEntry entry = new CacheEntry(destination, destination.length(), index);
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

    private byte[] findReusableRangePrefix(String codec, int videoPid) {
        if (!isSupportedVideoCodec(codec) || videoPid < 0) return null;
        for (CacheEntry candidate : entries.values()) {
            if (candidate == null || candidate.rangePrefix == null
                    || candidate.rangePrefix.length == 0
                    || !candidate.hasKeyframeIndex()
                    || candidate.videoPid != videoPid
                    || !codec.equals(candidate.codec)) {
                continue;
            }
            return candidate.buildRangePrefix();
        }
        return null;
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
            writer.write("pmtPid=" + index.pmtPid);
            writer.newLine();
            writer.write("videoPid=" + index.videoPid);
            writer.newLine();
            writer.write("streamType=" + index.streamType);
            writer.newLine();
            writer.write("audioPid=" + index.audioPid);
            writer.newLine();
            writer.write("audioPidCount=" + index.audioPidCount);
            writer.newLine();
            writer.write("syncOffset=" + index.syncOffset);
            writer.newLine();
            writer.write("indexReason=" + index.reason);
            writer.newLine();
            writer.write("rangePrefixBytes="
                    + (index.rangePrefix == null ? 0 : index.rangePrefix.length));
            writer.newLine();
            writer.write("keyframeCount=" + index.keyframes.size());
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
     * Indexes MPEG-TS random-access pictures. Supports non-zero TS start offsets
     * and PSI sections spanning multiple 188-byte transport packets.
     */
    private static IndexResult indexTransportStream(File file) {
        List<Keyframe> keyframes = new ArrayList<>();
        long syncOffset = findTransportStreamSyncOffset(file);
        if (syncOffset < 0L) return new IndexResult("UNKNOWN", keyframes, -1L, null,
                -1, -1, -1, -1, 0, 0L, "TS_SYNC_NOT_FOUND");

        PsiSectionAssembler patAssembler = new PsiSectionAssembler();
        PsiSectionAssembler pmtAssembler = new PsiSectionAssembler();
        List<byte[]> patPackets = new ArrayList<>();
        List<byte[]> pmtPackets = new ArrayList<>();
        byte[] rangePrefix = null;
        int pmtPid = -1, pmtProgramNumber = -1, pcrPid = -1, videoPid = -1, streamType = -1;
        int audioPid = -1, audioPidCount = 0, audioStreamType = -1;
        int pmtCandidatePackets = 0, pmtDirectSections = 0;
        String codec = "UNKNOWN";
        boolean patFound = false, pmtFound = false, pmtSeen = false;
        boolean syntheticPatUsed = false, syntheticPmtUsed = false;
        long firstPts = -1L, pesOffset = -1L, pesPts = -1L, packetsScanned = 0L;
        ByteArrayOutputStreamPes pes = null;
        FallbackVideoScanner fallbackScanner = new FallbackVideoScanner();
        FallbackAudioScanner audioScanner = new FallbackAudioScanner();

        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            byte[] packet = new byte[TS_PACKET_SIZE];
            input.seek(syncOffset);
            long offset = syncOffset;
            while (offset + TS_PACKET_SIZE <= input.length()) {
                input.readFully(packet);
                packetsScanned++;
                if ((packet[0] & 0xff) != 0x47 || (packet[1] & 0x80) != 0) {
                    offset += TS_PACKET_SIZE;
                    continue;
                }
                int pid = ((packet[1] & 0x1f) << 8) | (packet[2] & 0xff);
                boolean payloadStart = (packet[1] & 0x40) != 0;
                int adaptationControl = (packet[3] >> 4) & 3;
                if ((adaptationControl == 2 || adaptationControl == 3)
                        && (packet[4] & 0xff) >= 7 && (packet[5] & 0x10) != 0) {
                    pcrPid = pid;
                }
                if (adaptationControl == 0 || adaptationControl == 2) {
                    offset += TS_PACKET_SIZE;
                    continue;
                }
                int payloadOffset = 4;
                if (adaptationControl == 3) payloadOffset = 5 + (packet[4] & 0xff);
                if (payloadOffset >= TS_PACKET_SIZE) {
                    offset += TS_PACKET_SIZE;
                    continue;
                }
                audioScanner.consume(pid, payloadStart, packet, payloadOffset);

                if (pid == 0 && !patFound) {
                    if (patPackets.size() < 8) patPackets.add(packet.clone());
                    for (byte[] section : patAssembler.consume(packet, payloadOffset, payloadStart)) {
                        int parsedProgram = parsePatProgramNumber(section);
                        if (parsedProgram > 0) pmtProgramNumber = parsedProgram;
                        int foundPid = parsePatPmtPid(section);
                        if (foundPid >= 0) {
                            if (pmtPid != foundPid) {
                                pmtAssembler = new PsiSectionAssembler();
                                pmtPackets.clear();
                            }
                            pmtPid = foundPid;
                            patFound = true;
                            break;
                        }
                    }
                } else if (pmtPid >= 0 && pid == pmtPid && !pmtFound) {
                    pmtCandidatePackets++;
                    if (payloadStart) {
                        int parsedProgram = readPmtProgramNumber(packet, payloadOffset);
                        if (parsedProgram > 0) pmtProgramNumber = parsedProgram;
                    }
                    if (pmtPackets.size() < 16) pmtPackets.add(packet.clone());
                    byte[] directPmtSection = payloadStart
                            ? extractCompletePsiSection(packet, payloadOffset, 0x02) : null;
                    List<byte[]> pmtSections = pmtAssembler.consume(packet, payloadOffset, payloadStart);
                    if (pmtSections.isEmpty() && directPmtSection != null) {
                        pmtAssembler.discardPartialAfterDirectSection();
                        pmtSections = java.util.Collections.singletonList(directPmtSection);
                        pmtDirectSections++;
                    }
                    if (pmtCandidatePackets <= 8) {
                        HlsDiagnostics.log("CATCHUP_60S_PMT_PACKET_SAMPLE "
                                + describePsiPacket(packet, payloadOffset, payloadStart, directPmtSection != null));
                    }
                    for (byte[] section : pmtSections) {
                        PmtInfo info = parsePmtVideoStream(section);
                        if (info == null) continue;
                        pmtSeen = true;
                        audioPidCount = Math.max(audioPidCount, info.audioPidCount);
                        if (audioPid < 0 && info.audioPid >= 0) audioPid = info.audioPid;
                        if (info.videoPid >= 0) {
                            videoPid = info.videoPid;
                            streamType = info.streamType;
                            codec = info.codec;
                            pmtFound = true;
                            if (patFound) {
                                rangePrefix = concatenatePackets(patPackets, pmtPackets);
                            } else {
                                byte[] syntheticPat = buildSyntheticPatPacket(pmtPid,
                                        ((section[3] & 0xff) << 8) | (section[4] & 0xff));
                                if (syntheticPat != null) {
                                    rangePrefix = concatenatePackets(
                                            java.util.Collections.singletonList(syntheticPat), pmtPackets);
                                    syntheticPatUsed = rangePrefix != null;
                                }
                            }
                            break;
                        }
                    }
                } else if (!pmtFound && payloadStart && pid != pmtPid
                        && startsPsiSection(packet, payloadOffset, 0x02)) {
                    // Some IPTV segmenters omit PID 0 (PAT) but still carry a valid
                    // PMT on its usual PID. Discover that PMT directly and prepend a
                    // standards-compliant synthetic PAT for the decoder.
                    pmtPid = pid;
                    pmtAssembler = new PsiSectionAssembler();
                    pmtPackets.clear();
                    pmtCandidatePackets++;
                    int parsedProgram = readPmtProgramNumber(packet, payloadOffset);
                    if (parsedProgram > 0) pmtProgramNumber = parsedProgram;
                    if (pmtPackets.size() < 16) pmtPackets.add(packet.clone());
                    byte[] directPmtSection = extractCompletePsiSection(packet, payloadOffset, 0x02);
                    List<byte[]> pmtSections = pmtAssembler.consume(packet, payloadOffset, true);
                    if (pmtSections.isEmpty() && directPmtSection != null) {
                        pmtAssembler.discardPartialAfterDirectSection();
                        pmtSections = java.util.Collections.singletonList(directPmtSection);
                        pmtDirectSections++;
                    }
                    if (pmtCandidatePackets <= 8) {
                        HlsDiagnostics.log("CATCHUP_60S_PMT_PACKET_SAMPLE "
                                + describePsiPacket(packet, payloadOffset, true, directPmtSection != null));
                    }
                    for (byte[] section : pmtSections) {
                        PmtInfo info = parsePmtVideoStream(section);
                        if (info == null) continue;
                        pmtSeen = true;
                        audioPidCount = Math.max(audioPidCount, info.audioPidCount);
                        if (info.videoPid >= 0) {
                            videoPid = info.videoPid;
                            streamType = info.streamType;
                            codec = info.codec;
                            pmtFound = true;
                            byte[] syntheticPat = buildSyntheticPatPacket(pmtPid,
                                    ((section[3] & 0xff) << 8) | (section[4] & 0xff));
                            if (syntheticPat != null) {
                                rangePrefix = concatenatePackets(
                                        java.util.Collections.singletonList(syntheticPat), pmtPackets);
                                syntheticPatUsed = rangePrefix != null;
                            }
                            break;
                        }
                    }
                }

                if (videoPid >= 0 && pid == videoPid) {
                    int payloadLength = TS_PACKET_SIZE - payloadOffset;
                    if (payloadStart) {
                        addKeyframeIfPresent(keyframes, pes, pesOffset, pesPts, firstPts, streamType);
                        pes = new ByteArrayOutputStreamPes();
                        pesOffset = offset;
                        pesPts = -1L;
                        if (payloadLength > 0) pes.write(packet, payloadOffset, payloadLength);
                        pesPts = parsePesPts(pes.buffer(), 0, pes.size());
                        if (firstPts < 0L && pesPts >= 0L) firstPts = pesPts;
                    } else if (pes != null && payloadLength > 0) {
                        pes.write(packet, payloadOffset, payloadLength);
                        if (pesPts < 0L) {
                            pesPts = parsePesPts(pes.buffer(), 0, pes.size());
                            if (firstPts < 0L && pesPts >= 0L) firstPts = pesPts;
                        }
                    }
                } else if (videoPid < 0) {
                    // PMT may be absent entirely. Track only PES streams explicitly
                    // identified as video (stream_id 0xE0-0xEF), then verify the
                    // codec through Annex-B SPS/PPS/VPS and random-access NAL units.
                    fallbackScanner.consume(pid, payloadStart, packet, payloadOffset, offset);
                }
                offset += TS_PACKET_SIZE;
            }
            addKeyframeIfPresent(keyframes, pes, pesOffset, pesPts, firstPts, streamType);
            fallbackScanner.finish();
        } catch (IOException error) {
            HlsDiagnostics.log("CATCHUP_60S_INDEX_SCAN_ERROR reason=" + error.getClass().getSimpleName());
            return new IndexResult("UNKNOWN", new ArrayList<>(), syncOffset, null,
                    pmtPid, videoPid, streamType, audioPid, audioPidCount,
                    packetsScanned, "INDEX_IO_ERROR");
        }

        boolean pesFallbackUsed = false;
        if (videoPid < 0 && fallbackScanner.videoPid >= 0) {
            videoPid = fallbackScanner.videoPid;
            if (isSupportedVideoCodec(fallbackScanner.codec)) {
                codec = fallbackScanner.codec;
                streamType = "H264".equals(codec) ? 0x1b : 0x24;
                keyframes.clear();
                keyframes.addAll(fallbackScanner.keyframes);
                pesFallbackUsed = true;
            }
        }
        if (audioPid < 0) {
            AudioTrack detectedAudio = audioScanner.firstTrack();
            if (detectedAudio != null) {
                audioPid = detectedAudio.pid;
                audioStreamType = detectedAudio.streamType;
                audioPidCount = Math.max(audioPidCount, 1);
            }
        }
        if (audioStreamType < 0 && audioPid >= 0) {
            AudioTrack detectedAudio = audioScanner.trackForPid(audioPid);
            if (detectedAudio != null) audioStreamType = detectedAudio.streamType;
        }

        if ((rangePrefix == null || rangePrefix.length == 0) && pesFallbackUsed
                && pmtPid > 0 && pmtProgramNumber > 0 && pcrPid >= 0
                && videoPid >= 0 && audioPid >= 0 && audioStreamType >= 0) {
            byte[] syntheticPat = buildSyntheticPatPacket(pmtPid, pmtProgramNumber);
            byte[] syntheticPmt = buildSyntheticPmtPacket(pmtPid, pmtProgramNumber,
                    pcrPid, videoPid, streamType, audioPid, audioStreamType);
            if (syntheticPat != null && syntheticPmt != null) {
                rangePrefix = concatenatePackets(
                        java.util.Collections.singletonList(syntheticPat),
                        java.util.Collections.singletonList(syntheticPmt));
                syntheticPatUsed = rangePrefix != null;
                syntheticPmtUsed = rangePrefix != null;
            }
        }

        HlsDiagnostics.log("CATCHUP_60S_PSI_ASSEMBLY_DETAIL"
                + " patSections=" + patAssembler.completedSections
                + " pmtPid=" + pmtPid
                + " pmtProgramNumber=" + pmtProgramNumber
                + " pmtCandidatePackets=" + pmtCandidatePackets
                + " pmtDirectSections=" + pmtDirectSections
                + " pmtSections=" + pmtAssembler.completedSections
                + " pmtContinuityErrors=" + pmtAssembler.continuityErrors
                + " pmtPartialBytes=" + pmtAssembler.partialBytes()
                + " pmtExpectedBytes=" + pmtAssembler.expectedBytes()
                + " pmtDroppedPartial=" + pmtAssembler.droppedPartials
                + " pmtInvalidPointers=" + pmtAssembler.invalidPointers
                + " pcrPid=" + pcrPid
                + " patFound=" + patFound
                + " pmtSeen=" + pmtSeen
                + " pmtFound=" + pmtFound
                + " audioPid=" + audioPid
                + " audioStreamType=" + audioStreamType
                + " audioPidCount=" + audioPidCount
                + " syntheticPmtUsed=" + syntheticPmtUsed);

        String reason;
        if (videoPid < 0) reason = !patFound ? "PAT_NOT_FOUND" : "NO_VIDEO_PID";
        else if (!isSupportedVideoCodec(codec)) reason = "NO_SUPPORTED_VIDEO_STREAM";
        else if (keyframes.size() < 2) {
            reason = keyframes.isEmpty() ? "NO_RANDOM_ACCESS_PICTURES" : "ONLY_ONE_RANDOM_ACCESS_PICTURE";
        } else if (rangePrefix == null || rangePrefix.length == 0) {
            reason = pesFallbackUsed ? "PES_FALLBACK_PSI_PREFIX_UNAVAILABLE" : "PSI_PREFIX_NOT_AVAILABLE";
        } else if (pesFallbackUsed) reason = "OK_PES_FALLBACK";
        else if (syntheticPatUsed) reason = "OK_SYNTHETIC_PAT";
        else reason = "OK";

        if (!"OK".equals(reason) && !"OK_SYNTHETIC_PAT".equals(reason)
                && !"OK_PES_FALLBACK".equals(reason)) {
            HlsDiagnostics.log("CATCHUP_60S_INDEX_SCAN_DETAIL reason=" + reason
                    + " syncOffset=" + syncOffset + " patFound=" + patFound
                    + " syntheticPatUsed=" + syntheticPatUsed
                    + " pmtPid=" + pmtPid + " pmtProgramNumber=" + pmtProgramNumber
                    + " pmtSeen=" + pmtSeen + " pmtFound=" + pmtFound
                    + " videoPid=" + videoPid + " streamType=" + streamType
                    + " pcrPid=" + pcrPid
                    + " audioPid=" + audioPid + " audioStreamType=" + audioStreamType
                    + " audioPidCount=" + audioPidCount
                    + " syntheticPmtUsed=" + syntheticPmtUsed
                    + " codec=" + codec + " keyframes=" + keyframes.size()
                    + " pesFallback=" + pesFallbackUsed
                    + " fallbackPid=" + fallbackScanner.videoPid
                    + " fallbackCodec=" + fallbackScanner.codec
                    + " fallbackPesCount=" + fallbackScanner.pesCount
                    + " packetsScanned=" + packetsScanned);
        } else {
            HlsDiagnostics.log("CATCHUP_60S_INDEX_SCAN_DETAIL reason=" + reason
                    + " syncOffset=" + syncOffset + " patFound=" + patFound
                    + " syntheticPatUsed=" + syntheticPatUsed
                    + " pmtPid=" + pmtPid + " pmtSeen=" + pmtSeen
                    + " videoPid=" + videoPid + " streamType=" + streamType
                    + " codec=" + codec + " keyframes=" + keyframes.size()
                    + " pesFallback=" + pesFallbackUsed
                    + " rangePrefixBytes=" + (rangePrefix == null ? 0 : rangePrefix.length)
                    + " packetsScanned=" + packetsScanned);
        }
        return new IndexResult(codec, keyframes, syncOffset, rangePrefix, pmtPid,
                videoPid, streamType, audioPid, audioPidCount, packetsScanned, reason);
    }

    /**
     * Extracts a complete PSI section that is wholly present in this TS packet.
     * This is a conservative fast path for short PAT/PMT sections; split sections
     * continue through PsiSectionAssembler. A valid MPEG-2 PSI CRC is mandatory.
     */
    private static byte[] extractCompletePsiSection(byte[] packet, int payloadOffset, int tableId) {
        if (packet == null || payloadOffset < 0 || payloadOffset + 4 > TS_PACKET_SIZE
                || (packet[1] & 0x40) == 0) return null;
        int pointer = packet[payloadOffset] & 0xff;
        int sectionStart = payloadOffset + 1 + pointer;
        if (sectionStart < payloadOffset + 1 || sectionStart + 3 > TS_PACKET_SIZE
                || (packet[sectionStart] & 0xff) != tableId) return null;
        int sectionLength = ((packet[sectionStart + 1] & 0x0f) << 8)
                | (packet[sectionStart + 2] & 0xff);
        int total = 3 + sectionLength;
        if (total < 8 || total > 1024 || sectionStart + total > TS_PACKET_SIZE) return null;
        byte[] section = new byte[total];
        System.arraycopy(packet, sectionStart, section, 0, total);
        return mpeg2Crc32(section, 0, section.length) == 0L ? section : null;
    }

    private static String describePsiPacket(byte[] packet, int payloadOffset,
            boolean payloadStart, boolean directCrcValid) {
        if (packet == null || payloadOffset < 0 || payloadOffset >= TS_PACKET_SIZE) {
            return "invalidPacket=true";
        }
        int adaptationControl = (packet[3] >> 4) & 3;
        int adaptationLength = adaptationControl == 3 || adaptationControl == 2
                ? packet[4] & 0xff : 0;
        int payloadBytes = TS_PACKET_SIZE - payloadOffset;
        int pointer = payloadStart && payloadBytes > 0 ? packet[payloadOffset] & 0xff : -1;
        int sectionStart = payloadStart && pointer >= 0 ? payloadOffset + 1 + pointer : -1;
        int tableId = sectionStart >= 0 && sectionStart < TS_PACKET_SIZE
                ? packet[sectionStart] & 0xff : -1;
        int sectionLength = sectionStart >= 0 && sectionStart + 3 <= TS_PACKET_SIZE
                ? ((packet[sectionStart + 1] & 0x0f) << 8)
                    | (packet[sectionStart + 2] & 0xff) : -1;
        StringBuilder sample = new StringBuilder();
        if (sectionStart >= 0 && sectionStart < TS_PACKET_SIZE) {
            int end = Math.min(TS_PACKET_SIZE, sectionStart + 32);
            for (int i = sectionStart; i < end; i++) {
                if (sample.length() > 0) sample.append(':');
                sample.append(String.format(java.util.Locale.US, "%02X", packet[i] & 0xff));
            }
        }
        return "cc=" + (packet[3] & 0x0f)
                + " pusi=" + payloadStart
                + " adaptationControl=" + adaptationControl
                + " adaptationLength=" + adaptationLength
                + " payloadOffset=" + payloadOffset
                + " payloadBytes=" + payloadBytes
                + " pointerField=" + pointer
                + " sectionOffset=" + sectionStart
                + " tableId=" + tableId
                + " sectionLength=" + sectionLength
                + " completeSectionCrcValid=" + directCrcValid
                + " sectionHeadHex=" + sample;
    }

    private static boolean startsPsiSection(byte[] packet, int payloadOffset, int tableId) {
        if (packet == null || payloadOffset < 0 || payloadOffset >= TS_PACKET_SIZE) return false;
        int pointer = packet[payloadOffset] & 0xff;
        int sectionStart = payloadOffset + 1 + pointer;
        return pointer <= TS_PACKET_SIZE - payloadOffset - 2
                && sectionStart >= payloadOffset + 1 && sectionStart < TS_PACKET_SIZE
                && (packet[sectionStart] & 0xff) == tableId;
    }

    private static int readPmtProgramNumber(byte[] packet, int payloadOffset) {
        if (packet == null || payloadOffset < 0 || payloadOffset >= TS_PACKET_SIZE) return -1;
        int pointer = packet[payloadOffset] & 0xff;
        int start = payloadOffset + 1 + pointer;
        if (pointer > TS_PACKET_SIZE - payloadOffset - 2 || start + 5 > TS_PACKET_SIZE
                || (packet[start] & 0xff) != 0x02) return -1;
        int program = ((packet[start + 3] & 0xff) << 8) | (packet[start + 4] & 0xff);
        return program > 0 ? program : -1;
    }

    private static int parsePatProgramNumber(byte[] section) {
        if (section == null || section.length < 12 || (section[0] & 0xff) != 0x00) return -1;
        int total = 3 + (((section[1] & 0x0f) << 8) | (section[2] & 0xff));
        if (total > section.length || total < 12) return -1;
        int end = total - 4;
        for (int p = 8; p + 4 <= end; p += 4) {
            int program = ((section[p] & 0xff) << 8) | (section[p + 1] & 0xff);
            if (program != 0) return program;
        }
        return -1;
    }

    private static byte[] buildSyntheticPatPacket(int pmtPid, int programNumber) {
        if (pmtPid <= 0 || pmtPid > 0x1fff
                || programNumber <= 0 || programNumber > 0xffff) return null;
        byte[] packet = new byte[TS_PACKET_SIZE];
        java.util.Arrays.fill(packet, (byte) 0xff);
        packet[0] = 0x47;
        packet[1] = 0x40;
        packet[2] = 0x00;
        packet[3] = 0x10;
        packet[4] = 0x00; // pointer_field
        byte[] section = new byte[16];
        section[0] = 0x00;
        section[1] = (byte) 0xb0;
        section[2] = 0x0d;
        section[3] = 0x00;
        section[4] = 0x01; // transport_stream_id
        section[5] = (byte) 0xc1; // current, version 0
        section[6] = 0x00;
        section[7] = 0x00;
        section[8] = (byte) ((programNumber >> 8) & 0xff);
        section[9] = (byte) (programNumber & 0xff);
        section[10] = (byte) (0xe0 | ((pmtPid >> 8) & 0x1f));
        section[11] = (byte) (pmtPid & 0xff);
        long crc = mpeg2Crc32(section, 0, 12);
        section[12] = (byte) (crc >>> 24);
        section[13] = (byte) (crc >>> 16);
        section[14] = (byte) (crc >>> 8);
        section[15] = (byte) crc;
        System.arraycopy(section, 0, packet, 5, section.length);
        return packet;
    }

    private static byte[] buildSyntheticPmtPacket(int pmtPid, int programNumber,
            int pcrPid, int videoPid, int videoStreamType, int audioPid, int audioStreamType) {
        if (pmtPid <= 0 || pmtPid > 0x1fff || programNumber <= 0 || programNumber > 0xffff
                || pcrPid < 0 || pcrPid > 0x1fff
                || videoPid < 0 || videoPid > 0x1fff || audioPid < 0 || audioPid > 0x1fff
                || videoPid == audioPid || videoStreamType <= 0 || videoStreamType > 0xff
                || audioStreamType <= 0 || audioStreamType > 0xff) return null;
        byte[] section = new byte[26];
        int sectionLength = section.length - 3;
        section[0] = 0x02;
        section[1] = (byte) (0xb0 | ((sectionLength >> 8) & 0x0f));
        section[2] = (byte) sectionLength;
        section[3] = (byte) ((programNumber >> 8) & 0xff);
        section[4] = (byte) (programNumber & 0xff);
        section[5] = (byte) 0xc1;
        section[6] = 0x00;
        section[7] = 0x00;
        section[8] = (byte) (0xe0 | ((pcrPid >> 8) & 0x1f));
        section[9] = (byte) (pcrPid & 0xff);
        section[10] = (byte) 0xf0;
        section[11] = 0x00;
        section[12] = (byte) videoStreamType;
        section[13] = (byte) (0xe0 | ((videoPid >> 8) & 0x1f));
        section[14] = (byte) (videoPid & 0xff);
        section[15] = (byte) 0xf0;
        section[16] = 0x00;
        section[17] = (byte) audioStreamType;
        section[18] = (byte) (0xe0 | ((audioPid >> 8) & 0x1f));
        section[19] = (byte) (audioPid & 0xff);
        section[20] = (byte) 0xf0;
        section[21] = 0x00;
        long crc = mpeg2Crc32(section, 0, section.length - 4);
        section[22] = (byte) (crc >>> 24);
        section[23] = (byte) (crc >>> 16);
        section[24] = (byte) (crc >>> 8);
        section[25] = (byte) crc;
        byte[] packet = new byte[TS_PACKET_SIZE];
        java.util.Arrays.fill(packet, (byte) 0xff);
        packet[0] = 0x47;
        packet[1] = (byte) (0x40 | ((pmtPid >> 8) & 0x1f));
        packet[2] = (byte) (pmtPid & 0xff);
        packet[3] = 0x10;
        packet[4] = 0x00;
        System.arraycopy(section, 0, packet, 5, section.length);
        return packet;
    }

    private static long mpeg2Crc32(byte[] data, int offset, int length) {
        long crc = 0xffffffffL;
        for (int i = offset; i < offset + length; i++) {
            crc ^= (long) (data[i] & 0xff) << 24;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80000000L) != 0L
                        ? ((crc << 1) ^ 0x04c11db7L) & 0xffffffffL
                        : (crc << 1) & 0xffffffffL;
            }
        }
        return crc & 0xffffffffL;
    }

    private static final class NalEvidence {
        boolean avcSps;
        boolean avcPps;
        boolean avcIdr;
        boolean hevcVps;
        boolean hevcSps;
        boolean hevcPps;
        boolean hevcIdr;
    }

    private static NalEvidence inspectPesNals(ByteArrayOutputStreamPes pes) {
        NalEvidence evidence = new NalEvidence();
        if (pes == null || pes.size() < 10) return evidence;
        byte[] data = pes.buffer();
        int length = pes.size();
        int start = 9;
        if (length > 8) start = Math.min(length, 9 + (data[8] & 0xff));
        for (int i = start; i + 4 < length; i++) {
            int nal = -1;
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                nal = i + 3;
            } else if (data[i] == 0 && data[i + 1] == 0
                    && data[i + 2] == 0 && data[i + 3] == 1) {
                nal = i + 4;
            }
            if (nal < 0 || nal + 1 >= length) continue;
            int first = data[nal] & 0xff;
            if ((first & 0x80) != 0) continue;
            int avcType = first & 0x1f;
            if (avcType == 7) evidence.avcSps = true;
            else if (avcType == 8) evidence.avcPps = true;
            else if (avcType == 5) evidence.avcIdr = true;

            int hevcType = (first >> 1) & 0x3f;
            boolean validHevcHeader = (data[nal + 1] & 0x07) != 0;
            if (validHevcHeader) {
                if (hevcType == 32) evidence.hevcVps = true;
                else if (hevcType == 33) evidence.hevcSps = true;
                else if (hevcType == 34) evidence.hevcPps = true;
                else if (hevcType >= 16 && hevcType <= 21) evidence.hevcIdr = true;
            }
        }
        return evidence;
    }

    private static final class PendingKeyframe {
        final long offset;
        final long pts;
        final boolean hevc;

        PendingKeyframe(long offset, long pts, boolean hevc) {
            this.offset = offset;
            this.pts = pts;
            this.hevc = hevc;
        }
    }

    private static final class AudioTrack {
        final int pid;
        final int streamType;
        AudioTrack(int pid, int streamType) { this.pid=pid; this.streamType=streamType; }
    }

    private static final class FallbackAudioScanner {
        static final int MAX_PROBE_BYTES = 4096;
        private static final int MAX_PROBES = 8;
        private final Map<Integer, AudioProbe> probes = new LinkedHashMap<>();
        private final Map<Integer, AudioTrack> tracks = new LinkedHashMap<>();

        void consume(int pid, boolean payloadStart, byte[] packet, int payloadOffset) {
            if (pid < 0 || payloadOffset < 0 || payloadOffset >= TS_PACKET_SIZE
                    || tracks.containsKey(pid)) return;
            AudioProbe probe = probes.get(pid);
            if (payloadStart) {
                probes.remove(pid);
                if (payloadOffset + 4 > TS_PACKET_SIZE || packet[payloadOffset] != 0
                        || packet[payloadOffset+1] != 0 || packet[payloadOffset+2] != 1) return;
                int streamId = packet[payloadOffset+3] & 0xff;
                if (!((streamId >= 0xc0 && streamId <= 0xdf) || streamId == 0xbd)) return;
                if (probes.size() >= MAX_PROBES) return;
                probe = new AudioProbe(streamId);
                probes.put(pid, probe);
            }
            if (probe == null) return;
            probe.append(packet, payloadOffset, TS_PACKET_SIZE-payloadOffset);
            int type = detectAudioStreamType(probe);
            if (type > 0) {
                tracks.put(pid, new AudioTrack(pid,type));
                probes.remove(pid);
            }
        }
        AudioTrack firstTrack() {
            return tracks.isEmpty() ? null : tracks.values().iterator().next();
        }
        AudioTrack trackForPid(int pid) { return tracks.get(pid); }

        private static int detectAudioStreamType(AudioProbe probe) {
            if (probe == null || probe.size < 16) return -1;
            int start = 9 + (probe.bytes[8] & 0xff);
            if (start < 9 || start >= probe.size) return -1;
            for (int i=start; i+3<probe.size; i++) {
                int b0=probe.bytes[i]&0xff, b1=probe.bytes[i+1]&0xff;
                if (probe.streamId==0xbd && b0==0x0b && b1==0x77) return 0x81;
                if (probe.streamId>=0xc0 && probe.streamId<=0xdf && b0==0xff) {
                    if ((b1&0xf6)==0xf0) return 0x0f;
                    if ((b1&0xe0)==0xe0) {
                        int version=(b1>>3)&3, layer=(b1>>1)&3;
                        if (version!=1 && layer!=0) return version==3?0x03:0x04;
                    }
                }
            }
            return -1;
        }
    }

    private static final class AudioProbe {
        final int streamId;
        final byte[] bytes = new byte[FallbackAudioScanner.MAX_PROBE_BYTES];
        int size;
        AudioProbe(int streamId) { this.streamId=streamId; }
        void append(byte[] source,int offset,int length) {
            if(source==null||offset<0||length<=0||size>=bytes.length)return;
            int accepted=Math.min(length,bytes.length-size);
            System.arraycopy(source,offset,bytes,size,accepted);
            size+=accepted;
        }
    }

    private static final class FallbackVideoScanner {
        int videoPid = -1;
        String codec = "UNKNOWN";
        final List<Keyframe> keyframes = new ArrayList<>();
        private final List<PendingKeyframe> pending = new ArrayList<>();
        private ByteArrayOutputStreamPes pes;
        private long pesOffset = -1L;
        private long pesPts = -1L;
        private long firstPts = -1L;
        private boolean avcSpsSeen;
        private boolean avcPpsSeen;
        private boolean hevcVpsSeen;
        private boolean hevcSpsSeen;
        private boolean hevcPpsSeen;
        long pesCount;

        void consume(int pid, boolean payloadStart, byte[] packet, int payloadOffset, long packetOffset) {
            if (payloadStart) {
                if (pes != null && pid == videoPid) finishCurrent();
                int streamId = readPesStreamId(packet, payloadOffset);
                if (streamId >= 0xe0 && streamId <= 0xef
                        && (videoPid < 0 || videoPid == pid)) {
                    videoPid = pid;
                    pes = new ByteArrayOutputStreamPes();
                    pesOffset = packetOffset;
                    pesPts = -1L;
                    int payloadLength = TS_PACKET_SIZE - payloadOffset;
                    if (payloadLength > 0) pes.write(packet, payloadOffset, payloadLength);
                    updatePts();
                }
            } else if (pes != null && pid == videoPid && payloadOffset < TS_PACKET_SIZE) {
                pes.write(packet, payloadOffset, TS_PACKET_SIZE - payloadOffset);
                updatePts();
            }
        }

        private void updatePts() {
            if (pes == null || pesPts >= 0L) return;
            pesPts = parsePesPts(pes.buffer(), 0, pes.size());
            if (firstPts < 0L && pesPts >= 0L) firstPts = pesPts;
        }

        void finish() {
            finishCurrent();
        }

        private void finishCurrent() {
            if (pes == null) return;
            pesCount++;
            updatePts();
            NalEvidence evidence = inspectPesNals(pes);
            avcSpsSeen |= evidence.avcSps;
            avcPpsSeen |= evidence.avcPps;
            hevcVpsSeen |= evidence.hevcVps;
            hevcSpsSeen |= evidence.hevcSps;
            hevcPpsSeen |= evidence.hevcPps;

            if (hevcSpsSeen && (hevcVpsSeen || hevcPpsSeen)) codec = "HEVC";
            else if (avcSpsSeen && avcPpsSeen) codec = "H264";
            else if (hevcSpsSeen) codec = "HEVC";
            else if (avcSpsSeen) codec = "H264";

            if (evidence.avcIdr) pending.add(new PendingKeyframe(pesOffset, pesPts, false));
            if (evidence.hevcIdr) pending.add(new PendingKeyframe(pesOffset, pesPts, true));
            flushPending();
            pes = null;
            pesOffset = -1L;
            pesPts = -1L;
        }

        private void flushPending() {
            if (!isSupportedVideoCodec(codec) || firstPts < 0L) return;
            boolean selectedHevc = "HEVC".equals(codec);
            java.util.Iterator<PendingKeyframe> iterator = pending.iterator();
            while (iterator.hasNext() && keyframes.size() < MAX_INDEX_ENTRIES) {
                PendingKeyframe candidate = iterator.next();
                if (candidate.hevc != selectedHevc) {
                    iterator.remove();
                    continue;
                }
                long timeMs = relativePtsMillis(candidate.pts, firstPts);
                if (timeMs >= 0L && candidate.offset >= 0L
                        && (keyframes.isEmpty()
                            || keyframes.get(keyframes.size() - 1).offset != candidate.offset)) {
                    keyframes.add(new Keyframe(candidate.offset, timeMs));
                }
                iterator.remove();
            }
        }

        private static int readPesStreamId(byte[] packet, int payloadOffset) {
            if (packet == null || payloadOffset < 0 || payloadOffset + 4 > TS_PACKET_SIZE
                    || packet[payloadOffset] != 0 || packet[payloadOffset + 1] != 0
                    || packet[payloadOffset + 2] != 1) return -1;
            return packet[payloadOffset + 3] & 0xff;
        }
    }

    private static long findTransportStreamSyncOffset(File file) {
        try (RandomAccessFile input=new RandomAccessFile(file,"r")) {
            long length=input.length();
            if(length<TS_PACKET_SIZE*4L) return -1L;
            int search=(int)Math.min(4096L,length-TS_PACKET_SIZE*3L);
            int sampleSize=(int)Math.min(length,(long)search+TS_PACKET_SIZE*4L);
            byte[] sample=new byte[sampleSize]; input.readFully(sample);
            for(int candidate=0;candidate<=search;candidate++) {
                if((sample[candidate]&0xff)!=0x47) continue;
                int matches=0;
                for(int p=1;p<=4;p++) {
                    int at=candidate+p*TS_PACKET_SIZE;
                    if(at<sampleSize && (sample[at]&0xff)==0x47) matches++;
                }
                if(matches>=3) return candidate;
            }
        } catch(IOException ignored) { return -1L; }
        return -1L;
    }

    private static boolean isSupportedVideoCodec(String codec) {
        return "H264".equals(codec)||"HEVC".equals(codec)||"MPEG2".equals(codec)
                ||"MPEG1".equals(codec)||"MPEG4".equals(codec);
    }

    private static final class PsiSectionAssembler {
        private final byte[] partial=new byte[1024];
        private int size;
        int lastContinuityCounter=-1,completedSections,continuityErrors,droppedPartials,invalidPointers;
        List<byte[]> consume(byte[] packet,int payloadOffset,boolean payloadStart) {
            List<byte[]> out=new ArrayList<>();
            if(packet==null||payloadOffset<0||payloadOffset>=TS_PACKET_SIZE)return out;
            int cc=packet[3]&0x0f;
            if(lastContinuityCounter>=0) {
                int expected=(lastContinuityCounter+1)&0x0f;
                if(cc==lastContinuityCounter)return out;
                if(cc!=expected) {
                    continuityErrors++;
                    if(size>0)droppedPartials++;
                    size=0;
                }
            }
            lastContinuityCounter=cc;
            if(payloadStart) {
                int pointer=packet[payloadOffset++]&0xff;
                if(pointer>TS_PACKET_SIZE-payloadOffset) {
                    invalidPointers++;
                    if(size>0)droppedPartials++;
                    size=0; return out;
                }
                int pointerEnd=payloadOffset+pointer;
                if(size>0&&pointer>0)append(packet,payloadOffset,pointerEnd,out,false);
                if(size>0)droppedPartials++;
                size=0;
                append(packet,pointerEnd,TS_PACKET_SIZE,out,true);
            } else if(size>0)append(packet,payloadOffset,TS_PACKET_SIZE,out,false);
            return out;
        }
        int partialBytes(){return size;}
        int expectedBytes(){return size<3?-1:3+(((partial[1]&0x0f)<<8)|(partial[2]&0xff));}
        void discardPartialAfterDirectSection() {
            if (size > 0) droppedPartials++;
            size = 0;
        }
        private void append(byte[] source,int start,int end,List<byte[]> out,boolean allowNext) {
            int p=start;
            while(p<end) {
                if(size==0&&(source[p]&0xff)==0xff)return;
                int needed;
                if(size<3)needed=3-size;
                else {
                    int total=3+(((partial[1]&0x0f)<<8)|(partial[2]&0xff));
                    if(total<8||total>partial.length){size=0;if(!allowNext)return;p++;continue;}
                    needed=total-size;
                }
                int n=Math.min(needed,end-p);
                System.arraycopy(source,p,partial,size,n);size+=n;p+=n;
                if(size<3)return;
                int total=3+(((partial[1]&0x0f)<<8)|(partial[2]&0xff));
                if(total<8||total>partial.length){size=0;if(!allowNext)return;continue;}
                if(size==total) {
                    byte[] section=new byte[size];System.arraycopy(partial,0,section,0,size);
                    out.add(section);completedSections++;size=0;
                    if(!allowNext)return;
                } else if(!allowNext) {
                    return;
                }
                // With payloadStart, the same TS packet may contain the rest of this
                // section and additional PSI bytes. Keep consuming while allowed.
            }
        }
    }

    private static final class PmtInfo {
        final int streamType,videoPid,audioPidCount,audioPid;
        final String codec;
        PmtInfo(int streamType,int videoPid,String codec,int audioPidCount,int audioPid) {
            this.streamType=streamType; this.videoPid=videoPid; this.codec=codec;
            this.audioPidCount=audioPidCount; this.audioPid=audioPid;
        }
    }

    private static int parsePatPmtPid(byte[] section) {
        if(section==null||section.length<12||(section[0]&0xff)!=0x00) return -1;
        int total=3+(((section[1]&0x0f)<<8)|(section[2]&0xff));
        if(total>section.length||total<12) return -1;
        int end=total-4;
        for(int p=8;p+4<=end;p+=4) {
            int program=((section[p]&0xff)<<8)|(section[p+1]&0xff);
            if(program!=0) return ((section[p+2]&0x1f)<<8)|(section[p+3]&0xff);
        }
        return -1;
    }

    private static PmtInfo parsePmtVideoStream(byte[] section) {
        if(section==null||section.length<16||(section[0]&0xff)!=0x02) return null;
        int total=3+(((section[1]&0x0f)<<8)|(section[2]&0xff));
        if(total>section.length||total<16) return null;
        int end=total-4;
        int programInfo=((section[10]&0x0f)<<8)|(section[11]&0xff);
        int p=12+programInfo;
        if(p>end) return null;
        int videoPid=-1,videoType=-1,audioCount=0,audioPid=-1;
        String codec="UNKNOWN";
        while(p+5<=end) {
            int type=section[p]&0xff;
            int elementaryPid=((section[p+1]&0x1f)<<8)|(section[p+2]&0xff);
            int infoLength=((section[p+3]&0x0f)<<8)|(section[p+4]&0xff);
            int descStart=p+5,descEnd=descStart+infoLength;
            if(descEnd>end) return null;
            String candidate=codecForStreamType(type);
            if("UNKNOWN".equals(candidate)) candidate=parseVideoCodecDescriptor(section,descStart,descEnd);
            if(videoPid<0&&!"UNKNOWN".equals(candidate)) {
                videoPid=elementaryPid;
                videoType="H264".equals(candidate)?0x1b
                        :"HEVC".equals(candidate)?0x24:type;
                codec=candidate;
            }
            if(isAudioStreamType(type,section,descStart,descEnd)) {
                audioCount++;
                if(audioPid<0) audioPid=elementaryPid;
            }
            p=descEnd;
        }
        if(p!=end) return null;
        return new PmtInfo(videoType,videoPid,codec,audioCount,audioPid);
    }

    private static String parseVideoCodecDescriptor(byte[] data,int start,int end) {
        for(int p=start;p+2<=end;) {
            int tag=data[p]&0xff,len=data[p+1]&0xff,next=p+2+len;
            if(next>end) break;
            if(tag==0x28) return "H264";
            if(tag==0x38) return "HEVC";
            p=next;
        }
        return "UNKNOWN";
    }

    private static String codecForStreamType(int type) {
        switch(type) {
            case 0x01:return "MPEG1"; case 0x02:return "MPEG2";
            case 0x10:return "MPEG4"; case 0x1b:return "H264";
            case 0x24:return "HEVC"; default:return "UNKNOWN";
        }
    }

    private static boolean isAudioStreamType(int type,byte[] section,int start,int end) {
        if(type==0x03||type==0x04||type==0x0f||type==0x11||type==0x81||type==0x87) return true;
        for(int p=start;p+2<=end;) {
            int tag=section[p]&0xff,len=section[p+1]&0xff,next=p+2+len;
            if(next>end) break;
            if(tag==0x6a||tag==0x7a||tag==0x7c) return true;
            p=next;
        }
        return false;
    }

    private static byte[] concatenatePackets(List<byte[]> first,List<byte[]> second) {
        if(first==null||second==null||first.isEmpty()||second.isEmpty()) return null;
        int count=first.size()+second.size();
        if(count>24) return null;
        byte[] result=new byte[count*TS_PACKET_SIZE]; int offset=0;
        for(byte[] packet:first) {
            if(packet==null||packet.length!=TS_PACKET_SIZE) return null;
            System.arraycopy(packet,0,result,offset,packet.length); offset+=packet.length;
        }
        for(byte[] packet:second) {
            if(packet==null||packet.length!=TS_PACKET_SIZE) return null;
            System.arraycopy(packet,0,result,offset,packet.length); offset+=packet.length;
        }
        return result;
    }

    private static long parsePesPts(byte[] packet,int offset,int length) {
        if(packet==null||length<14||offset<0||offset+14>packet.length
                ||packet[offset]!=0||packet[offset+1]!=0||packet[offset+2]!=1
                ||(packet[offset+7]&0x80)==0||(packet[offset+8]&0xff)<5) return -1L;
        return ((long)(packet[offset+9]&0x0e)<<29)
                |((long)(packet[offset+10]&0xff)<<22)
                |((long)(packet[offset+11]&0xfe)<<14)
                |((long)(packet[offset+12]&0xff)<<7)
                |((long)(packet[offset+13]&0xfe)>>1);
    }

    private static long relativePtsMillis(long pts,long firstPts) {
        if(pts<0L||firstPts<0L) return -1L;
        long wrap=1L<<33;
        return ((pts-firstPts+wrap)%wrap)/90L;
    }

    private static void addKeyframeIfPresent(List<Keyframe> list,ByteArrayOutputStreamPes pes,
            long offset,long pts,long firstPts,int streamType) {
        if(pes==null||list.size()>=MAX_INDEX_ENTRIES
                ||!containsRandomAccessPicture(pes,streamType)) return;
        long time=relativePtsMillis(pts,firstPts);
        if(time<0L||offset<0L) return;
        if(!list.isEmpty()&&list.get(list.size()-1).offset==offset) return;
        list.add(new Keyframe(offset,time));
    }

    private static boolean containsRandomAccessPicture(ByteArrayOutputStreamPes pes,int streamType) {
        if(pes==null||pes.size()<10) return false;
        byte[] data=pes.buffer(); int length=pes.size(),start=9;
        if(length>8) start=Math.min(length,9+(data[8]&0xff));
        if(start>=length) return false;
        for(int i=start;i+5<length;i++) {
            if((streamType==0x01||streamType==0x02)&&data[i]==0&&data[i+1]==0
                    &&data[i+2]==1&&data[i+3]==0&&((data[i+5]>>3)&7)==1) return true;
            if(streamType==0x10&&data[i]==0&&data[i+1]==0&&data[i+2]==1
                    &&(data[i+3]&0xff)==0xb6&&((data[i+4]>>6)&3)==0) return true;
            int nal=-1;
            if(data[i]==0&&data[i+1]==0&&data[i+2]==1) nal=i+3;
            else if(data[i]==0&&data[i+1]==0&&data[i+2]==0&&data[i+3]==1) nal=i+4;
            if(nal<0||nal>=length) continue;
            int first=data[nal]&0xff;
            if(streamType==0x1b&&(first&0x1f)==5) return true;
            if(streamType==0x24) { int type=(first>>1)&0x3f; if(type>=16&&type<=21)return true; }
        }
        return false;
    }

    private static final class ByteArrayOutputStreamPes {
        private byte[] bytes=new byte[8192]; private int size;
        void write(byte[] source,int offset,int length) {
            if(length<=0||size>=2*1024*1024)return;
            int accepted=Math.min(length,2*1024*1024-size);
            ensureCapacity(size+accepted);
            System.arraycopy(source,offset,bytes,size,accepted); size+=accepted;
        }
        int size(){return size;}
        byte[] buffer(){return bytes;}
        private void ensureCapacity(int required) {
            if(required<=bytes.length)return;
            int capacity=bytes.length;
            while(capacity<required&&capacity<2*1024*1024) capacity=Math.min(2*1024*1024,capacity*2);
            if(capacity<=bytes.length)return;
            byte[] grown=new byte[capacity]; System.arraycopy(bytes,0,grown,0,size); bytes=grown;
        }
    }

}
