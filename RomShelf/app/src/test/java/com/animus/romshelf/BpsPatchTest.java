package com.animus.romshelf;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

import org.junit.Test;

public class BpsPatchTest {
    @Test public void appliesEveryCommandIncludingOverlappingTargetCopy() throws IOException {
        byte[] base = bytes("abcdef");
        byte[] target = bytes("ab!fdfdfd");
        byte[] commands = {
            (byte) 0x84, // SourceRead two bytes at output offset 0.
            (byte) 0x81, '!', // TargetRead one byte.
            (byte) 0x82, (byte) 0x8a, // SourceCopy one byte at source offset 5.
            (byte) 0x82, (byte) 0x87, // SourceCopy one byte at source offset 6 - 3.
            (byte) 0x8f, (byte) 0x86 // TargetCopy four bytes from offset 3, overlapping output.
        };
        assertArrayEquals(target, BpsPatch.apply(base, makePatch(base, target, commands)));
    }

    @Test public void validatesAllThreeChecksumsAndSourceLength() throws IOException {
        byte[] base = bytes("abc");
        byte[] target = bytes("abc");
        byte[] commands = {(byte) 0x88};
        byte[] patch = makePatch(base, target, commands);
        assertThrows(IOException.class, () -> BpsPatch.apply(bytes("abd"), patch));
        assertThrows(IOException.class, () -> BpsPatch.apply(bytes("ab"), patch));
        assertThrows(IOException.class, () -> BpsPatch.apply(base, makePatch(base, bytes("abd"), commands)));
        patch[patch.length - 1] ^= 1;
        assertThrows(IOException.class, () -> BpsPatch.apply(base, patch));
    }

    @Test public void rejectsOutOfBoundsAndUnconsumedCommands() throws IOException {
        byte[] base = bytes("abc");
        byte[] target = bytes("a");
        byte[][] bad = {
            {(byte) 0x84}, // SourceRead exceeds target size.
            {(byte) 0x81}, // Literal extends into checksum footer.
            {(byte) 0x82, (byte) 0x83}, // Negative source copy position.
            {(byte) 0x83, (byte) 0x80}, // TargetCopy reads a byte not yet written.
            {(byte) 0x80, (byte) 0x80}, // More commands after target completion.
            {0, 0, 0, 0, 0, 0, 0, 0}, // Unbounded command integer.
            {}
        };
        for (byte[] command : bad) {
            assertThrows(IOException.class, () -> BpsPatch.apply(base, makePatch(base, target, command)));
        }
        assertThrows(IOException.class, () -> BpsPatch.apply(base, makePatch(base, target, 67_108_865, (byte) 0x80, bad[0])));
        assertThrows(IOException.class, () -> BpsPatch.apply(base, makePatch(base, target, 1, (byte) 0xff, bad[0])));
        assertThrows(IOException.class, () -> BpsPatch.apply(base, bytes("BPS1")));
    }

    @Test public void decodesMultiByteHeaderAndSkipsOptionalMetadata() throws IOException {
        byte[] base = new byte[200];
        base[199] = 7;
        byte[] patch = makePatch(base, base, 200, (byte) 0x81, new byte[]{'x', 0x1c, (byte) 0x85});
        assertArrayEquals(base, BpsPatch.apply(base, patch));
    }

    private static byte[] makePatch(byte[] base, byte[] target, byte[] commands) throws IOException {
        return makePatch(base, target, target.length, (byte) 0x80, commands);
    }

    private static byte[] makePatch(byte[] base, byte[] target, int targetSize, byte metadataLength,
                                    byte[] commands) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(bytes("BPS1"));
        number(out, base.length);
        number(out, targetSize);
        out.write(metadataLength);
        out.write(commands);
        checksum(out, base);
        checksum(out, target);
        checksum(out, out.toByteArray());
        return out.toByteArray();
    }

    private static void number(ByteArrayOutputStream out, int value) {
        while (value >= 128) {
            out.write(value & 127);
            value = (value >>> 7) - 1;
        }
        out.write(value | 128);
    }

    private static void checksum(ByteArrayOutputStream out, byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, bytes.length);
        long value = crc.getValue();
        for (int i = 0; i < 4; i++) out.write((int) (value >>> (i * 8)) & 255);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }
}
