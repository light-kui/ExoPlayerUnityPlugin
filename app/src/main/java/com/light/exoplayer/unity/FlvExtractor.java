package com.light.exoplayer.unity;

import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.container.NalUnitUtil;
import androidx.media3.extractor.AacUtil;
import androidx.media3.extractor.AvcConfig;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.HevcConfig;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;

import java.io.EOFException;
import java.io.IOException;
import java.util.Collections;

@UnstableApi
public final class FlvExtractor implements Extractor {
    private static final String TAG = "FlvStartDiag";

    private static final int FLV_HEADER_SIZE = 9;
    private static final int FLV_TAG_HEADER_SIZE = 11;
    private static final int TAG_TYPE_AUDIO = 8;
    private static final int TAG_TYPE_VIDEO = 9;

    private static final int STATE_READING_FLV_HEADER = 1;
    private static final int STATE_SKIPPING_TO_TAG_HEADER = 2;
    private static final int STATE_READING_TAG_HEADER = 3;
    private static final int STATE_READING_TAG_DATA = 4;

    private static final int[] AUDIO_SAMPLING_RATES = {5512, 11025, 22050, 44100};

    private final ParsableByteArray scratch = new ParsableByteArray(4);
    private final ParsableByteArray headerBuffer = new ParsableByteArray(FLV_HEADER_SIZE);
    private final ParsableByteArray tagHeaderBuffer = new ParsableByteArray(FLV_TAG_HEADER_SIZE);
    private final ParsableByteArray tagData = new ParsableByteArray();
    private final ParsableByteArray nalStartCode = new ParsableByteArray(NalUnitUtil.NAL_START_CODE);
    private final ParsableByteArray nalLength = new ParsableByteArray(4);

    private ExtractorOutput extractorOutput;
    private TrackOutput videoTrackOutput;
    private TrackOutput audioTrackOutput;
    private int state = STATE_READING_FLV_HEADER;
    private int bytesToNextTagHeader;
    private int tagType;
    private int tagDataSize;
    private long tagTimestampUs;
    private int nalUnitLengthFieldLength;
    private boolean hasOutputVideoFormat;
    private boolean hasOutputAudioFormat;
    private boolean outputSeekMap;
    private boolean tracksEnded;
    private int tagsReadSinceStart;
    private int videoSamplesWritten;
    private int audioSamplesWritten;
    private byte[] hevcCsd0;

    @Override
    public boolean sniff(ExtractorInput input) throws IOException {
        input.peekFully(scratch.getData(), 0, 3);
        scratch.setPosition(0);
        if (scratch.readUnsignedInt24() != 0x464c56) return false; // "FLV"
        input.peekFully(scratch.getData(), 0, 2);
        scratch.setPosition(0);
        if ((scratch.readUnsignedShort() & 0xFA) != 0) return false;
        input.peekFully(scratch.getData(), 0, 4);
        scratch.setPosition(0);
        int dataOffset = scratch.readInt();
        input.resetPeekPosition();
        input.advancePeekPosition(dataOffset);
        input.peekFully(scratch.getData(), 0, 4);
        scratch.setPosition(0);
        return scratch.readInt() == 0;
    }

    @Override
    public void init(ExtractorOutput output) {
        this.extractorOutput = output;
    }

    @Override
    public void seek(long position, long timeUs) {
        if (position == 0) {
            state = STATE_READING_FLV_HEADER;
            bytesToNextTagHeader = 0;
        } else {
            state = STATE_READING_TAG_HEADER;
        }
    }

    @Override
    public void release() {
    }

