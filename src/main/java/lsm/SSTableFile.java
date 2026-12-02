package lsm;

import lsm.codec.Codec;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/*
 * File layout (all ints big-endian):
 *
 *   header = MAGIC | VERSION | entryCount
 *   entry  = keyLen | key bytes | flag
 *            flag VALUE:     valueLen | value bytes
 *            flag TOMBSTONE: nothing more
 *
 * Entries are written in key order. The Bloom filter is not stored;
 * the SSTable constructor rebuilds it from the keys on read.
 */
public final class SSTableFile {

    static final int MAGIC = 0x5353544C; // "SSTL"
    static final int VERSION = 1;

    private static final byte FLAG_VALUE = 0;
    private static final byte FLAG_TOMBSTONE = 1;

    private SSTableFile() {}

    // written to a temp file first, then renamed, so a crash never leaves a half-written table
    public static <K extends Comparable<K>, V> void write(
            Path path, SSTable<K, V> table, Codec<K> keyCodec, Codec<V> valueCodec) throws IOException {

        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");

        try (FileOutputStream file = new FileOutputStream(tmp.toFile());
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(file))) {

            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeInt(table.size());

            for (int i = 0; i < table.size(); i++) {
                writeBytes(out, keyCodec.encode(table.keyAt(i)));

                Value<V> value = table.valueAt(i);
                if (value.isTombstone()) {
                    out.writeByte(FLAG_TOMBSTONE);
                } else {
                    out.writeByte(FLAG_VALUE);
                    writeBytes(out, valueCodec.encode(value.data()));
                }
            }

            out.flush();
            file.getFD().sync();
        }

        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public static <K extends Comparable<K>, V> SSTable<K, V> read(
            Path path, Codec<K> keyCodec, Codec<V> valueCodec) throws IOException {

        long fileSize = Files.size(path);

        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {

            int magic = in.readInt();
            if (magic != MAGIC) {
                throw new IOException("not an SSTable file: " + path);
            }
            int version = in.readInt();
            if (version != VERSION) {
                throw new IOException("unsupported SSTable version " + version + ": " + path);
            }
            int count = in.readInt();
            if (count < 0 || count > fileSize) {
                throw new IOException("corrupt entry count " + count + ": " + path);
            }

            List<K> keys = new ArrayList<>(count);
            List<Value<V>> values = new ArrayList<>(count);

            for (int i = 0; i < count; i++) {
                keys.add(keyCodec.decode(readBytes(in, path, fileSize)));

                byte flag = in.readByte();
                if (flag == FLAG_TOMBSTONE) {
                    values.add(Value.tombstone());
                } else if (flag == FLAG_VALUE) {
                    values.add(Value.of(valueCodec.decode(readBytes(in, path, fileSize))));
                } else {
                    throw new IOException("corrupt entry flag " + flag + " at entry " + i + ": " + path);
                }
            }

            if (in.read() != -1) {
                throw new IOException("unexpected bytes after last entry: " + path);
            }

            try {
                return new SSTable<>(keys, values);
            } catch (IllegalArgumentException e) {
                throw new IOException("corrupt SSTable " + path + ": " + e.getMessage(), e);
            }
        }
    }

    private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static byte[] readBytes(DataInputStream in, Path path, long fileSize) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > fileSize) {
            throw new IOException("corrupt length " + length + ": " + path);
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }
}
