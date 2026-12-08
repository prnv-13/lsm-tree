package lsm;

import lsm.codec.Codec;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
// fix: removed unused java.util.Comparator import
import java.util.stream.Stream;

public class LSMTree<K extends Comparable<K>, V> {

    private final int memtableCapacity;
    private Memtable<K, V> memtable;
    private final List<SSTable<K, V>> sstables;
    private final Path dir;
    private final List<String> tableNames;
    private long nextFileNumber;
    private final Codec<K> keyCodec;
    private final Codec<V> valueCodec;

    // fix: delegates to the private constructor so every final field gets assigned
    public LSMTree(int memtableCapacity) {
        this(memtableCapacity, null, List.of(), List.of(), 1, null, null);
    }

    // fix: private, only open() and the in-memory constructor use it
    private LSMTree(int memtableCapacity, Path dir, List<SSTable<K, V>> tables, List<String> tableNames,
                    long nextFileNumber, Codec<K> keyCodec, Codec<V> valueCodec) {
        this.memtableCapacity = memtableCapacity;
        this.memtable = new Memtable<>(memtableCapacity);
        this.sstables = new ArrayList<>(tables);
        this.dir = dir;
        this.tableNames = new ArrayList<>(tableNames);
        this.nextFileNumber = nextFileNumber;
        this.keyCodec = keyCodec;
        this.valueCodec = valueCodec;
    }

    public static <K extends Comparable<K>, V> LSMTree<K, V> open(
            Path dir, int capacity, Codec<K> keyCodec, Codec<V> valueCodec) throws IOException {

        Files.createDirectories(dir);
        Manifest.State state = Manifest.read(dir);
        List<SSTable<K, V>> tables = new ArrayList<>();

        for (var file : state.tables()) {
            Path table = dir.resolve(file);
            SSTable<K, V> ssTable = SSTableFile.read(table, keyCodec, valueCodec);
            tables.add(ssTable);
        }

        // fix: cleanup only after every listed table loaded, so a failed open deletes nothing
        deleteOrphans(dir, Set.copyOf(state.tables()));

        // fix: pass dir and table names too; diamond instead of <K, V>
        return new LSMTree<>(capacity, dir, tables, state.tables(), state.nextFileNumber(), keyCodec, valueCodec);
    }

    // fix: new, deletes leftovers of crashed flushes and compactions.
    // Only .sst and .tmp files, so pointing open() at a wrong directory can't wipe unrelated files.
    private static void deleteOrphans(Path dir, Set<String> live) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                boolean ours = name.endsWith(".sst") || name.endsWith(".tmp");
                if (ours && !live.contains(name)) {
                    Files.delete(file);
                }
            }
        }
    }

    public void insert(K key, V value) {
        memtable.put(key, value);
        flushIfFull();
    }

    public void delete(K key) {
        memtable.delete(key);
        flushIfFull();
    }

    // null if missing or deleted
    public V select(K key) {
        var value = memtable.get(key);
        if (value != null) {
            return getV(value);
        }

        for (int i = sstableCount(); i > 0; i--) {
            var sstTable = sstables.get(i-1);
            value = sstTable.get(key);
            if (value != null) {
                return getV(value);
            }
        }

        return null;
    }

    private static <V> V getV(Value<V> value) {
        if (value.isTombstone()) return null;
        return value.data();
    }

    private void flushIfFull() {
        if (memtable.isFull()) {
            SSTable<K, V> ssTable = memtable.toSSTable();
            if (dir != null) {
                try {
                    String fileName = nextFileName();
                    Path tableFile = dir.resolve(fileName);
                    SSTableFile.write(tableFile, ssTable, this.keyCodec, this.valueCodec);
                    ArrayList<String> tables = new ArrayList<>(tableNames);
                    tables.add(fileName);
                    Manifest.State state = new Manifest.State(tables, nextFileNumber);
                    Manifest.write(dir, state);
                    tableNames.add(fileName);
                    deleteOrphans(dir, new HashSet<>(tableNames));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            sstables.add(ssTable);
            memtable = new Memtable<>(memtableCapacity);
        }
    }

    private String nextFileName() {
        return String.format("%06d.sst", nextFileNumber++);
    }

    public void compact() {

        if (sstables.isEmpty()) {
            return;
        }

        final var merged = Compactor.merge(sstables, true);
        final boolean keep = merged.size() != 0;
        String fileName = null;

        if (dir != null) {
            try {
                if (keep) {
                    fileName = nextFileName();
                    SSTableFile.write(dir.resolve(fileName), merged, this.keyCodec, this.valueCodec);
                }
                Manifest.write(dir, new Manifest.State(keep ? List.of(fileName) : List.of(), nextFileNumber));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }

            for (String old : tableNames) {
                try {
                    Files.deleteIfExists(dir.resolve(old));
                } catch (IOException ignored) {
                    // manifest no longer lists it, next open() deletes it as an orphan
                }
            }
        }

        sstables.clear();
        tableNames.clear();
        if (keep) {
            sstables.add(merged);
            if (fileName != null) {
                tableNames.add(fileName);
            }
        }
    }

    // live keys with lo <= key < hi, sorted, newest value wins
    public List<Map.Entry<K, V>> scan(K lo, K hi) {

        final var sstTables = new ArrayList<SSTable<K, V>>();
        for (var table : this.sstables) {
            sstTables.add(table.range(lo, hi));
        }
        sstTables.add(memtable.range(lo, hi));
        final var compacted = Compactor.merge(sstTables, true);

        if (compacted.size() == 0) return List.of();

        List<Map.Entry<K, V>> answer = new ArrayList<>();
        for (int i = 0; i < compacted.size(); i++) {
            answer.add(Map.entry(compacted.keyAt(i), compacted.valueAt(i).data()));
        }

        return answer;
    }

    int sstableCount() {
        return sstables.size();
    }

    SSTable<K, V> sstableAt(int index) {
        return sstables.get(index);
    }
}
