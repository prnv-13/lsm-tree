package lsm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import lsm.codec.IntegerCodec;
import lsm.codec.StringCodec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("Step 10: manifest and reopening a directory")
class Step10PersistenceTest {

    private static final IntegerCodec INTS = new IntegerCodec();
    private static final StringCodec STRINGS = new StringCodec();

    @TempDir
    Path dir;

    private LSMTree<Integer, String> open(int capacity) throws IOException {
        return LSMTree.open(dir, capacity, INTS, STRINGS);
    }

    private List<String> filesIn(Path d) throws IOException {
        try (var files = Files.list(d)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private static byte[] manifestBytes(int magic, int version, long next, String... names) {
        int size = 4 + 4 + 8 + 4;
        for (String n : names) {
            size += 4 + n.getBytes(StandardCharsets.UTF_8).length;
        }
        ByteBuffer buf = ByteBuffer.allocate(size).putInt(magic).putInt(version).putLong(next).putInt(names.length);
        for (String n : names) {
            byte[] b = n.getBytes(StandardCharsets.UTF_8);
            buf.putInt(b.length).put(b);
        }
        return buf.array();
    }

    // --- Manifest ---

    @Test
    void manifestOfEmptyDirectoryIsEmptyState() throws IOException {
        Manifest.State state = Manifest.read(dir);
        assertEquals(List.of(), state.tables());
        assertEquals(1, state.nextFileNumber());
    }

    @Test
    void manifestRoundTrip() throws IOException {
        Manifest.State state = new Manifest.State(List.of("000004.sst", "000007.sst"), 8);
        Manifest.write(dir, state);
        assertEquals(state, Manifest.read(dir));
    }

    @Test
    void manifestRewriteReplacesOldStateAndLeavesNoTempFile() throws IOException {
        Manifest.write(dir, new Manifest.State(List.of("000001.sst", "000002.sst"), 3));
        Manifest.write(dir, new Manifest.State(List.of("000003.sst"), 4));

        assertEquals(new Manifest.State(List.of("000003.sst"), 4), Manifest.read(dir));
        assertEquals(List.of(Manifest.FILE_NAME), filesIn(dir));
    }

    @Test
    void manifestStateIsNotAffectedByLaterChangesToTheCallersList() {
        List<String> names = new ArrayList<>(List.of("000001.sst"));
        Manifest.State state = new Manifest.State(names, 2);
        names.add("000002.sst");
        assertEquals(List.of("000001.sst"), state.tables());
    }

    @Test
    void manifestRejectsWrongMagic() throws IOException {
        Files.write(dir.resolve(Manifest.FILE_NAME), manifestBytes(0x12345678, Manifest.VERSION, 1));
        assertThrows(IOException.class, () -> Manifest.read(dir));
    }

    @Test
    void manifestRejectsUnknownVersion() throws IOException {
        Files.write(dir.resolve(Manifest.FILE_NAME), manifestBytes(Manifest.MAGIC, 99, 1));
        assertThrows(IOException.class, () -> Manifest.read(dir));
    }

    @Test
    void manifestRejectsTrailingBytesEvenWhenEmpty() throws IOException {
        Manifest.write(dir, new Manifest.State(List.of(), 5));
        Files.write(dir.resolve(Manifest.FILE_NAME), new byte[] {1}, StandardOpenOption.APPEND);
        assertThrows(IOException.class, () -> Manifest.read(dir));
    }

    @Test
    void manifestRejectsTruncatedFile() throws IOException {
        byte[] full = manifestBytes(Manifest.MAGIC, Manifest.VERSION, 3, "000001.sst", "000002.sst");
        Files.write(dir.resolve(Manifest.FILE_NAME), Arrays.copyOf(full, full.length - 4));
        assertThrows(IOException.class, () -> Manifest.read(dir));
    }

    @Test
    void manifestRejectsHugeLengthWithoutRunningOutOfMemory() throws IOException {
        byte[] bytes = ByteBuffer.allocate(24)
                .putInt(Manifest.MAGIC).putInt(Manifest.VERSION).putLong(2).putInt(1).putInt(Integer.MAX_VALUE)
                .array();
        Files.write(dir.resolve(Manifest.FILE_NAME), bytes);
        assertThrows(IOException.class, () -> Manifest.read(dir));
    }

    @Test
    void manifestRejectsNamesThatEscapeTheDirectory() throws IOException {
        for (String bad : List.of("../000001.sst", "sub/000001.sst", "", "..")) {
            Files.write(dir.resolve(Manifest.FILE_NAME), manifestBytes(Manifest.MAGIC, Manifest.VERSION, 2, bad));
            assertThrows(IOException.class, () -> Manifest.read(dir), "name '" + bad + "'");
        }
    }

    @Test
    void manifestRejectsDuplicateNames() throws IOException {
        Files.write(dir.resolve(Manifest.FILE_NAME),
                manifestBytes(Manifest.MAGIC, Manifest.VERSION, 2, "000001.sst", "000001.sst"));
        assertThrows(IOException.class, () -> Manifest.read(dir));
    }

    @Test
    void manifestRejectsNonPositiveNextFileNumber() throws IOException {
        Files.write(dir.resolve(Manifest.FILE_NAME), manifestBytes(Manifest.MAGIC, Manifest.VERSION, 0));
        assertThrows(IOException.class, () -> Manifest.read(dir));
    }

    // --- open ---

    @Test
    void openCreatesMissingDirectory() throws IOException {
        Path nested = dir.resolve("a").resolve("b");
        LSMTree<Integer, String> tree = LSMTree.open(nested, 4, INTS, STRINGS);

        assertTrue(Files.isDirectory(nested));
        assertEquals(0, tree.sstableCount());
        assertNull(tree.select(1));
    }

    @Test
    void openFailsOnCorruptManifestAndDeletesNothing() throws IOException {
        Files.writeString(dir.resolve(Manifest.FILE_NAME), "garbage");
        Files.writeString(dir.resolve("000001.sst"), "x");
        Files.writeString(dir.resolve("000002.sst.tmp"), "x");

        assertThrows(IOException.class, () -> open(4));
        assertEquals(List.of("000001.sst", "000002.sst.tmp", Manifest.FILE_NAME), filesIn(dir));
    }

    @Test
    void openFailsWhenListedTableIsMissing() throws IOException {
        Manifest.write(dir, new Manifest.State(List.of("000001.sst"), 2));
        assertThrows(IOException.class, () -> open(4));
    }

    @Test
    void openDeletesOrphanTablesAndTempFilesButKeepsOtherFiles() throws IOException {
        LSMTree<Integer, String> tree = open(2);
        tree.insert(1, "a");
        tree.insert(2, "b");

        Files.writeString(dir.resolve("000099.sst"), "orphan");
        Files.writeString(dir.resolve("000100.sst.tmp"), "half written");
        Files.writeString(dir.resolve(Manifest.FILE_NAME + ".tmp"), "half written");
        Files.writeString(dir.resolve("notes.txt"), "not ours");

        LSMTree<Integer, String> reopened = open(2);

        assertEquals(List.of("000001.sst", Manifest.FILE_NAME, "notes.txt"), filesIn(dir));
        assertEquals("a", reopened.select(1));
        assertEquals("b", reopened.select(2));
    }

    // --- flush ---

    @Test
    void flushWritesNumberedFileAndUpdatesManifest() throws IOException {
        LSMTree<Integer, String> tree = open(2);
        tree.insert(1, "a");
        assertEquals(List.of(), filesIn(dir));

        tree.insert(2, "b");
        assertEquals(List.of("000001.sst", Manifest.FILE_NAME), filesIn(dir));
        assertEquals(new Manifest.State(List.of("000001.sst"), 2), Manifest.read(dir));

        tree.insert(3, "c");
        tree.insert(4, "d");
        assertEquals(new Manifest.State(List.of("000001.sst", "000002.sst"), 3), Manifest.read(dir));
    }

    @Test
    void flushedFileHoldsTheMemtableContents() throws IOException {
        LSMTree<Integer, String> tree = open(3);
        tree.insert(5, "five");
        tree.delete(6);
        tree.insert(4, "four");

        SSTable<Integer, String> onDisk = SSTableFile.read(dir.resolve("000001.sst"), INTS, STRINGS);

        assertEquals(3, onDisk.size());
        assertEquals("four", onDisk.get(4).data());
        assertEquals("five", onDisk.get(5).data());
        assertTrue(onDisk.get(6).isTombstone());
    }

    @Test
    void reopenSeesEveryFlushedWriteAndDelete() throws IOException {
        LSMTree<Integer, String> tree = open(4);
        for (int i = 0; i < 20; i++) {
            tree.insert(i, "v" + i);
        }
        for (int i = 0; i < 20; i += 3) {
            tree.delete(i);
        }
        tree.insert(1, "updated");
        tree.insert(2, "updated");
        tree.insert(4, "updated");
        tree.insert(5, "updated");
        tree.insert(7, "updated");
        assertEquals(8, tree.sstableCount(), "32 writes with capacity 4 should all be flushed");

        LSMTree<Integer, String> reopened = open(4);

        assertEquals(tree.sstableCount(), reopened.sstableCount());
        for (int i = 0; i < 20; i++) {
            assertEquals(tree.select(i), reopened.select(i), "key " + i);
        }
        assertEquals("updated", reopened.select(1));
        assertNull(reopened.select(3));
    }

    @Test
    void unflushedWritesAreLostOnReopen() throws IOException {
        LSMTree<Integer, String> tree = open(4);
        for (int i = 0; i < 6; i++) {
            tree.insert(i, "v" + i);
        }

        LSMTree<Integer, String> reopened = open(4);

        for (int i = 0; i < 4; i++) {
            assertEquals("v" + i, reopened.select(i));
        }
        assertNull(reopened.select(4), "still in the memtable, needs the WAL");
        assertNull(reopened.select(5), "still in the memtable, needs the WAL");
    }

    @Test
    void fileNumbersAreNeverReusedEvenWhenNoTablesAreLeft() throws IOException {
        LSMTree<Integer, String> tree = open(2);
        tree.insert(1, "a");
        tree.insert(2, "b");
        tree.delete(1);
        tree.delete(2);
        tree.compact();
        assertEquals(List.of(Manifest.FILE_NAME), filesIn(dir));

        LSMTree<Integer, String> reopened = open(2);
        reopened.insert(5, "e");
        reopened.insert(6, "f");

        assertEquals(List.of("000003.sst"), Manifest.read(dir).tables());
        assertEquals("e", open(2).select(5));
    }

    @Test
    void reopenedTreeAcceptsNewWritesThatShadowOldOnes() throws IOException {
        LSMTree<Integer, String> tree = open(2);
        tree.insert(1, "old");
        tree.insert(2, "x");

        LSMTree<Integer, String> reopened = open(2);
        reopened.insert(1, "new");
        reopened.delete(2);

        LSMTree<Integer, String> again = open(2);
        assertEquals("new", again.select(1));
        assertNull(again.select(2));
    }

    @Test
    void scanWorksAfterReopen() throws IOException {
        LSMTree<Integer, String> tree = open(2);
        tree.insert(3, "c");
        tree.insert(1, "a");
        tree.insert(2, "b");
        tree.delete(3);

        List<Map.Entry<Integer, String>> scanned = open(2).scan(0, 10);

        assertEquals(List.of(Map.entry(1, "a"), Map.entry(2, "b")), scanned);
    }

    // --- compact ---

    @Test
    void compactLeavesOneFileAndDeletesTheOldOnes() throws IOException {
        LSMTree<Integer, String> tree = open(4);
        for (int i = 0; i < 12; i++) {
            tree.insert(i, "v" + i);
        }
        assertEquals(3, tree.sstableCount());

        tree.compact();

        assertEquals(List.of("000004.sst", Manifest.FILE_NAME), filesIn(dir));
        assertEquals(new Manifest.State(List.of("000004.sst"), 5), Manifest.read(dir));
        assertEquals(1, tree.sstableCount());
    }

    @Test
    void reopenAfterCompactSeesMergedData() throws IOException {
        LSMTree<Integer, String> tree = open(4);
        for (int i = 0; i < 12; i++) {
            tree.insert(i, "v" + i);
        }
        tree.delete(0);
        tree.delete(1);
        tree.insert(2, "updated");
        tree.insert(3, "updated");
        tree.compact();

        LSMTree<Integer, String> reopened = open(4);

        assertEquals(1, reopened.sstableCount());
        assertNull(reopened.select(0));
        assertNull(reopened.select(1));
        assertEquals("updated", reopened.select(2));
        assertEquals("v11", reopened.select(11));
    }

    @Test
    void compactOfOnlyDeletedKeysLeavesNoTableFiles() throws IOException {
        LSMTree<Integer, String> tree = open(2);
        tree.insert(1, "a");
        tree.insert(2, "b");
        tree.delete(1);
        tree.delete(2);

        tree.compact();

        assertEquals(List.of(Manifest.FILE_NAME), filesIn(dir));
        assertEquals(List.of(), Manifest.read(dir).tables());
        assertEquals(0, tree.sstableCount());
        assertEquals(0, open(2).sstableCount());
    }

    @Test
    void flushAfterCompactKeepsNamesAndTablesInStep() throws IOException {
        LSMTree<Integer, String> tree = open(2);
        tree.insert(1, "a");
        tree.insert(2, "b");
        tree.delete(1);
        tree.delete(2);
        tree.compact();

        tree.insert(3, "c");
        tree.insert(4, "d");
        tree.compact();

        LSMTree<Integer, String> reopened = open(2);
        assertEquals(1, reopened.sstableCount());
        assertEquals(1, Manifest.read(dir).tables().size());
        assertEquals("c", reopened.select(3));
        assertNull(reopened.select(1));
    }

    @Test
    void compactWithNoTablesChangesNothingOnDisk() throws IOException {
        LSMTree<Integer, String> tree = open(4);
        tree.insert(1, "a");

        tree.compact();

        assertEquals(List.of(), filesIn(dir));
        assertFalse(Files.exists(dir.resolve(Manifest.FILE_NAME)));
        assertEquals("a", tree.select(1));
    }

    @Test
    void inMemoryTreeStillWorks() {
        LSMTree<Integer, String> tree = new LSMTree<>(2);
        for (int i = 0; i < 10; i++) {
            tree.insert(i, "v" + i);
        }
        tree.delete(4);
        tree.compact();

        assertEquals(1, tree.sstableCount());
        assertNull(tree.select(4));
        assertEquals("v9", tree.select(9));
    }
}
