package lsm;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class Manifest {

    static final String FILE_NAME = "MANIFEST";
    static final int MAGIC = 0x4D414E46; // "MANF"
    static final int VERSION = 1;

    public record State(List<String> tables, long nextFileNumber) {
        public State {
            tables = List.copyOf(tables);
        }
    }

    private Manifest() {}

    public static void write(Path dir, State state) throws IOException {
        Path manifest = dir.resolve(FILE_NAME);
        Path tmp = dir.resolve(FILE_NAME + ".tmp");

        try (FileOutputStream os = new FileOutputStream(tmp.toFile());
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(os))) {

            out.writeInt(MAGIC);
            out.writeInt(VERSION);

            out.writeLong(state.nextFileNumber());
            out.writeInt(state.tables().size());

            for (var file : state.tables()) {
                byte[] fBytes = file.getBytes(StandardCharsets.UTF_8);
                out.writeInt(fBytes.length);
                out.write(fBytes);
            }

            out.flush();
            os.getFD().sync();
        }

        Files.move(tmp, manifest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // empty state when the directory has no manifest yet
    public static State read(Path dir) throws IOException {

        Path manifest = dir.resolve(FILE_NAME);

        // fix: resolve() never touches the disk, so the old catch never ran; check for the file instead
        if (Files.notExists(manifest)) {
            return new State(List.of(), 1);
        }

        // fix: file size bounds every count and length below
        long fileSize = Files.size(manifest);

        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(Files.newInputStream(manifest)))) {

            int magic = dis.readInt();
            if (magic != MAGIC) {
                throw new IOException("not a manifest file: " + manifest);
            }

            int version = dis.readInt();
            if (version != VERSION) {
                throw new IOException("unsupported manifest version " + version + ": " + manifest);
            }

            long nextFileNum = dis.readLong();
            if (nextFileNum < 1) {
                throw new IOException("corrupt next file number " + nextFileNum + ": " + manifest);
            }

            int numFiles = dis.readInt();
            if (numFiles < 0 || numFiles > fileSize) {
                throw new IOException("corrupt number of files " + numFiles + ": " + manifest);
            }

            List<String> tables = new ArrayList<>(numFiles);
            Set<String> seen = new HashSet<>();

            for (int i = 0; i < numFiles; i++) {
                int length = dis.readInt();
                if (length < 0 || length > fileSize) {
                    throw new IOException("corrupt length " + length + ": " + manifest);
                }
                byte[] bytes = new byte[length];
                dis.readFully(bytes);
                String name = new String(bytes, StandardCharsets.UTF_8);

                if (!isPlainFileName(name)) {
                    throw new IOException("bad table name '" + name + "': " + manifest);
                }
                if (!seen.add(name)) {
                    throw new IOException("duplicate table name '" + name + "': " + manifest);
                }
                tables.add(name);
            }

            if (dis.read() != -1) {
                throw new IOException("unexpected bytes after last entry: " + manifest);
            }

            return new State(tables, nextFileNum);
        }
    }

    // fix: new helper, rejects "", "..", and anything with a directory part
    private static boolean isPlainFileName(String name) {
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            return false;
        }
        return name.indexOf('/') < 0 && name.indexOf('\\') < 0;
    }
}
