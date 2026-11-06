package com.anvil.backend.exception;

import org.springframework.http.HttpStatus;

/** A synchronization was attempted with a peer that is currently disconnected. */
public class PeerOfflineException extends AnvilException {
    public PeerOfflineException(String peerId) {
        super("Peer " + peerId + " is offline", HttpStatus.CONFLICT);
    }
}
