package com.anvil.agent;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.ResourceAccessException;

/** Small HTTP transport matching the backend's /sync/v1 JSON contracts. */
@Component
public class RelayHttpClient {
    private final RestClient client;
    private final String relayUrl;
    private final String peerToken;

    public RelayHttpClient(RestClient.Builder builder,
                           @Value("${anvil.sync.relay-url:}") String relayUrl,
                           @Value("${anvil.sync.peer-token:}") String peerToken) {
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        requestFactory.setReadTimeout(Duration.ofSeconds(15));
        this.client = builder.requestFactory(requestFactory).build();
        this.relayUrl = relayUrl == null ? "" : relayUrl.trim();
        this.peerToken = peerToken == null ? "" : peerToken.trim();
    }

    public boolean configured() {
        if (peerToken.isBlank()) return false;
        try { relayUri("/sync/v1/upload"); return true; }
        catch (RuntimeException e) { return false; }
    }

    public RelayWireDtos.UploadResponse upload(RelayWireDtos.UploadRequest request) {
        return post("/sync/v1/upload", request, RelayWireDtos.UploadResponse.class);
    }

    public RelayWireDtos.DownloadResponse download(RelayWireDtos.DownloadRequest request) {
        return post("/sync/v1/download", request, RelayWireDtos.DownloadResponse.class);
    }

    private <T> T post(String path, Object request, Class<T> responseType) {
        if (peerToken.isBlank()) throw new RelayTransportException("Relay peer token is not configured");
        URI uri;
        try { uri = relayUri(path); }
        catch (RuntimeException e) { throw new RelayTransportException("Relay URL is invalid or insecure"); }
        try {
            return client.post().uri(uri).header("Authorization", "Bearer " + peerToken)
                    .header("Content-Type", "application/json").body(request).retrieve().body(responseType);
        } catch (RestClientResponseException e) {
            HttpStatusCode status = e.getStatusCode();
            throw new RelayTransportException("Relay returned HTTP " + status.value() + " (" + e.getStatusText() + ")");
        } catch (ResourceAccessException e) {
            throw new RelayTransportException("Relay is unavailable; check its address and network connection");
        } catch (RuntimeException e) {
            if (e instanceof RelayTransportException transport) throw transport;
            throw new RelayTransportException("Relay request failed; inspect the relay sync status");
        }
    }

    private URI relayUri(String path) {
        try {
            URI base = new URI(relayUrl);
            if (!base.isAbsolute() || base.getHost() == null || base.getUserInfo() != null
                    || base.getQuery() != null || base.getFragment() != null
                    || (base.getPath() != null && !base.getPath().isEmpty() && !base.getPath().equals("/")))
                throw new IllegalArgumentException();
            String scheme = base.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) throw new IllegalArgumentException();
            if (scheme.equals("http") && !isLoopback(base.getHost())) throw new IllegalArgumentException();
            return new URI(scheme, null, base.getHost(), base.getPort(), path, null, null);
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid relay URL", e);
        }
    }

    private static boolean isLoopback(String host) {
        if (host.equalsIgnoreCase("localhost")) return true;
        try { return InetAddress.getByName(host).isLoopbackAddress(); }
        catch (Exception e) { return false; }
    }

    public static final class RelayTransportException extends RuntimeException {
        public RelayTransportException(String message) { super(message); }
    }
}
