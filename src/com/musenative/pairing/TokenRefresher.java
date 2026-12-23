package com.musenative.pairing;

import com.musenative.store.CredentialStore;

import java.io.IOException;

/**
 * Device token rotation ({@code service.py rotate_tokens / _maybe_refresh}): the access token is
 * rotated with the refresh token once it is three hours old, or when the API rejects it. Call
 * {@link #rotate()} off the UI thread.
 *
 * Unlike the Python service this keeps no rotation journal file (the store is one file), so a
 * refusal after a rotation that was cut short is reported as a plain {@link Outcome#REFUSED}.
 */
public final class TokenRefresher {
    public static final long REFRESH_AGE_S = 3 * 3600;

    public enum Outcome {
        /** The rotated pair is saved. */
        SAVED,
        /** The API refused the refresh token (401): the device must be paired again. */
        REFUSED,
        /** The API never used the token: it can go again. */
        NOT_USED,
        /** The API may have rotated the pair with no answer kept: try again only later. */
        UNANSWERED,
        /** Not paired, or the pairing was replaced meanwhile: nothing was saved. */
        REPLACED
    }

    private final CredentialStore store;
    private final MuseApi api;
    private final ServerHosts hosts;
    private final String sdkToken;

    /** @param sdkToken the maker's SDK token, or null; it goes in the refresh request's body */
    public TokenRefresher(CredentialStore store, MuseApi api, ServerHosts hosts, String sdkToken) {
        this.store = store;
        this.api = api;
        this.hosts = hosts != null ? hosts : new ServerHosts(false);
        this.sdkToken = sdkToken;
    }

    /** Whether the saved access token is old enough to rotate before use. */
    public boolean isDue(long nowUnixSeconds) {
        return store.pairingProblem() == null && store.getAccessTokenSavedAt() <= nowUnixSeconds - REFRESH_AGE_S;
    }

    /** One rotation attempt, blocking. Never throws for the network or the disk. */
    public Outcome rotate() {
        if (store.pairingProblem() != null) return Outcome.REPLACED;
        String owner = store.pairingOwner();
        String refreshToken = store.getRefreshToken();
        MuseApi.RefreshResult result = api.refreshDeviceToken(
                refreshToken, store.getNodeId(), hosts.apiRoot(store.getApiUrlV2()), sdkToken);
        if (result.ok()) {
            try {
                boolean saved = store.saveRotatedTokens(
                        owner, result.accessToken, result.refreshToken, System.currentTimeMillis() / 1000L);
                return saved ? Outcome.SAVED : Outcome.REPLACED;
            } catch (IOException e) {
                // The saved pair is the one before, and its refresh token may now be one behind.
                return Outcome.UNANSWERED;
            }
        }
        if (result.status == 401) return Outcome.REFUSED;
        return result.mayHaveRotated() ? Outcome.UNANSWERED : Outcome.NOT_USED;
    }
}
