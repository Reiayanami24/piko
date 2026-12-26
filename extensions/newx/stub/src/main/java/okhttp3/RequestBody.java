package okhttp3;

public abstract class RequestBody {
    public static RequestBody create(String content, MediaType type) {
        throw new UnsupportedOperationException("Stub");
    }

    public abstract MediaType contentType();
}
