package okhttp3;

import java.io.Closeable;
import java.io.IOException;

public abstract class ResponseBody implements Closeable {
    public static ResponseBody create(String content, MediaType type) {
        throw new UnsupportedOperationException("Stub");
    }

    public final String string() throws IOException {
        throw new UnsupportedOperationException("Stub");
    }

    @Override
    public void close() {
        throw new UnsupportedOperationException("Stub");
    }
}
