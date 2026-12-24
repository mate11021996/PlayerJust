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
            if (!hasKeyframeIndex()) return -1L;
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
        final int audioPidCount;
        final long packetsScanned;
        final String reason;

        IndexResult(String codec, List<Keyframe> keyframes, long syncOffset, byte[] rangePrefix,
                    int pmtPid, int videoPid, int streamType, int audioPidCount,
                    long packetsScanned, String reason) {
            this.codec=codec; this.keyframes=keyframes; this.syncOffset=syncOffset;
            this.rangePrefix=rangePrefix; this.pmtPid=pmtPid; this.videoPid=videoPid;
            this.streamType=streamType; this.audioPidCount=audioPidCount;
            this.packetsScanned=packetsScanned; this.reason=reason;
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
        evictFor(capture.bytes);
        if (!capture.tempFile.renameTo(destination)) {
            copyFile(capture.tempFile, destination);
            //noinspection ResultOfMethodCallIgnored
            capture.tempFile.delete();
        }

        IndexResult index = indexTransportStream(destination);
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
     * Indexes MPEG-TS random-access pictures. Supports non-zero TS start offsets
     * and PSI sections spanning multiple 188-byte transport packets.
     */
    private static IndexResult indexTransportStream(File file) {
        List<Keyframe> keyframes = new ArrayList<>();
        long syncOffset = findTransportStreamSyncOffset(file);
        if (syncOffset < 0L) return new IndexResult("UNKNOWN", keyframes, -1L, null,
                -1, -1, -1, 0, 0L, "TS_SYNC_NOT_FOUND");

        PsiSectionAssembler patAssembler = new PsiSectionAssembler();
        PsiSectionAssembler pmtAssembler = new PsiSectionAssembler();
        List<byte[]> patPackets = new ArrayList<>();
        List<byte[]> pmtPackets = new ArrayList<>();
        byte[] rangePrefix = null;
        int pmtPid = -1, videoPid = -1, streamType = -1, audioPidCount = 0;
        String codec = "UNKNOWN";
        boolean patFound = false, pmtFound = false, pmtSeen = false;
        long firstPts = -1L, pesOffset = -1L, pesPts = -1L, packetsScanned = 0L;
        ByteArrayOutputStreamPes pes = null;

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

                if (pid == 0 && !patFound) {
                    if (patPackets.size() < 8) patPackets.add(packet.clone());
                    for (byte[] section : patAssembler.consume(packet, payloadOffset, payloadStart)) {
                        int foundPid = parsePatPmtPid(section);
                        if (foundPid >= 0) { pmtPid = foundPid; patFound = true; break; }
                    }
                } else if (pmtPid >= 0 && pid == pmtPid && !pmtFound) {
                    if (pmtPackets.size() < 16) pmtPackets.add(packet.clone());
                    for (byte[] section : pmtAssembler.consume(packet, payloadOffset, payloadStart)) {
                        PmtInfo info = parsePmtVideoStream(section);
                        if (info == null) continue;
                        pmtSeen = true;
                        audioPidCount = Math.max(audioPidCount, info.audioPidCount);
                        if (info.videoPid >= 0) {
                            videoPid = info.videoPid; streamType = info.streamType; codec = info.codec;
                            pmtFound = true;
                            rangePrefix = concatenatePackets(patPackets, pmtPackets);
                            break;
                        }
                    }
                }

                if (videoPid >= 0 && pid == videoPid) {
                    int payloadLength = TS_PACKET_SIZE - payloadOffset;
                    if (payloadStart) {
                        addKeyframeIfPresent(keyframes,pes,pesOffset,pesPts,firstPts,streamType);
                        pes = new ByteArrayOutputStreamPes();
                        pesOffset = offset;
                        pesPts = -1L;
                        if (payloadLength > 0) pes.write(packet,payloadOffset,payloadLength);
                        pesPts = parsePesPts(pes.buffer(),0,pes.size());
                        if (firstPts < 0L && pesPts >= 0L) firstPts = pesPts;
                    } else if (pes != null && payloadLength > 0) {
                        pes.write(packet,payloadOffset,payloadLength);
                        if (pesPts < 0L) {
                            pesPts = parsePesPts(pes.buffer(),0,pes.size());
                            if (firstPts < 0L && pesPts >= 0L) firstPts = pesPts;
                        }
                    }
                }
                offset += TS_PACKET_SIZE;
            }
            addKeyframeIfPresent(keyframes,pes,pesOffset,pesPts,firstPts,streamType);
        } catch (IOException error) {
            HlsDiagnostics.log("CATCHUP_60S_INDEX_SCAN_ERROR reason=" + error.getClass().getSimpleName());
            return new IndexResult("UNKNOWN",new ArrayList<>(),syncOffset,null,
                    pmtPid,videoPid,streamType,audioPidCount,packetsScanned,"INDEX_IO_ERROR");
        }

        String reason;
        if (!patFound) reason="PAT_NOT_FOUND";
        else if (pmtPid<0 || !pmtSeen) reason="PMT_NOT_FOUND";
        else if (videoPid<0 || !isSupportedVideoCodec(codec)) reason="NO_SUPPORTED_VIDEO_STREAM";
        else if (keyframes.size()<2) reason=keyframes.isEmpty()?"NO_RANDOM_ACCESS_PICTURES":"ONLY_ONE_RANDOM_ACCESS_PICTURE";
        else if (rangePrefix==null || rangePrefix.length==0) reason="PAT_PMT_PREFIX_NOT_AVAILABLE";
        else reason="OK";

        if (!"OK".equals(reason)) {
            HlsDiagnostics.log("CATCHUP_60S_INDEX_SCAN_DETAIL reason="+reason
                    +" syncOffset="+syncOffset+" patFound="+patFound+" pmtPid="+pmtPid
                    +" pmtSeen="+pmtSeen+" videoPid="+videoPid+" streamType="+streamType
                    +" codec="+codec+" keyframes="+keyframes.size()+" packetsScanned="+packetsScanned);
        }
        return new IndexResult(codec,keyframes,syncOffset,rangePrefix,pmtPid,videoPid,
                streamType,audioPidCount,packetsScanned,reason);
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
        List<byte[]> consume(byte[] packet,int payloadOffset,boolean payloadStart) {
            List<byte[]> out=new ArrayList<>();
            if(payloadOffset<0||payloadOffset>=TS_PACKET_SIZE) return out;
            if(payloadStart) {
                int pointer=packet[payloadOffset++]&0xff;
                int pointerEnd=Math.min(TS_PACKET_SIZE,payloadOffset+pointer);
                if(size>0&&pointer>0) append(packet,payloadOffset,pointerEnd,out,false);
                size=0;
                append(packet,pointerEnd,TS_PACKET_SIZE,out,true);
            } else if(size>0) append(packet,payloadOffset,TS_PACKET_SIZE,out,false);
            return out;
        }
        private void append(byte[] source,int start,int end,List<byte[]> out,boolean allowNext) {
            int p=start;
            while(p<end) {
                if(size==0&&(source[p]&0xff)==0xff) return;
                int needed;
                if(size<3) needed=3-size;
                else {
                    int total=3+(((partial[1]&0x0f)<<8)|(partial[2]&0xff));
                    if(total<8||total>partial.length) { size=0; if(!allowNext)return; p++; continue; }
                    needed=total-size;
                }
                int n=Math.min(needed,end-p);
                System.arraycopy(source,p,partial,size,n); size+=n; p+=n;
                if(size<3) return;
                int total=3+(((partial[1]&0x0f)<<8)|(partial[2]&0xff));
                if(total<8||total>partial.length) { size=0; if(!allowNext)return; continue; }
                if(size==total) {
                    byte[] section=new byte[size]; System.arraycopy(partial,0,section,0,size);
                    out.add(section); size=0; if(!allowNext)return;
                } else return;
            }
        }
    }

    private static final class PmtInfo {
        final int streamType,videoPid,audioPidCount;
        final String codec;
        PmtInfo(int streamType,int videoPid,String codec,int audioPidCount) {
            this.streamType=streamType; this.videoPid=videoPid; this.codec=codec;
            this.audioPidCount=audioPidCount;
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
        int videoPid=-1,videoType=-1,audioCount=0;
        String codec="UNKNOWN";
        while(p+5<=end) {
            int type=section[p]&0xff;
            int elementaryPid=((section[p+1]&0x1f)<<8)|(section[p+2]&0xff);
            int infoLength=((section[p+3]&0x0f)<<8)|(section[p+4]&0xff);
            int descStart=p+5,descEnd=Math.min(end,descStart+infoLength);
            String candidate=codecForStreamType(type);
            if("UNKNOWN".equals(candidate)) candidate=parseVideoCodecDescriptor(section,descStart,descEnd);
            if(videoPid<0&&!"UNKNOWN".equals(candidate)) {
                videoPid=elementaryPid;
                videoType="H264".equals(candidate)?0x1b
                        :"HEVC".equals(candidate)?0x24:type;
                codec=candidate;
            } else if(isAudioStreamType(type,section,descStart,descEnd)) audioCount++;
            p=descEnd;
        }
        return new PmtInfo(videoType,videoPid,codec,audioCount);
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