    @Override
    public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
        while (true) {
            switch (state) {
                case STATE_READING_FLV_HEADER:
                    if (!readFlvHeader(input)) {
                        Log.e(TAG, "EOF at FLV_HEADER, pos=" + input.getPosition());
                        return RESULT_END_OF_INPUT;
                    }
                    break;
                case STATE_SKIPPING_TO_TAG_HEADER:
                    if (!skipSafely(input, bytesToNextTagHeader)) {
                        Log.e(TAG, "EOF at SKIP_TAG_HEADER, skip=" + bytesToNextTagHeader
                                + ", tagsRead=" + tagsReadSinceStart
                                + ", vSamples=" + videoSamplesWritten + ", aSamples=" + audioSamplesWritten);
                        return RESULT_END_OF_INPUT;
                    }
                    bytesToNextTagHeader = 0;
                    state = STATE_READING_TAG_HEADER;
                    break;
                case STATE_READING_TAG_HEADER:
                    if (!readTagHeader(input)) {
                        Log.e(TAG, "EOF at TAG_HEADER, tagsRead=" + tagsReadSinceStart
                                + ", vSamples=" + videoSamplesWritten + ", aSamples=" + audioSamplesWritten);
                        return RESULT_END_OF_INPUT;
                    }
                    break;
                case STATE_READING_TAG_DATA:
                    if (readTagData(input)) return RESULT_CONTINUE;
                    break;
            }
        }
    }

    private boolean skipSafely(ExtractorInput input, int bytesToSkip) throws IOException {
        if (bytesToSkip <= 0) return true;
        try {
            input.skipFully(bytesToSkip);
            return true;
        } catch (EOFException e) {
            return false;
        }
    }

    private boolean readFlvHeader(ExtractorInput input) throws IOException {
        if (!input.readFully(headerBuffer.getData(), 0, FLV_HEADER_SIZE, true)) return false;
        headerBuffer.setPosition(0);
        headerBuffer.skipBytes(4); // 跳过 "FLV"(3) + version(1)
        int flags = headerBuffer.readUnsignedByte();
        int dataOffset = headerBuffer.readInt();
        bytesToNextTagHeader = dataOffset - FLV_HEADER_SIZE + 4;
        Log.i(TAG, String.format("FLV_HEADER flags=0x%02X (hasAudio=%b, hasVideo=%b), offset=%d",
                flags, (flags & 0x04) != 0, (flags & 0x01) != 0, dataOffset));
        state = STATE_SKIPPING_TO_TAG_HEADER;
        return true;
    }

    private boolean readTagHeader(ExtractorInput input) throws IOException {
        if (!input.readFully(tagHeaderBuffer.getData(), 0, FLV_TAG_HEADER_SIZE, true)) return false;
        tagHeaderBuffer.setPosition(0);
        tagType = tagHeaderBuffer.readUnsignedByte();
        tagDataSize = tagHeaderBuffer.readUnsignedInt24();
        tagTimestampUs = tagHeaderBuffer.readUnsignedInt24();
        tagTimestampUs = ((tagHeaderBuffer.readUnsignedByte() << 24) | tagTimestampUs) * 1000L;
        tagHeaderBuffer.skipBytes(3);
        state = STATE_READING_TAG_DATA;
        return true;
    }

    private boolean readTagData(ExtractorInput input) throws IOException {
        boolean wasConsumed = false;
        tagsReadSinceStart++;

        if (tagType == TAG_TYPE_AUDIO && tagDataSize > 0) {
            ParsableByteArray data = prepareTagData(input);
            if (data != null) {
                wasConsumed = parseAudio(data, tagTimestampUs);
            } else {
                Log.e(TAG, "EOF reading AUDIO tag #" + tagsReadSinceStart + ", size=" + tagDataSize);
            }
        } else if (tagType == TAG_TYPE_VIDEO && tagDataSize > 0) {
            ParsableByteArray data = prepareTagData(input);
            if (data != null) {
                wasConsumed = parseVideo(data, tagTimestampUs);
            } else {
                Log.e(TAG, "EOF reading VIDEO tag #" + tagsReadSinceStart + ", size=" + tagDataSize);
            }
        } else {
            skipSafely(input, tagDataSize);
        }

        // 仅在起播阶段（前 15 个 Tag 或尚未完成轨道/首帧准备前）记录 Tag 序列
        if (tagsReadSinceStart <= 15 && (videoSamplesWritten == 0 || audioSamplesWritten == 0)) {
            Log.d(TAG, "Tag #" + tagsReadSinceStart + ": type=" + tagType + ", size=" + tagDataSize
                    + ", tsUs=" + tagTimestampUs + ", consumed=" + wasConsumed
                    + ", vFmt=" + hasOutputVideoFormat + ", aFmt=" + hasOutputAudioFormat
                    + ", tracksEnded=" + tracksEnded);
        }

        if (!tracksEnded) {
            boolean bothReady = hasOutputAudioFormat && hasOutputVideoFormat;
            boolean videoOnlyReady = hasOutputVideoFormat && tagsReadSinceStart >= 5;
            boolean fallbackReady = tagsReadSinceStart >= 15;
            if (bothReady || videoOnlyReady || fallbackReady) {
                Log.w(TAG, "endTracks() at tag #" + tagsReadSinceStart
                        + " [both=" + bothReady + ", vOnly=" + videoOnlyReady + ", fallback=" + fallbackReady
                        + ", vFmt=" + hasOutputVideoFormat + ", aFmt=" + hasOutputAudioFormat + "]");
                extractorOutput.endTracks();
                tracksEnded = true;
            }
        }

        if (!outputSeekMap && tracksEnded) {
            extractorOutput.seekMap(new SeekMap.Unseekable(C.TIME_UNSET));
            outputSeekMap = true;
        }

        bytesToNextTagHeader = 4;
        state = STATE_SKIPPING_TO_TAG_HEADER;
        return wasConsumed;
    }

    private ParsableByteArray prepareTagData(ExtractorInput input) throws IOException {
        if (tagDataSize > tagData.capacity()) {
            tagData.reset(new byte[Math.max(tagData.capacity() * 2, tagDataSize)], 0);
        } else {
            tagData.setPosition(0);
        }
        tagData.setLimit(tagDataSize);
        if (!input.readFully(tagData.getData(), 0, tagDataSize, true)) {
            return null;
        }
        return tagData;
    }

    private boolean parseAudio(ParsableByteArray data, long timeUs) throws IOException {
        if (data.bytesLeft() < 1) return false;
        int header = data.readUnsignedByte();
        int format = (header >> 4) & 0x0F;
        if (format == 10) { // AAC
            if (data.bytesLeft() < 1) return false;
            int packetType = data.readUnsignedByte();
            if (packetType == 0 && !hasOutputAudioFormat) {
                if (tracksEnded && audioTrackOutput == null) {
                    Log.e(TAG, "DROP Audio AAC Config (tracksEnded=true) at tag #" + tagsReadSinceStart);
                    return false;
                }
                if (audioTrackOutput == null) {
                    audioTrackOutput = extractorOutput.track(TAG_TYPE_AUDIO, C.TRACK_TYPE_AUDIO);
                }
                byte[] audioSpecConfig = new byte[data.bytesLeft()];
                data.readBytes(audioSpecConfig, 0, audioSpecConfig.length);
                AacUtil.Config aacConfig = AacUtil.parseAudioSpecificConfig(audioSpecConfig);
                Format fmt = new Format.Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_AAC)
                        .setCodecs(aacConfig.codecs)
                        .setChannelCount(aacConfig.channelCount)
                        .setSampleRate(aacConfig.sampleRateHz)
                        .setInitializationData(Collections.singletonList(audioSpecConfig))
                        .build();
                audioTrackOutput.format(fmt);
                hasOutputAudioFormat = true;
                Log.i(TAG, "Audio AAC Format ready at tag #" + tagsReadSinceStart
                        + ": " + aacConfig.sampleRateHz + "Hz, ch=" + aacConfig.channelCount);
                return true;
            } else if (packetType == 1 && hasOutputAudioFormat && audioTrackOutput != null) {
                int bytesToWrite = data.bytesLeft();
                if (bytesToWrite > 0) {
                    audioTrackOutput.sampleData(data, bytesToWrite);
                    audioTrackOutput.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, bytesToWrite, 0, null);
                    audioSamplesWritten++;
                    return true;
                }
            } else if (audioSamplesWritten == 0) {
                Log.w(TAG, "Audio AAC skipped at tag #" + tagsReadSinceStart
                        + ": pktType=" + packetType + ", aFmt=" + hasOutputAudioFormat);
            }
        } else if (format == 2) { // MP3 兼容
            if (!hasOutputAudioFormat) {
                if (tracksEnded && audioTrackOutput == null) {
                    Log.e(TAG, "DROP Audio MP3 Format (tracksEnded=true) at tag #" + tagsReadSinceStart);
                    return false;
                }
                if (audioTrackOutput == null) {
                    audioTrackOutput = extractorOutput.track(TAG_TYPE_AUDIO, C.TRACK_TYPE_AUDIO);
                }
                int sampleRateIndex = (header >> 2) & 0x03;
                int sampleRate = AUDIO_SAMPLING_RATES[sampleRateIndex];
                int channels = (header & 0x01) == 1 ? 2 : 1;
                Format fmt = new Format.Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_MPEG)
                        .setChannelCount(channels)
                        .setSampleRate(sampleRate)
                        .build();
                audioTrackOutput.format(fmt);
                hasOutputAudioFormat = true;
            }
            int bytesToWrite = data.bytesLeft();
            if (bytesToWrite > 0 && audioTrackOutput != null) {
                audioTrackOutput.sampleData(data, bytesToWrite);
                audioTrackOutput.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, bytesToWrite, 0, null);
                audioSamplesWritten++;
                return true;
            }
        } else if (audioSamplesWritten == 0) {
            Log.w(TAG, String.format("Unsupported audio format=%d (hdr=0x%02X) at tag #%d",
                    format, header, tagsReadSinceStart));
        }
        return false;
    }

    private boolean parseVideo(ParsableByteArray data, long timeUs) throws IOException {
        if (data.bytesLeft() < 2) return false;
        int header = data.readUnsignedByte();
        boolean isExHeader = (header & 0x80) != 0; // 兼容 Enhanced RTMP/FLV 扩展头
        int frameType;
        int codecId;
        int packetType;
        int compositionTimeMs = 0;
        if (!isExHeader) {
            frameType = (header >> 4) & 0x0F;
            codecId = header & 0x0F;
            if (codecId != 7 && codecId != 12) { // 7=AVC(H.264), 12=HEVC(H.265)
                Log.e(TAG, String.format("Unsupported video codecId=%d (hdr=0x%02X) at tag #%d",
                        codecId, header, tagsReadSinceStart));
                return false;
            }
            if (data.bytesLeft() < 4) return false;
            packetType = data.readUnsignedByte();
            compositionTimeMs = data.readInt24();
        } else {
            // Enhanced FLV 扩展头解析 (OBS 29+ 等推流工具标准)
            frameType = (header >> 4) & 0x07;
            int exPacketType = header & 0x0F;
            if (data.bytesLeft() < 4) return false;
            int fourCC = data.readInt();
            if (fourCC == 0x68766331) { // "hvc1"
                codecId = 12;
            } else if (fourCC == 0x61766331) { // "avc1"
                codecId = 7;
            } else {
                Log.e(TAG, String.format("Unsupported ExFLV fourCC=0x%08X (hdr=0x%02X) at tag #%d",
                        fourCC, header, tagsReadSinceStart));
                return false;
            }
            if (exPacketType == 0) {
                packetType = 0; // SequenceStart
            } else if (exPacketType == 1) {
                packetType = 1; // CodedFrames (含 3 字节 compositionTime)
                if (data.bytesLeft() < 3) return false;
                compositionTimeMs = data.readInt24();
            } else if (exPacketType == 3) {
                packetType = 1; // CodedFramesX (无 compositionTime，默认为 0)
            } else {
                Log.e(TAG, String.format("Unsupported ExFLV exPktType=%d (hdr=0x%02X) at tag #%d",
                        exPacketType, header, tagsReadSinceStart));
                return false;
            }
        }
        long ptsUs = timeUs + compositionTimeMs * 1000L;
        if (packetType == 0) {
            if (tracksEnded && videoTrackOutput == null) {
                Log.e(TAG, "DROP Video SequenceStart (tracksEnded=true) at tag #" + tagsReadSinceStart);
                return false;
            }
            if (videoTrackOutput == null) {
                videoTrackOutput = extractorOutput.track(TAG_TYPE_VIDEO, C.TRACK_TYPE_VIDEO);
            }
            ParsableByteArray videoSequence = new ParsableByteArray(new byte[data.bytesLeft()]);
            data.readBytes(videoSequence.getData(), 0, videoSequence.bytesLeft());
            if (codecId == 7) {
                AvcConfig avcConfig = AvcConfig.parse(videoSequence);
                nalUnitLengthFieldLength = avcConfig.nalUnitLengthFieldLength;
                hevcCsd0 = null;
                Format fmt = new Format.Builder()
                        .setSampleMimeType(MimeTypes.VIDEO_H264)
                        .setCodecs(avcConfig.codecs)
                        .setWidth(avcConfig.width)
                        .setHeight(avcConfig.height)
                        .setPixelWidthHeightRatio(avcConfig.pixelWidthHeightRatio)
                        .setInitializationData(avcConfig.initializationData)
                        .build();
                videoTrackOutput.format(fmt);
                Log.i(TAG, "Video AVC Format ready at tag #" + tagsReadSinceStart + ": "
                        + avcConfig.width + "x" + avcConfig.height + ", nalLenSize=" + nalUnitLengthFieldLength);
            } else { // codecId == 12 (HEVC / H.265)
                HevcConfig hevcConfig = HevcConfig.parse(videoSequence);
                nalUnitLengthFieldLength = hevcConfig.nalUnitLengthFieldLength;
                if (hevcConfig.initializationData != null && !hevcConfig.initializationData.isEmpty()) {
                    hevcCsd0 = hevcConfig.initializationData.get(0);
                }
                Format fmt = new Format.Builder()
                        .setSampleMimeType(MimeTypes.VIDEO_H265)
                        .setCodecs(hevcConfig.codecs)
                        .setWidth(hevcConfig.width)
                        .setHeight(hevcConfig.height)
                        .setPixelWidthHeightRatio(hevcConfig.pixelWidthHeightRatio)
                        .setInitializationData(hevcConfig.initializationData)
                        .build();
                videoTrackOutput.format(fmt);
                Log.i(TAG, "Video HEVC Format ready at tag #" + tagsReadSinceStart + ": "
                        + hevcConfig.width + "x" + hevcConfig.height
                        + ", codecs=" + hevcConfig.codecs
                        + ", nalLenSize=" + nalUnitLengthFieldLength
                        + ", isExHeader=" + isExHeader);
            }
            hasOutputVideoFormat = true;
            return true;
        } else if (packetType == 1 && hasOutputVideoFormat && videoTrackOutput != null) {
            byte[] nalLengthData = nalLength.getData();
            nalLengthData[0] = 0;
            nalLengthData[1] = 0;
            nalLengthData[2] = 0;
            int nalUnitLengthFieldLengthDiff = 4 - nalUnitLengthFieldLength;
            int bytesWritten = 0;
            boolean hasPrependedCsd = false;
            int naluIdx = 0;
            while (data.bytesLeft() >= nalUnitLengthFieldLength) {
                data.readBytes(nalLength.getData(), nalUnitLengthFieldLengthDiff, nalUnitLengthFieldLength);
                nalLength.setPosition(0);
                int bytesToWrite = nalLength.readUnsignedIntToInt();
                if (bytesToWrite <= 0 || bytesToWrite > data.bytesLeft()) {
                    int pos = data.getPosition();
                    byte[] raw = data.getData();
                    String peekHex = (data.bytesLeft() >= 4)
                            ? String.format("%02X %02X %02X %02X", raw[pos], raw[pos + 1], raw[pos + 2], raw[pos + 3])
                            : "short";
                    Log.e(TAG, "NALU invalid at tag #" + tagsReadSinceStart + " (idx=" + naluIdx
                            + "): bytesToWrite=" + bytesToWrite + ", left=" + data.bytesLeft()
                            + ", nalLenSize=" + nalUnitLengthFieldLength + ", next4=[" + peekHex + "]");
                    break;
                }
                naluIdx++;
                if (codecId == 12) {
                    int nalUnitType = (data.getData()[data.getPosition()] >> 1) & 0x3F;
                    // 过滤易干扰高通硬解状态机的 AUD(35) / EOS(36) / EOB(37) 单元
                    if (nalUnitType == 35 || nalUnitType == 36 || nalUnitType == 37) {
                        data.skipBytes(bytesToWrite);
                        continue;
                    }
                    // 关键帧前自动补发一次 VPS/SPS/PPS，防止部分非标 FLV 缺参数集导致硬解异常
                    if (nalUnitType == 32) {
                        hasPrependedCsd = true;
                    } else if (frameType == 1 && !hasPrependedCsd && hevcCsd0 != null && nalUnitType <= 31) {
                        ParsableByteArray csdBuf = new ParsableByteArray(hevcCsd0);
                        videoTrackOutput.sampleData(csdBuf, hevcCsd0.length);
                        bytesWritten += hevcCsd0.length;
                        hasPrependedCsd = true;
                    }
                }
                nalStartCode.setPosition(0);
                videoTrackOutput.sampleData(nalStartCode, 4);
                bytesWritten += 4;
                videoTrackOutput.sampleData(data, bytesToWrite);
                bytesWritten += bytesToWrite;
            }
            if (bytesWritten > 0) {
                int bufferFlags = frameType == 1 ? C.BUFFER_FLAG_KEY_FRAME : 0;
                videoTrackOutput.sampleMetadata(ptsUs, bufferFlags, bytesWritten, 0, null);
                videoSamplesWritten++;
                if (videoSamplesWritten == 1) {
                    Log.i(TAG, "First Video Sample written at tag #" + tagsReadSinceStart
                            + ": frameType=" + frameType + ", ptsUs=" + ptsUs + ", bytes=" + bytesWritten);
                }
                return true;
            } else {
                Log.e(TAG, "Video packet 0 bytesWritten at tag #" + tagsReadSinceStart
                        + ": frameType=" + frameType + ", isExHeader=" + isExHeader);
            }
        } else if (videoSamplesWritten == 0) {
            Log.w(TAG, "Video packet skipped at tag #" + tagsReadSinceStart
                    + ": pktType=" + packetType + ", vFmt=" + hasOutputVideoFormat);
        }
        return false;
    }
}
