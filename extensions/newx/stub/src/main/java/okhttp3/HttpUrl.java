package okhttp3;

public final class HttpUrl {
    public static HttpUrl get(String url) {
        throw new UnsupportedOperationException("Stub");
    }

    public String host() {
        throw new UnsupportedOperationException("Stub");
    }

    public String encodedPath() {
        throw new UnsupportedOperationException("Stub");
    }

    public String queryParameter(String name) {
        throw new UnsupportedOperationException("Stub");
    }

    public Builder newBuilder() {
        throw new UnsupportedOperationException("Stub");
    }

    public static final class Builder {
        public Builder encodedPath(String path) {
            throw new UnsupportedOperationException("Stub");
        }

        public Builder setQueryParameter(String name, String value) {
            throw new UnsupportedOperationException("Stub");
        }

        public HttpUrl build() {
            throw new UnsupportedOperationException("Stub");
        }
    }
}
