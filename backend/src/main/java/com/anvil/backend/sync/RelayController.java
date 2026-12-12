package com.anvil.backend.sync;

import com.anvil.backend.sync.RelayDtos.RegisterPeerRequest;
import com.anvil.backend.sync.RelayDtos.RegisterPeerResponse;
import com.anvil.backend.sync.RelayDtos.RotatePeerTokenResponse;
import com.anvil.backend.sync.RelayDtos.DownloadRequest;
import com.anvil.backend.sync.RelayDtos.DownloadResponse;
import com.anvil.backend.sync.RelayDtos.UploadRequest;
import com.anvil.backend.sync.RelayDtos.UploadResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Central relay endpoints; kept separate from the dashboard's in-memory simulator routes. */
@RestController
@RequestMapping("/sync/v1")
public class RelayController {
    private final RelayPeerAuthService auth;
    private final DurableRelayService relay;

    public RelayController(RelayPeerAuthService auth, DurableRelayService relay) {
        this.auth = auth;
        this.relay = relay;
    }

    @PostMapping("/peers/register")
    public RegisterPeerResponse register(
            @RequestHeader(name = "X-ANVIL-RELAY-ADMIN", required = false) String adminToken,
            @RequestBody RegisterPeerRequest request) {
        if (request == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "peerId is required");
        return new RegisterPeerResponse(request.peerId(), auth.register(adminToken, request.peerId()));
    }

    @PostMapping("/peers/{peerId}/token/rotate")
    public RotatePeerTokenResponse rotatePeerToken(
            @RequestHeader(name = "X-ANVIL-RELAY-ADMIN", required = false) String adminToken,
            @PathVariable String peerId) {
        return new RotatePeerTokenResponse(peerId, auth.rotateToken(adminToken, peerId));
    }

    @PostMapping("/upload")
    public UploadResponse upload(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestBody UploadRequest request) {
        String peerId = auth.authenticate(authorization);
        return relay.upload(peerId, request);
    }

    @PostMapping("/download")
    public DownloadResponse download(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestBody(required = false) DownloadRequest request) {
        String peerId = auth.authenticate(authorization);
        return relay.download(peerId, request);
    }
}
