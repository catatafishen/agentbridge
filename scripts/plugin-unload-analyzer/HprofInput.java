import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Sequential reader over an HPROF file that tracks its position, which sizes heap dump segments.
 */
final class HprofInput implements AutoCloseable {

    private final DataInputStream in;
    private final int idSize;
    private long position;

    HprofInput(Path file) throws IOException {
        in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 22));
        int b;
        do {
            b = in.readUnsignedByte(); // the NUL-terminated "JAVA PROFILE 1.0.x" header
        } while (b != 0);
        idSize = in.readInt();
        in.readLong(); // dump timestamp
    }

    static int readIdSize(Path file) throws IOException {
        try (HprofInput in = new HprofInput(file)) {
            return in.idSize();
        }
    }

    int idSize() {
        return idSize;
    }

    long position() {
        return position;
    }

    /**
     * The next top-level record tag, or -1 at the end of the file.
     */
    int nextTag() throws IOException {
        try {
            return u1();
        } catch (EOFException e) {
            return -1;
        }
    }

    int u1() throws IOException {
        int value = in.readUnsignedByte();
        position++;
        return value;
    }

    int u2() throws IOException {
        position += 2;
        return in.readUnsignedShort();
    }

    int u4() throws IOException {
        position += 4;
        return in.readInt();
    }

    long id() throws IOException {
        position += idSize;
        return idSize == 8 ? in.readLong() : Integer.toUnsignedLong(in.readInt());
    }

    byte[] bytes(int count) throws IOException {
        byte[] data = new byte[count];
        in.readFully(data);
        position += count;
        return data;
    }

    void skip(long count) throws IOException {
        in.skipNBytes(count);
        position += count;
    }

    int sizeOf(int type) {
        return Hprof.sizeOf(type, idSize);
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
