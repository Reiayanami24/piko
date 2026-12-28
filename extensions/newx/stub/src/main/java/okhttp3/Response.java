package okhttp3;

import java.io.Closeable;

public final class Response implements Closeable {
    public int code() {
        throw new UnsupportedOperationException("Stub");
    }

    public Request request() {
        throw new UnsupportedOperationException("Stub");
    }

    public String header(String name) {
        throw new UnsupportedOperationException("Stub");
    }

    public ResponseBody body() {
        throw new UnsupportedOperationException("Stub");
    }

    @Override
    public void close() {
        throw new UnsupportedOperationException("Stub");
    }
}
