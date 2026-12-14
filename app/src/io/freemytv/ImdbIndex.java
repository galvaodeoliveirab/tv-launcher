package io.freemytv;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;

/** Local title.ratings.tsv.gz index. The low ten ID bits select a small block, one int per rating. */
final class ImdbIndex {
    private static final int MAGIC = 0x49524431, BLOCKS = 1024, HEADER = 4 * (BLOCKS + 2);
    private static final byte[] LABELS = "tconst\taverageRating\tnumVotes".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_ROWS = 3_500_000, MAX_BLOCK = 16_384;
    private final int[][] rows = new int[BLOCKS][];
    private final int[] sizes = new int[BLOCKS];
    private int count;

    /** Validate the gzip trailer and the complete file before replacing the last working index. */
    static int update(File target, InputStream source, int minimum) throws IOException {
        ImdbIndex index = new ImdbIndex();
        try (GZIPInputStream gzip = new GZIPInputStream(source, 32 * 1024)) {
            index.parse(gzip);
        }
        if (index.count < minimum) throw new IOException("Incomplete IMDb dataset");
        File temp = new File(target.getParentFile(), target.getName() + ".part");
        try {
            index.write(temp);
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return index.count;
        } finally {
            temp.delete();
        }
    }

    private void parse(InputStream stream) throws IOException {
        byte[] line = new byte[96], buffer = new byte[32768];
        int len = 0, size, bytes = 0;
        boolean header = true;
        while ((size = stream.read(buffer)) != -1) {
            bytes += size;
            if (bytes > 128 * 1024 * 1024) throw new IOException("Oversized IMDb file");
            for (int i = 0; i < size; i++) {
                byte ch = buffer[i];
                if (ch == '\r') continue;
                if (ch != '\n') {
                    if (len == line.length) throw new IOException("Oversized IMDb row");
                    line[len++] = ch;
                } else {
                    if (header) {
                        if (!Arrays.equals(LABELS, Arrays.copyOf(line, len))) throw new IOException("IMDb schema changed");
                        header = false;
                    } else if (len > 0) {
                        add(line, len);
                    }
                    len = 0;
                }
            }
        }
        if (len > 0 && !header) add(line, len);
    }

    private void add(byte[] line, int end) throws IOException {
        if (end < 11 || line[0] != 't' || line[1] != 't') throw new IOException("Invalid IMDb row");
        int i = 2, id = 0;
        while (i < end && line[i] >= '0' && line[i] <= '9') {
            if (i >= 11) throw new IOException("Unexpected title ID");
            id = id * 10 + (line[i++] - '0');
        }
        if (id == 0 || i + 5 >= end || line[i++] != '\t') throw new IOException("Invalid title ID");
        int whole = 0;
        while (i < end && line[i] >= '0' && line[i] <= '9') {
            whole = 10 * whole + (line[i++] - '0');
            if (whole > 10) throw new IOException("Invalid score");
        }
        if (whole < 1 || i + 3 >= end || line[i++] != '.' || line[i] < '0' || line[i] > '9') throw new IOException("Invalid score");
        int score = 10 * whole + line[i++] - '0';
        if (score > 100 || line[i++] != '\t') throw new IOException("Invalid score");
        while (i < end) {
            if (line[i] < '0' || line[i] > '9') throw new IOException("Invalid vote count");
            i++;
        }
        int block = id & (BLOCKS - 1), n = sizes[block];
        if (n >= MAX_BLOCK || count >= MAX_ROWS) throw new IOException("IMDb index too large");
        if (rows[block] == null) rows[block] = new int[1024];
        else if (n == rows[block].length) rows[block] = Arrays.copyOf(rows[block], n * 2);
        rows[block][n] = ((id >>> 10) << 7) | score;
        sizes[block]++;
        count++;
    }

    private void write(File file) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file), 65536))) {
            out.writeInt(MAGIC);
            int offset = HEADER;
            out.writeInt(offset);
            for (int n : sizes) { offset += n * 4; out.writeInt(offset); }
            java.nio.ByteBuffer bytes = java.nio.ByteBuffer.allocate(MAX_BLOCK * 4);
            for (int block = 0; block < BLOCKS; block++) {
                if (sizes[block] == 0) continue;
                bytes.asIntBuffer().put(rows[block], 0, sizes[block]);
                out.write(bytes.array(), 0, sizes[block] * 4);
            }
        }
    }

    /** A lookup reads just the requested block, typically 6–8 KB. Called off the UI thread. */
    static String lookup(File index, String imdbId) {
        if (imdbId.length() < 3 || imdbId.length() > 11 || !imdbId.startsWith("tt")) return "";
        try (RandomAccessFile file = new RandomAccessFile(index, "r")) {
            int id = Integer.parseInt(imdbId.substring(2));
            if (id <= 0 || file.readInt() != MAGIC) return "";
            file.seek(4 + 4 * (id & (BLOCKS - 1)));
            int start = file.readInt(), end = file.readInt();
            if (start < HEADER || end <= start || end > file.length() || end - start > 4 * MAX_BLOCK || (end - start) % 4 != 0) return "";
            byte[] data = new byte[end - start];
            file.seek(start);
            file.readFully(data);
            java.nio.IntBuffer records = java.nio.ByteBuffer.wrap(data).asIntBuffer();
            while (records.hasRemaining()) {
                int packed = records.get();
                if ((packed >>> 7) != (id >>> 10)) continue;
                int rating = packed & 127;
                return rating >= 10 && rating <= 100 ? (rating / 10) + "." + (rating % 10) : "";
            }
        } catch (IOException | NumberFormatException ignored) {}
        return "";
    }
}
