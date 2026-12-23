package dev.peak885.gradle.wool.http;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.tinylog.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public class HttpClient implements AutoCloseable {

    private static final int BUFFER_SIZE = 16384;
    private static final int PERCENT_STEP = 25;
    private static final long MIN_PROGRESS_BYTES = 256L * 1024L;
    private static final long UNKNOWN_LENGTH_LOG_BYTES = 1024L * 1024L;

    private final OkHttpClient client;
    private final boolean ownsClient;

    public HttpClient() {
        this(defaultClient(), true);
    }

    public HttpClient(@NotNull OkHttpClient client) {
        this(client, false);
    }

    public HttpClient(
            @NotNull OkHttpClient client,
            boolean ownsClient
    ) {
        this.client = Objects.requireNonNull(client, "client");
        this.ownsClient = ownsClient;
    }

    private static OkHttpClient defaultClient() {
        return new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .build();
    }

    @NotNull
    public String getString(@NotNull String url) throws IOException {
        Logger.info("Syncing {}", url);
        Request request = new Request.Builder()
                .url(url)
                .build();

        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = ensureSuccess(response, url);
            return body.string();
        }
    }

    @NotNull
    public byte[] getBytes(@NotNull String url) throws IOException {
        Logger.info("Syncing {}", url);
        Request request = new Request.Builder()
                .url(url)
                .build();

        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = ensureSuccess(response, url);
            return body.bytes();
        }
    }

    @NotNull
    public Path downloadFile(
            @NotNull String url,
            @NotNull Path destination
    ) throws IOException {
        return downloadFile(url, destination, null);
    }

    @NotNull
    public Path downloadFile(
            @NotNull String url,
            @NotNull Path destination,
            @Nullable String expectedSha1
    ) throws IOException {

        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(destination, "destination");

        boolean checkHash = expectedSha1 != null
                && !expectedSha1.trim().isEmpty();

        if (checkHash && !expectedSha1.matches("(?i)[0-9a-f]{40}")) {
            throw new IllegalArgumentException(
                    "Invalid SHA-1 checksum: " + expectedSha1
            );
        }

        Path parent = destination.toAbsolutePath().getParent();

        if (parent != null) {
            Files.createDirectories(parent);
        }

        String fileName = destination.getFileName().toString();

        if (Files.isRegularFile(destination)) {
            if (!checkHash || expectedSha1.equalsIgnoreCase(sha1Hex(destination))) {
                Logger.info("Cached {} ({})", fileName, url);
                return destination;
            }
        }

        String tempName = fileName + "." + UUID.randomUUID() + ".part";
        Path tempFile = destination.resolveSibling(tempName);

        try {
            downloadToTemporaryFile(url, fileName, tempFile);

            if (checkHash) {
                String actualSha1 = sha1Hex(tempFile);

                if (!expectedSha1.equalsIgnoreCase(actualSha1)) {
                    throw new IOException(
                            "SHA-1 mismatch for " + url
                                    + " (expected " + expectedSha1
                                    + ", got " + actualSha1 + ")"
                    );
                }
            }

            moveIntoPlace(tempFile, destination);
            Logger.info("Synced {} <- {}", fileName, url);

            return destination;
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    private void downloadToTemporaryFile(
            String url,
            String fileName,
            Path tempFile
    ) throws IOException {

        Logger.info("Syncing {} ({})", fileName, url);

        Request request = new Request.Builder()
                .url(url)
                .build();

        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = ensureSuccess(response, url);
            long contentLength = body.contentLength();
            boolean trackPercent = contentLength >= MIN_PROGRESS_BYTES;

            byte[] buffer = new byte[BUFFER_SIZE];
            long totalRead = 0L;
            int lastLoggedPercent = 0;
            long nextUnknownLengthMilestone = UNKNOWN_LENGTH_LOG_BYTES;

            try (InputStream input = body.byteStream();
                 OutputStream output = Files.newOutputStream(tempFile)) {

                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                    totalRead += read;

                    if (trackPercent) {
                        int percent = (int) Math.min(100L, (totalRead * 100L) / contentLength);
                        if (percent >= lastLoggedPercent + PERCENT_STEP && percent < 100) {
                            lastLoggedPercent = percent;
                            Logger.info("Syncing {}: {}%", fileName, percent);
                        }
                    } else if (contentLength <= 0L && totalRead >= nextUnknownLengthMilestone) {
                        Logger.info("Syncing {}: {} MB", fileName, totalRead / (1024L * 1024L));
                        nextUnknownLengthMilestone += UNKNOWN_LENGTH_LOG_BYTES;
                    }
                }
            }
        }
    }

    private static void moveIntoPlace(
            Path source,
            Path destination
    ) throws IOException {

        try {
            Files.move(
                    source,
                    destination,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
            );
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(
                    source,
                    destination,
                    StandardCopyOption.REPLACE_EXISTING
            );
        }
    }

    @NotNull
    private static ResponseBody ensureSuccess(
            Response response,
            String url
    ) throws IOException {

        if (!response.isSuccessful()) {
            int code = response.code();
            String message = response.message();

            response.close();

            throw new IOException(
                    "HTTP " + code + " (" + message + ") for " + url
            );
        }

        ResponseBody body = response.body();

        if (body == null) {
            throw new IOException("Empty response body from " + url);
        }

        return body;
    }

    @NotNull
    public static String sha1Hex(@NotNull Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");

            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;

                while ((read = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }

            byte[] hash = digest.digest();
            StringBuilder result = new StringBuilder(hash.length * 2);

            for (byte value : hash) {
                result.append(
                        String.format(Locale.ROOT, "%02x", value & 0xff)
                );
            }

            return result.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(
                    "SHA-1 algorithm unavailable",
                    exception
            );
        }
    }

    @Override
    public void close() {
        if (!ownsClient) {
            return;
        }

        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();
    }
}