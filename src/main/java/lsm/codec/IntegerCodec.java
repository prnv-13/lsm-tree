package lsm.codec;

import java.nio.ByteBuffer;

public class IntegerCodec implements Codec<Integer> {

    @Override
    public byte[] encode(Integer value) {
        return ByteBuffer.allocate(Integer.BYTES).putInt(value).array();
    }

    @Override
    public Integer decode(byte[] bytes) {
        return ByteBuffer.wrap(bytes).getInt();
    }
}
