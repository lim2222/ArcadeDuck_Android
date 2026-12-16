// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Wire format shared by the Remote Play host and viewer.
 *
 * <p>TCP carries newline-delimited JSON for discovery/pairing/control. Media and
 * input travel over UDP with the compact binary headers below.
 */
public final class RemotePlayProtocol {
    private RemotePlayProtocol() {}

    public static final int VERSION = 1;
    public static final int DEFAULT_PORT = 38434;
    public static final String SERVICE_TYPE = "_arcadeduckrp._tcp";

    // TCP JSON message types.
    public static final String MSG_HELLO = "hello";
    public static final String MSG_ACCEPT = "accept";
    public static final String MSG_BYE = "bye";
    public static final String MSG_KEYFRAME = "keyframe";
    public static final String MSG_PING = "ping";
    public static final String MSG_PONG = "pong";
    public static final String MSG_STATS = "stats";
    public static final String MSG_KEY = "key";
    public static final String MSG_AXES = "axes";
    public static final String MSG_PAD = "pad";
    public static final String MSG_PAD_AXIS = "paxis";
    public static final String MSG_POINTER = "pointer";

    // UDP packet types.
    public static final int PACKET_VIDEO = 1;
    public static final int PACKET_AUDIO = 2;
    public static final int PACKET_INPUT = 3;
    public static final int PACKET_RUMBLE = 4;

    public static final int VIDEO_HEADER_SIZE = 20;
    public static final int INPUT_STATE_SIZE = 7;
    public static final int INPUT_HEADER_SIZE = 8;
    public static final int AUDIO_HEADER_SIZE = 12;
    public static final int RUMBLE_PACKET_SIZE = 8;
    public static final int MAX_UDP_PAYLOAD = 1200;
    public static final int MAX_INPUT_REDUNDANCY = 4;

    public static final int VIDEO_FLAG_KEYFRAME = 1;
    public static final int VIDEO_FLAG_CODEC_CONFIG = 2;

    // UDP broadcast discovery: mDNS does not traverse every network (e.g. a phone hotspot),
    // so the viewer can broadcast a magic probe and the host answers with its port.
    public static final byte[] DISCOVERY_MAGIC = {'A', 'D', 'U', 'C', 'K', 'R', 'P', '1'};
    public static final int DISCOVERY_REPLY_SIZE = DISCOVERY_MAGIC.length + 2;

    public static ByteBuffer encodeDiscoveryProbe() {
        return ByteBuffer.wrap(DISCOVERY_MAGIC);
    }

    public static ByteBuffer encodeDiscoveryReply(int port) {
        final ByteBuffer buffer = ByteBuffer.allocate(DISCOVERY_REPLY_SIZE).order(ByteOrder.BIG_ENDIAN);
        buffer.put(DISCOVERY_MAGIC);
        buffer.putShort((short) port);
        buffer.flip();
        return buffer;
    }

    /** Returns the host port from a reply, or -1 if the packet is not a discovery reply. */
    public static int decodeDiscoveryReply(byte[] data, int length) {
        if (length < DISCOVERY_REPLY_SIZE)
            return -1;
        for (int i = 0; i < DISCOVERY_MAGIC.length; i++) {
            if (data[i] != DISCOVERY_MAGIC[i])
                return -1;
        }
        return ((data[DISCOVERY_MAGIC.length] & 0xFF) << 8) | (data[DISCOVERY_MAGIC.length + 1] & 0xFF);
    }

    /** One fragment of an H.264 access unit. */
    public static final class VideoHeader {
        public int flags;
        public int sequence;
        public int frameNumber;
        public int fragmentIndex;
        public int fragmentCount;
        public int timestampMs;

        public boolean isKeyframe() {
            return (flags & VIDEO_FLAG_KEYFRAME) != 0;
        }

        public boolean isCodecConfig() {
            return (flags & VIDEO_FLAG_CODEC_CONFIG) != 0;
        }
    }

    /** Player 2's pad state; sticks and triggers are the DualShock's 0..255 range. */
    public static final class PadState {
        public int buttons;
        public int lx = 128;
        public int ly = 128;
        public int rx = 128;
        public int ry = 128;
        public int l2;
        public int r2;

        public PadState copy() {
            final PadState copy = new PadState();
            copy.buttons = buttons;
            copy.lx = lx;
            copy.ly = ly;
            copy.rx = rx;
            copy.ry = ry;
            copy.l2 = l2;
            copy.r2 = r2;
            return copy;
        }
    }

