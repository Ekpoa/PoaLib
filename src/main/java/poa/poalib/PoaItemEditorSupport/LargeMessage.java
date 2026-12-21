package poa.poalib.PoaItemEditorSupport;

/** Versioned, ordered plugin-message fragments. No allocation is based on an unchecked length. */
final class LargeMessage {
    static final String REQUEST = "poa:itemedit_request";
    static final String RESPONSE = "poa:itemedit_response";
    static final int MAX_BYTES = 64 * 1024 * 1024;
    static final int CHUNK = 24 * 1024;
    static final int HEADER = 29;
    static final int MAX_FRAME = CHUNK + HEADER;
    static final int FRAMES_PER_TICK = 12;
    static final long TIMEOUT_MS = 120_000;
    private static final int MAGIC = 0x504f4149;
    private static final byte VERSION = 1;

    record Frame(java.util.UUID id, int total, int index, byte[] body) {}

    static Frame read(byte[] packet) {
        if (packet.length < HEADER || packet.length > MAX_FRAME)
            throw new IllegalArgumentException("Invalid fragment length");
        var b = java.nio.ByteBuffer.wrap(packet);
        if (b.getInt() != MAGIC || b.get() != VERSION) throw new IllegalArgumentException("Unsupported protocol");
        var id = new java.util.UUID(b.getLong(), b.getLong());
        int total = b.getInt(), index = b.getInt();
        if (total < 1 || total > MAX_BYTES || index < 0 || index >= (total + CHUNK - 1) / CHUNK)
            throw new IllegalArgumentException("Invalid message size or fragment index");
        int expected = Math.min(CHUNK, total - index * CHUNK);
        if (b.remaining() != expected) throw new IllegalArgumentException("Invalid fragment size");
        byte[] body = new byte[expected];
        b.get(body);
        return new Frame(id, total, index, body);
    }

    static final class Outgoing {
        final java.util.UUID id;
        final byte[] data;
        private int offset;

        Outgoing(java.util.UUID id, byte[] data) {
            if (data.length < 1 || data.length > MAX_BYTES) throw new IllegalArgumentException("Message exceeds 64 MiB");
            this.id = id;
            this.data = data;
        }

        boolean done() { return offset == data.length; }

        byte[] next() {
            int length = Math.min(CHUNK, data.length - offset);
            var b = java.nio.ByteBuffer.allocate(HEADER + length);
            b.putInt(MAGIC).put(VERSION).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
            b.putInt(data.length).putInt(offset / CHUNK).put(data, offset, length);
            offset += length;
            return b.array();
        }
    }

    static final class Incoming {
        final java.util.UUID id;
        final byte[] data;
        private int offset;
        private long deadline = System.currentTimeMillis() + TIMEOUT_MS;

        Incoming(Frame first) {
            if (first.index() != 0) throw new IllegalArgumentException("Missing first fragment");
            id = first.id();
            data = new byte[first.total()];
        }

        void append(Frame frame) {
            if (!id.equals(frame.id()) || data.length != frame.total() || offset == data.length
                    || frame.index() != offset / CHUNK || expired())
                throw new IllegalArgumentException("Unexpected fragment");
            System.arraycopy(frame.body(), 0, data, offset, frame.body().length);
            offset += frame.body().length;
        }

        boolean done() { return offset == data.length; }
        boolean expired() { return System.currentTimeMillis() > deadline; }
    }
}
