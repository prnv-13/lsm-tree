package lsm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import lsm.codec.IntegerCodec;
import lsm.codec.StringCodec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("Step 9: SSTable files")
class Step9SSTableFileTest {

    private static final IntegerCodec INTS = new IntegerCodec();
    private static final StringCodec STRINGS = new StringCodec();

    @TempDir
    Path dir;

    private static <K extends Comparable<K>, V> void assertSameTable(SSTable<K, V> expected, SSTable<K, V> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.keyAt(i), actual.keyAt(i), "key at " + i);
            assertEquals(expected.valueAt(i), actual.valueAt(i), "value at " + i);
        }
    }

    private SSTable<Integer, String> sample() {
        return new SSTable<>(
                List.of(1, 2, 3, 4),
                List.of(Value.of("a"), Value.tombstone(), Value.of(""), Value.of("héllo 日本 🎉")));
    }

    @Test
    void roundTripKeepsKeysValuesAndTombstones() throws IOException {
        Path file = dir.resolve("000001.sst");
        SSTable<Integer, String> table = sample();

        SSTableFile.write(file, table, INTS, STRINGS);
        SSTable<Integer, String> back = SSTableFile.read(file, INTS, STRINGS);

        assertSameTable(table, back);
        assertTrue(back.valueAt(1).isTombstone());
    }

    @Test
    void roundTripWithStringKeysAndIntegerValues() throws IOException {
        Path file = dir.resolve("strings.sst");
        SSTable<String, Integer> table = new SSTable<>(
                List.of("apple", "banana", "cherry"),
                List.of(Value.of(Integer.MIN_VALUE), Value.tombstone(), Value.of(Integer.MAX_VALUE)));

        SSTableFile.write(file, table, STRINGS, INTS);

        assertSameTable(table, SSTableFile.read(file, STRINGS, INTS));
    }

    @Test
    void roundTripOfEmptyTable() throws IOException {
        Path file = dir.resolve("empty.sst");
        SSTable<Integer, String> empty = new SSTable<>(List.<Integer>of(), List.<Value<String>>of());

        SSTableFile.write(file, empty, INTS, STRINGS);

        assertEquals(0, SSTableFile.read(file, INTS, STRINGS).size());
    }

    @Test
    void roundTripOfLargeTable() throws IOException {
        List<Integer> keys = new ArrayList<>();
        List<Value<String>> values = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            keys.add(i * 3);
            values.add(i % 7 == 0 ? Value.tombstone() : Value.of("value-" + i));
        }
        SSTable<Integer, String> table = new SSTable<>(keys, values);
        Path file = dir.resolve("large.sst");

        SSTableFile.write(file, table, INTS, STRINGS);

        assertSameTable(table, SSTableFile.read(file, INTS, STRINGS));
    }

    @Test
    void tableReadFromDiskAnswersLookups() throws IOException {
        Path file = dir.resolve("lookups.sst");
        SSTableFile.write(file, sample(), INTS, STRINGS);

        SSTable<Integer, String> back = SSTableFile.read(file, INTS, STRINGS);

        assertEquals("a", back.get(1).data());
        assertTrue(back.get(2).isTombstone());
        assertNull(back.get(99));
        assertTrue(back.mightContain(2));
    }

    @Test
    void writeReplacesAnExistingFile() throws IOException {
        Path file = dir.resolve("replace.sst");
        SSTableFile.write(file, sample(), INTS, STRINGS);

        SSTable<Integer, String> newer = new SSTable<>(List.of(9), List.of(Value.of("z")));
        SSTableFile.write(file, newer, INTS, STRINGS);

        assertSameTable(newer, SSTableFile.read(file, INTS, STRINGS));
    }

    @Test
    void writeLeavesNoTempFileBehind() throws IOException {
        Path file = dir.resolve("clean.sst");
        SSTableFile.write(file, sample(), INTS, STRINGS);

        try (var files = Files.list(dir)) {
            assertEquals(List.of(file), files.toList());
        }
    }

    @Test
    void readRejectsFileThatIsNotAnSSTable() throws IOException {
        Path file = dir.resolve("garbage.sst");
        Files.writeString(file, "this is not an sstable");

        assertThrows(IOException.class, () -> SSTableFile.read(file, INTS, STRINGS));
    }

    @Test
    void readRejectsUnknownVersion() throws IOException {
        Path file = dir.resolve("version.sst");
        Files.write(file, ByteBuffer.allocate(12).putInt(SSTableFile.MAGIC).putInt(99).putInt(0).array());

        assertThrows(IOException.class, () -> SSTableFile.read(file, INTS, STRINGS));
    }

    @Test
    void readRejectsTruncatedFile() throws IOException {
        Path file = dir.resolve("truncated.sst");
        SSTableFile.write(file, sample(), INTS, STRINGS);
        long size = Files.size(file);

        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.truncate(size - 3);
        }

        assertThrows(IOException.class, () -> SSTableFile.read(file, INTS, STRINGS));
    }

    @Test
    void readRejectsTrailingBytes() throws IOException {
        Path file = dir.resolve("trailing.sst");
        SSTableFile.write(file, sample(), INTS, STRINGS);
        Files.write(file, new byte[] {1, 2, 3}, StandardOpenOption.APPEND);

        assertThrows(IOException.class, () -> SSTableFile.read(file, INTS, STRINGS));
    }

    @Test
    void readRejectsHugeLengthWithoutRunningOutOfMemory() throws IOException {
        Path file = dir.resolve("huge.sst");
        Files.write(file, ByteBuffer.allocate(16)
                .putInt(SSTableFile.MAGIC).putInt(SSTableFile.VERSION).putInt(1).putInt(Integer.MAX_VALUE)
                .array());

        assertThrows(IOException.class, () -> SSTableFile.read(file, INTS, STRINGS));
    }

    @Test
    void readOfMissingFileFails() {
        Path file = dir.resolve("missing.sst");
        assertFalse(Files.exists(file));
        assertThrows(IOException.class, () -> SSTableFile.read(file, INTS, STRINGS));
    }
}
