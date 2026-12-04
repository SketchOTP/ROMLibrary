package com.animus.romshelf;

import java.io.IOException;
import java.util.zip.CRC32;

/** Bounded BPS decoder for local cartridge intake. Inputs are never modified. */
final class BpsPatch {
    static final int MAX_ROM_BYTES = 64 * 1024 * 1024;
    static final int MAX_PATCH_BYTES = 64 * 1024 * 1024;

    private final byte[] bytes;
    private final int commandLimit;
    private int cursor = 4;

    private BpsPatch(byte[] bytes) {
        this.bytes = bytes;
        commandLimit = bytes.length - 12;
    }

    static byte[] apply(byte[] source, byte[] patch) throws IOException {
        if (source.length > MAX_ROM_BYTES || patch.length > MAX_PATCH_BYTES) {
            throw new IOException("ROM or patch exceeds the size limit");
        }
        if (patch.length < 19 || patch[0] != 'B' || patch[1] != 'P'
            || patch[2] != 'S' || patch[3] != '1') {
            throw new IOException("Invalid BPS header");
        }
        int footer = patch.length - 12;
        if (checksum(patch, patch.length - 4) != littleEndian(patch, footer + 8)) {
            throw new IOException("BPS patch checksum does not match");
        }
        if (checksum(source, source.length) != littleEndian(patch, footer)) {
            throw new IOException("BPS patch requires a different base ROM");
        }
        BpsPatch decoder = new BpsPatch(patch);
        if (decoder.number() != source.length) {
            throw new IOException("BPS patch requires a different base ROM length");
        }
        int size = decoder.number();
        if (size > MAX_ROM_BYTES) throw new IOException("Patched ROM exceeds the size limit");
        int metadataSize = decoder.number();
        decoder.requireBytes(metadataSize);
        decoder.cursor += metadataSize;
        byte[] target = decoder.decode(source, size);
        if (checksum(target, target.length) != littleEndian(patch, footer + 4)) {
            throw new IOException("Patched ROM checksum does not match");
        }
        return target;
    }

    private byte[] decode(byte[] source, int size) throws IOException {
        byte[] target = new byte[size];
        int written = 0;
        int sourceOffset = 0;
        int targetOffset = 0;
        while (written < size) {
            int command = number();
            int count = (command >>> 2) + 1;
            if (count > size - written) throw new IOException("BPS command exceeds target size");
            switch (command & 3) {
                case 0 -> {
                    if (written > source.length - count) throw new IOException("BPS read exceeds base ROM");
                    System.arraycopy(source, written, target, written, count);
                }
                case 1 -> {
                    requireBytes(count);
                    System.arraycopy(bytes, cursor, target, written, count);
                    cursor += count;
                }
                case 2 -> {
                    sourceOffset = relativeOffset(sourceOffset, source.length - count);
                    System.arraycopy(source, sourceOffset, target, written, count);
                    sourceOffset += count;
                }
                case 3 -> {
                    targetOffset = relativeOffset(targetOffset, written - 1);
                    for (int i = 0; i < count; i++) target[written + i] = target[targetOffset + i];
                    targetOffset += count;
                }
            }
            written += count;
        }
        if (cursor != commandLimit) throw new IOException("BPS patch has extra commands");
        return target;
    }

    private int relativeOffset(int previous, int last) throws IOException {
        int encoded = number();
        int change = encoded >>> 1;
        long offset = (long) previous + ((encoded & 1) == 0 ? change : -change);
        if (offset < 0 || offset > last) throw new IOException("BPS copy offset is out of bounds");
        return (int) offset;
    }

    private int number() throws IOException {
        long value = 0;
        long shift = 1;
        while (shift <= Integer.MAX_VALUE) {
            requireBytes(1);
            int next = bytes[cursor++] & 255;
            value += (next & 127) * shift;
            if (value > Integer.MAX_VALUE) break;
            if ((next & 128) != 0) return (int) value;
            shift <<= 7;
            value += shift;
        }
        throw new IOException("BPS integer exceeds the size limit");
    }

    private void requireBytes(int length) throws IOException {
        if (length > commandLimit - cursor) throw new IOException("Truncated BPS patch");
    }

    private static long checksum(byte[] data, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, length);
        return crc.getValue();
    }

    private static long littleEndian(byte[] data, int offset) {
        return (data[offset] & 255L) | ((data[offset + 1] & 255L) << 8)
            | ((data[offset + 2] & 255L) << 16) | ((data[offset + 3] & 255L) << 24);
    }
}