    public static ByteBuffer encodeVideoHeader(VideoHeader header, int payload_size) {
        final ByteBuffer buffer = ByteBuffer.allocate(VIDEO_HEADER_SIZE + payload_size).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) VERSION);
        buffer.put((byte) PACKET_VIDEO);
        buffer.putShort((short) header.flags);
        buffer.putInt(header.sequence);
        buffer.putInt(header.frameNumber);
        buffer.putShort((short) header.fragmentIndex);
        buffer.putShort((short) header.fragmentCount);
        buffer.putInt(header.timestampMs);
        return buffer;
    }

    public static VideoHeader decodeVideoHeader(ByteBuffer packet) {
        final ByteBuffer buffer = packet.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        if (buffer.remaining() < VIDEO_HEADER_SIZE || (buffer.get() & 0xFF) != VERSION ||
            (buffer.get() & 0xFF) != PACKET_VIDEO) {
            return null;
        }

        final VideoHeader header = new VideoHeader();
        header.flags = buffer.getShort() & 0xFFFF;
        header.sequence = buffer.getInt();
        header.frameNumber = buffer.getInt();
        header.fragmentIndex = buffer.getShort() & 0xFFFF;
        header.fragmentCount = buffer.getShort() & 0xFFFF;
        header.timestampMs = buffer.getInt();
        if (header.fragmentCount == 0 || header.fragmentIndex >= header.fragmentCount)
            return null;
        return header;
    }

    public static ByteBuffer encodeInput(int sequence, PadState[] redundancy) {
        final int count = Math.max(1, Math.min(redundancy.length, MAX_INPUT_REDUNDANCY));
        final ByteBuffer buffer =
            ByteBuffer.allocate(INPUT_HEADER_SIZE + count * INPUT_STATE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) VERSION);
        buffer.put((byte) PACKET_INPUT);
        buffer.putShort((short) count);
        buffer.putInt(sequence);
        for (int i = 0; i < count; i++) {
            final PadState state = redundancy[i];
            buffer.putShort((short) state.buttons);
            buffer.put((byte) state.lx);
            buffer.put((byte) state.ly);
            buffer.put((byte) state.rx);
            buffer.put((byte) state.ry);
            buffer.put((byte) state.l2);
            buffer.put((byte) state.r2);
        }
        return buffer;
    }

    /** Returns the most recent state in the packet, or null. */
    public static PadState decodeInput(ByteBuffer packet) {
        final ByteBuffer buffer = packet.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        if (buffer.remaining() < INPUT_HEADER_SIZE || (buffer.get() & 0xFF) != VERSION ||
            (buffer.get() & 0xFF) != PACKET_INPUT) {
            return null;
        }

        final int count = buffer.getShort() & 0xFFFF;
        buffer.getInt(); // sequence
        PadState newest = null;
        for (int i = 0; i < count && buffer.remaining() >= INPUT_STATE_SIZE; i++) {
            final PadState state = new PadState();
            state.buttons = buffer.getShort() & 0xFFFF;
            state.lx = buffer.get() & 0xFF;
            state.ly = buffer.get() & 0xFF;
            state.rx = buffer.get() & 0xFF;
            state.ry = buffer.get() & 0xFF;
            state.l2 = buffer.get() & 0xFF;
            state.r2 = buffer.get() & 0xFF;
            newest = state;
        }
        return newest;
    }

    public static ByteBuffer encodeAudio(int sequence, int timestampMs, ByteBuffer pcm, int frames) {
        final int bytes = frames * 4;
        final ByteBuffer buffer = ByteBuffer.allocate(AUDIO_HEADER_SIZE + bytes).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) VERSION);
        buffer.put((byte) PACKET_AUDIO);
        buffer.putShort((short) frames);
        buffer.putInt(sequence);
        buffer.putInt(timestampMs);
        final ByteBuffer source = pcm.duplicate();
        source.position(0).limit(bytes);
        buffer.put(source);
        return buffer;
    }

    public static ByteBuffer encodeRumble(int sequence, int large, int small) {
        final ByteBuffer buffer = ByteBuffer.allocate(RUMBLE_PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) VERSION);
        buffer.put((byte) PACKET_RUMBLE);
        buffer.put((byte) large);
        buffer.put((byte) small);
        buffer.putInt(sequence);
        return buffer;
    }

    public static int getPacketType(ByteBuffer packet) {
        if (packet.remaining() < 2)
            return -1;
        return packet.get(packet.position() + 1) & 0xFF;
    }

    public static int getVersion(ByteBuffer packet) {
        if (packet.remaining() < 1)
            return -1;
        return packet.get(packet.position()) & 0xFF;
    }
}
